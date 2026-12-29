package io.github.releasekite.core

import io.github.releasekite.core.internal.parseContentRange
import io.github.releasekite.core.internal.responseCodeCancellable
import io.github.releasekite.core.internal.withDisconnectOnCancel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** 一条候选下载线路（直连或镜像）；超时按是否镜像区分。 */
internal data class RouteAttempt(
    val id: String,
    val url: String,
    val mirror: Boolean,
    val connectTimeoutMs: Int =
        if (mirror) HttpUpdateDownloader.MIRROR_CONNECT_TIMEOUT_MS else HttpUpdateDownloader.CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int =
        if (mirror) HttpUpdateDownloader.MIRROR_READ_TIMEOUT_MS else HttpUpdateDownloader.READ_TIMEOUT_MS,
)

/** 服务器忽略 Range（对分片请求返回 200 整包）或分段协议不可用，调用方应清理分片后回退单流。 */
internal class RangeUnsupportedException : Exception()

/**
 * 单链接多分片下载：按 [SegmentRange] 并发请求同一 URL 的 `bytes=start-end` 区间。
 *
 * 每片独立写入 `segment-<i>` 文件（长度即该片已下载进度）；每片遇 `Network`/`Timeout` 最多
 * 重试 [HttpUpdateDownloader.SEGMENT_MAX_RETRIES] 次并保留已写字节续传；全部分片完成后
 * 由 [SegmentStore] 组装并按整文件大小/SHA-256 校验、原子改名。
 */
internal class SegmentDownloader(
    private val partVerifier: PartVerifier,
    private val openConnection: suspend (RouteAttempt, String?, Int, Int) -> HttpURLConnection,
) {

    suspend fun download(
        attempt: RouteAttempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
        segments: List<SegmentRange>,
        throttle: TransferThrottle? = null,
    ): File = coroutineScope {
        val total = info.apkSizeBytes
        val store = SegmentStore(SegmentStore.dirFor(part))
        store.prepare(info, segments, allowResume)
        // 单流遗留的半包不参与分片；分段完成后会重新组装成 .part。
        part.delete()

        val initial = store.downloadedBytes(segments)
        val progressLock = Any()
        val downloaded = AtomicLong(initial)
        val reportBytes: (Long) -> Unit = { bytes ->
            val progress = downloaded.addAndGet(bytes)
            synchronized(progressLock) { onProgress(progress, total) }
        }
        if (initial > 0L) {
            // 续传时先把已有进度上报一次，避免 UI 从 0 跳变。
            synchronized(progressLock) { onProgress(initial, total) }
        }

        segments.map { segment ->
            async(Dispatchers.IO) {
                downloadSegment(
                    attempt = attempt,
                    segment = segment,
                    total = total,
                    store = store,
                    reportBytes = reportBytes,
                    throttle = throttle,
                )
            }
        }.awaitAll()

        store.assemble(segments, part, total)
        try {
            partVerifier.verifyAndFinalize(part, target, info, expectedSha)
        } catch (e: UpdateException) {
            if (e.failure == UpdateFailure.ChecksumMismatch) store.clear()
            throw e
        }
        store.clear()
        target
    }

    /** 下载单个分片；支持从 `segment-<i>` 现有长度继续（Range 起点 = 分段起点 + 已下载字节）。 */
    private suspend fun downloadSegment(
        attempt: RouteAttempt,
        segment: SegmentRange,
        total: Long,
        store: SegmentStore,
        reportBytes: (Long) -> Unit,
        throttle: TransferThrottle?,
    ) {
        val file = store.segmentFile(segment.index)
        var offset = if (file.isFile) file.length() else 0L
        if (offset > segment.length) {
            file.delete()
            offset = 0L
        }
        var consecutiveFailures = 0
        while (offset < segment.length) {
            currentCoroutineContext().ensureActive()
            val requestStart = segment.start + offset
            var connection: HttpURLConnection? = null
            try {
                val active = openConnection(
                    attempt,
                    "bytes=$requestStart-${segment.endInclusive}",
                    attempt.connectTimeoutMs,
                    attempt.readTimeoutMs,
                )
                connection = active
                val code = active.responseCodeCancellable()
                when {
                    code == HttpURLConnection.HTTP_PARTIAL -> {
                        // 缺/非法 Content-Range 说明服务端 Range 语义不可信：按 Range 不可用回退单流，
                        // 由单流整包大小与 SHA-256 兜底（安全性与 0.4.0 不降级）。
                        val range = parseContentRange(active.getHeaderField("Content-Range"))
                            ?: throw RangeUnsupportedException()
                        if (range.start != requestStart ||
                            range.end > segment.endInclusive ||
                            range.total != total
                        ) {
                            throw RangeUnsupportedException()
                        }
                        val expectedBytes = range.end - range.start + 1L
                        var readBytes = 0L
                        val output = try {
                            FileOutputStream(file, true)
                        } catch (e: IOException) {
                            throw UpdateException(UpdateFailure.FileUnavailable, "打开分片文件失败：${e.message}")
                        }
                        var streamFailure: Throwable? = null
                        try {
                            active.withDisconnectOnCancel {
                                active.inputStream.use { input ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        if (offset + read > segment.length) {
                                            throw UpdateException(
                                                UpdateFailure.ChecksumMismatch,
                                                "分片越界",
                                            )
                                        }
                                        throttle?.acquire(read.toLong())
                                        try {
                                            output.write(buffer, 0, read)
                                        } catch (e: IOException) {
                                            throw UpdateException(
                                                UpdateFailure.FileUnavailable,
                                                "写入分片文件失败：${e.message}",
                                            )
                                        }
                                        offset += read
                                        readBytes += read
                                        reportBytes(read.toLong())
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            streamFailure = t
                            throw t
                        } finally {
                            try {
                                output.close()
                            } catch (e: IOException) {
                                // 写失败/取消等主异常优先；仅当没有其它失败时把关闭失败归类为文件问题。
                                if (streamFailure == null) {
                                    throw UpdateException(
                                        UpdateFailure.FileUnavailable,
                                        "关闭分片文件失败：${e.message}",
                                    )
                                }
                            }
                        }
                        if (readBytes != expectedBytes) {
                            throw UpdateException(UpdateFailure.Network, "分片读取不完整")
                        }
                        consecutiveFailures = 0
                    }

                    // 200=忽略 Range；416=Range 不被接受（如代理/服务端不支持该区间），均回退单流。
                    code == HttpURLConnection.HTTP_OK || code == 416 -> throw RangeUnsupportedException()
                    else -> throw UpdateException(UpdateFailure.Http(code))
                }
            } catch (e: Exception) {
                // 取消优先：连接被取消或读超时时 ensureActive 会抛出 TimeoutCancellationException。
                currentCoroutineContext().ensureActive()
                when (e) {
                    is UpdateException -> {
                        val retryable = e.failure == UpdateFailure.Network ||
                            e.failure == UpdateFailure.Timeout
                        if (!retryable) throw e
                    }
                    is SocketTimeoutException, is IOException -> Unit
                    else -> throw e
                }
                if (consecutiveFailures < HttpUpdateDownloader.SEGMENT_MAX_RETRIES) {
                    consecutiveFailures++
                    delay(HttpUpdateDownloader.SEGMENT_RETRY_DELAY_MS * consecutiveFailures)
                    continue
                }
                throw when (e) {
                    is UpdateException -> e
                    is SocketTimeoutException -> UpdateException(UpdateFailure.Timeout)
                    else -> UpdateException(UpdateFailure.Network)
                }
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }
}
