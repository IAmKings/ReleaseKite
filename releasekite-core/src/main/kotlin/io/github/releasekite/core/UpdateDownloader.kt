package io.github.releasekite.core

import io.github.releasekite.core.internal.GITHUB_HOSTS
import io.github.releasekite.core.internal.contentRangeStart
import io.github.releasekite.core.internal.parseContentRange
import io.github.releasekite.core.internal.readLimited
import io.github.releasekite.core.internal.sanitizeFileComponent
import io.github.releasekite.core.internal.sanitizeFilePrefix
import io.github.releasekite.core.internal.sha256Hex
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * APK 下载抽象（manager 单测可注入 fake）。
 *
 * 移植自 ZhiBox `UpdateDownloader.kt` 的 `UpdateDownloader` 接口；相对源多一个
 * [filePrefix] 参数（文件名前缀泛化，不再硬编码 `zhibox-`）。
 */
interface UpdateDownloader {
    /**
     * 下载并校验 SHA-256，成功返回最终 APK 文件；失败抛 [UpdateException]。
     * 直连 GitHub 资产失败（网络/超时）时会按镜像前缀依次回退。
     */
    suspend fun download(
        info: UpdateInfo,
        targetDir: File,
        filePrefix: String,
        routeHealth: Map<String, RouteHealth> = emptyMap(),
        onRouteResult: (RouteHealth) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File
}

/**
 * GitHub Release APK 下载器（逐段移植 ZhiBox `HttpUpdateDownloader`）。
 *
 * 安全/稳定性约束（APP_UPDATE_SPEC §4，全部保留）；host 白名单与
 * [`io.github.releasekite.core.internal.GITHUB_HOSTS`] 单一来源（深审 P2 去重，避免两处漂移）：
 * - 只允许 HTTPS；直连地址必须是本仓库 release 资产路径；
 * - 手动跟随重定向，**每一跳**都做 host 白名单校验；
 * - 直连 CDN 不可用时按配置的下载镜像前缀回退；完整性由 SHA-256 + 安装前校验共同保证；
 * - Range 续传要求 206 + Content-Range 起点一致，否则丢弃半包重下（回归提交 ac810ad）；
 * - 下载完整文件后流式 SHA-256 校验；失败删除 `.part`；
 * - 磁盘空间预检 + 原子 rename；
 * - 只有所有线路都明确 404/410 才判定 `ReleaseUnavailable`（混合网络错误时保留缓存，
 *   避免误清强制/灰度状态，回归提交 0ea927d）。
 *
 * 相对源的泛化点：
 * - 文件名 `"$filePrefix-<versionName>.apk"`（前缀与版本号都做非法字符清洗）；
 * - `expectedSha` 可为 null（`requireChecksum=false` 且无校验值）→ 跳过 SHA，仅做大小/安装校验；
 * - 仓库路径改为 `config.repository` 拆分，不再依赖 `UpdateConfig.repoOwner/repoName`。
 */
class HttpUpdateDownloader(
    private val config: ReleaseKiteConfig,
    private val userAgent: String = config.userAgent,
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    private val freeBytes: (File) -> Long = { dir -> dir.usableSpace },
    private val mirrorPrefixes: List<String> = config.downloadMirrors,
    /** 仅测试用：非空时把 host 白名单限制为该集合（MockHttpsServer 为 127.0.0.1）。 */
    private val testAllowedHosts: Set<String> = emptySet(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : UpdateDownloader {

    private val mirrorHosts: Set<String> = mirrorPrefixes.mapNotNull { prefix ->
        runCatching { URL(prefix).host?.lowercase(Locale.ROOT) }.getOrNull()
    }.toSet()

    override suspend fun download(
        info: UpdateInfo,
        targetDir: File,
        filePrefix: String,
        routeHealth: Map<String, RouteHealth>,
        onRouteResult: (RouteHealth) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val prefix = sanitizeFilePrefix(filePrefix)
        val version = sanitizeFileComponent(info.versionName).ifBlank { "unknown" }
        val target = File(targetDir, "$prefix-$version.apk")
        val part = File(targetDir, target.name + ".part")
        // requireChecksum=false 且 Release 未提供 digest/.sha256 时允许无校验值下载。
        val expectedSha = resolveExpectedSha(info)

        val usesSegments = segmentPlanFor(info.apkSizeBytes).isNotEmpty()
        // 旧版本残留清理（不同版本的同名文件/半包不能复用）；只有启用分段时才保留当前版本的分段目录。
        val segmentsDir = segmentDirFor(part)
        if (!usesSegments) segmentsDir.deleteRecursively()
        targetDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("$prefix-") && file.absolutePath != part.absolutePath &&
                file.absolutePath != target.absolutePath && file.absolutePath != segmentsDir.absolutePath
            ) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }

        // 单流只需 .part；分段模式需要"各分片之和 + 重组 .part"共 2× 文件大小的额外可用空间。
        val apkSize = info.apkSizeBytes.takeIf { it > 0 } ?: DEFAULT_APK_BYTES
        val requiredBytes = apkSize * (if (usesSegments) 2L else 1L) + MIN_SPARE_BYTES
        if (freeBytes(targetDir) < requiredBytes) {
            throw UpdateException(UpdateFailure.InsufficientSpace)
        }
        val monotonicProgress = monotonicProgressCallback(onProgress)

        // 线路健康驱动的尝试顺序：直连未冷却时优先直连，否则优先健康镜像。
        val effectiveMirrors = if (testAllowedHosts.isNotEmpty()) emptyList() else mirrorPrefixes
        val mirrorAttempts = effectiveMirrors.mapNotNull { prefixValue ->
            val host = runCatching { URL(prefixValue).host?.lowercase(Locale.ROOT) }.getOrNull()
            if (host == null) {
                null
            } else {
                Attempt(id = host, url = prefixValue + info.apkUrl, mirror = true)
            }
        }.distinctBy { it.id }
        val routeById = buildMap {
            put(
                UpdateRouteSelector.DIRECT_ID,
                Attempt(id = UpdateRouteSelector.DIRECT_ID, url = info.apkUrl, mirror = false),
            )
            mirrorAttempts.forEach { put(it.id, it) }
        }
        val orderedRoutes = UpdateRouteSelector.plan(
            nowMillis = nowMillis(),
            mirrorIds = mirrorAttempts.map { it.id },
            health = routeHealth,
        )
        var lastFailure: UpdateException? = null
        var nonNotFoundFailure: UpdateException? = null
        var sawNotFound = false
        var sawNonNotFoundFailure = false
        orderedRoutes.forEachIndexed { index, routeId ->
            val attempt = routeById[routeId] ?: return@forEachIndexed
            val startedAt = nowMillis()
            try {
                val file = attemptDownload(
                    attempt = attempt,
                    info = info,
                    part = part,
                    target = target,
                    expectedSha = expectedSha,
                    allowResume = true,
                    onProgress = monotonicProgress,
                )
                onRouteResult(
                    UpdateRouteSelector.record(
                        nowMillis = nowMillis(),
                        previous = routeHealth[routeId],
                        success = true,
                        latencyMs = (nowMillis() - startedAt).coerceAtLeast(0L),
                        id = routeId,
                    ),
                )
                return@withContext file
            } catch (e: UpdateException) {
                lastFailure = e
                when (val failure = e.failure) {
                    UpdateFailure.Network, UpdateFailure.Timeout -> {
                        sawNonNotFoundFailure = true
                        onRouteResult(
                            UpdateRouteSelector.record(
                                nowMillis = nowMillis(),
                                previous = routeHealth[routeId],
                                success = false,
                                latencyMs = 0L,
                                id = routeId,
                            ),
                        )
                        // 网络/读超时保留 .part：重试时继续 Range 续传，弱网可从断点恢复。
                    }

                    is UpdateFailure.Http -> {
                        if (failure.code == 404 || failure.code == 410) {
                            sawNotFound = true
                        } else {
                            nonNotFoundFailure = e
                            sawNonNotFoundFailure = true
                        }
                        part.delete()
                    }

                    UpdateFailure.ChecksumMismatch -> {
                        // 某条线路给的内容不对：换路重试，最终失败保留校验错误。
                        nonNotFoundFailure = e
                        sawNonNotFoundFailure = true
                        part.delete()
                    }

                    else -> throw e
                }
            } catch (e: TimeoutCancellationException) {
                // 整体超时（宿主 withTimeout 到点）在 IO 中途以取消形式落地，逐线路只会看到
                // CancellationException 而不是 UpdateException；不在这里记账的话连续失败永不累计、
                // 冷却不生效，镜像永远排不到直连前面（#2）。取消语义原样上抛，失败类型由调用方判定。
                onRouteResult(
                    UpdateRouteSelector.record(
                        nowMillis = nowMillis(),
                        previous = routeHealth[routeId],
                        success = false,
                        latencyMs = 0L,
                        id = routeId,
                    ),
                )
                throw e
            }
        }
        // 只有所有线路都明确 404/410 才判定版本已下架（5f598bb）；
        // 混合网络/服务器错误时保留缓存，让用户可稍后重试，避免误清强制/灰度状态（0ea927d/4c2a56c）。
        if (sawNotFound && !sawNonNotFoundFailure) {
            throw UpdateException(UpdateFailure.ReleaseUnavailable)
        }
        throw nonNotFoundFailure ?: lastFailure ?: UpdateException(UpdateFailure.Network)
    }

    private data class Attempt(val id: String, val url: String, val mirror: Boolean)

    /**
     * 单线路的一次完整下载尝试。
     *
     * 配置了多分片（且文件足够大）时走 [attemptSegmentedDownload]：同一链接按 Range 分片并发；
     * 若服务器不支持 Range（对 Range 请求返回 200）或多段响应异常，自动回退旧的单流路径。
     */
    private suspend fun attemptDownload(
        attempt: Attempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val segments = segmentPlanFor(info.apkSizeBytes)
        if (segments.isNotEmpty()) {
            return try {
                attemptSegmentedDownload(
                    attempt = attempt,
                    info = info,
                    part = part,
                    target = target,
                    expectedSha = expectedSha,
                    allowResume = allowResume,
                    onProgress = onProgress,
                    segments = segments,
                )
            } catch (e: RangeUnsupportedException) {
                // 服务器忽略 Range（回 200 整包）或分段协议不可用：清理分段状态后回退单流。
                segmentDirFor(part).deleteRecursively()
                part.delete()
                attemptSingleStreamDownload(attempt, info, part, target, expectedSha, allowResume, onProgress)
            }
        }
        return attemptSingleStreamDownload(attempt, info, part, target, expectedSha, allowResume, onProgress)
    }

    private suspend fun attemptSingleStreamDownload(
        attempt: Attempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
    ): File {
        var resumeFrom = if (allowResume && part.isFile) part.length() else 0L
        var connection: HttpURLConnection? = null
        try {
            val connectTimeout = if (attempt.mirror) MIRROR_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
            val readTimeout = if (attempt.mirror) MIRROR_READ_TIMEOUT_MS else READ_TIMEOUT_MS
            connection = openFollowingRedirects(
                URL(attempt.url),
                attempt.mirror,
                resumeFrom,
                connectTimeout,
                readTimeout,
            )
            var code = connection.responseCode
            if (resumeFrom > 0) {
                val resumable = code == HttpURLConnection.HTTP_PARTIAL &&
                    contentRangeStart(connection.getHeaderField("Content-Range")) == resumeFrom
                if (!resumable) {
                    connection.disconnect()
                    part.delete()
                    resumeFrom = 0L
                    connection = openFollowingRedirects(
                        URL(attempt.url),
                        attempt.mirror,
                        0L,
                        connectTimeout,
                        readTimeout,
                    )
                    code = connection.responseCode
                }
            }
            if (code !in 200..299) {
                throw UpdateException(UpdateFailure.Http(code))
            }
            val total = connection.contentLengthLong.let { if (it >= 0) it + resumeFrom else -1L }

            connection.inputStream.use { input ->
                FileOutputStream(part, resumeFrom > 0).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = resumeFrom
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                }
            }
        } catch (e: UpdateException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw UpdateException(UpdateFailure.Timeout)
        } catch (e: IOException) {
            throw UpdateException(UpdateFailure.Network)
        } finally {
            runCatching { connection?.disconnect() }
        }

        finalizeDownloadedPart(part, target, info, expectedSha)
        return target
    }

    /**
     * 单链接多分片下载：按 [SegmentRange] 并发请求同一 URL 的 `bytes=start-end` 区间。
     *
     * 每片独立写入 `segment-<i>` 文件（长度即该片已下载进度，天然支持断点续传）；
     * 全部分片完成后按序重组为 `.part`，再做整文件大小/SHA-256 校验与原子改名。
     */
    private suspend fun attemptSegmentedDownload(
        attempt: Attempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
        segments: List<SegmentRange>,
    ): File = coroutineScope {
        val total = info.apkSizeBytes
        val dir = segmentDirFor(part)
        // v1：总长/分片数 + 资产身份；任一变化都让旧分片失效，避免同版本同大小但内容被替换时复用脏数据。
        val planText = buildString {
            append("v1|").append(total).append('|').append(segments.size)
            append('|').append(info.versionName).append('|').append(info.tagName)
            // 用 path 而不是完整 URL：同一资产经不同镜像/主机重试时仍能识别为同一内容。
            append('|').append(assetPath(info.apkUrl)).append('|').append(info.sha256.orEmpty())
        }
        val planFile = File(dir, "plan")
        val usable = allowResume &&
            dir.isDirectory &&
            planFile.isFile &&
            runCatching { planFile.readText() }.getOrNull() == planText &&
            segments.all { segment ->
                val segmentFile = File(dir, "segment-${segment.index}")
                !segmentFile.isFile || segmentFile.length() <= segment.length
            }
        if (!usable) {
            try {
                dir.deleteRecursively()
                if (!dir.mkdirs()) throw IOException("无法创建分段目录：$dir")
                planFile.writeText(planText)
            } catch (e: IOException) {
                throw UpdateException(UpdateFailure.FileUnavailable, "分段目录初始化失败：${e.message}")
            }
        }
        // 单流遗留的半包不参与分片；分段完成后会重新组装成 .part。
        part.delete()

        val progressLock = Any()
        val initial = segments.sumOf { segment ->
            File(dir, "segment-${segment.index}").takeIf { it.isFile }?.length() ?: 0L
        }
        val downloaded = AtomicLong(initial)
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
                    dir = dir,
                    downloaded = downloaded,
                    progressLock = progressLock,
                    onProgress = onProgress,
                )
            }
        }.awaitAll()

        assembleSegments(dir, segments, part, total)
        try {
            finalizeDownloadedPart(part, target, info, expectedSha)
        } catch (e: UpdateException) {
            if (e.failure == UpdateFailure.ChecksumMismatch) dir.deleteRecursively()
            throw e
        }
        dir.deleteRecursively()
        target
    }

    /** 下载单个分片；支持从 `segment-<i>` 现有长度继续（Range 起点 = 分段起点 + 已下载字节）。 */
    private suspend fun downloadSegment(
        attempt: Attempt,
        segment: SegmentRange,
        total: Long,
        dir: File,
        downloaded: AtomicLong,
        progressLock: Any,
        onProgress: (Long, Long) -> Unit,
    ) {
        val file = File(dir, "segment-${segment.index}")
        var offset = if (file.isFile) file.length() else 0L
        if (offset > segment.length) {
            file.delete()
            offset = 0L
        }
        val connectTimeout = if (attempt.mirror) MIRROR_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
        val readTimeout = if (attempt.mirror) MIRROR_READ_TIMEOUT_MS else READ_TIMEOUT_MS
        var consecutiveFailures = 0
        while (offset < segment.length) {
            currentCoroutineContext().ensureActive()
            val requestStart = segment.start + offset
            var connection: HttpURLConnection? = null
            try {
                connection = openFollowingRedirectsRange(
                    url = URL(attempt.url),
                    mirror = attempt.mirror,
                    rangeStart = requestStart,
                    rangeEndInclusive = segment.endInclusive,
                    connectTimeoutMs = connectTimeout,
                    readTimeoutMs = readTimeout,
                )
                val code = connection.responseCode
                when {
                    code == HttpURLConnection.HTTP_PARTIAL -> {
                        val range = parseContentRange(connection.getHeaderField("Content-Range"))
                            ?: throw UpdateException(UpdateFailure.ChecksumMismatch, "缺少 Content-Range")
                        if (range.start != requestStart ||
                            range.end > segment.endInclusive ||
                            range.total != total
                        ) {
                            throw UpdateException(
                                UpdateFailure.ChecksumMismatch,
                                "分片范围非法：$range",
                            )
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
                            connection.inputStream.use { input ->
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
                                    val progress = downloaded.addAndGet(read.toLong())
                                    synchronized(progressLock) { onProgress(progress, total) }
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

                    code == HttpURLConnection.HTTP_OK -> throw RangeUnsupportedException()
                    else -> throw UpdateException(UpdateFailure.Http(code))
                }
            } catch (e: UpdateException) {
                if (e.failure.let { it == UpdateFailure.Network || it == UpdateFailure.Timeout } &&
                    consecutiveFailures < SEGMENT_MAX_RETRIES
                ) {
                    consecutiveFailures++
                    delay(SEGMENT_RETRY_DELAY_MS * consecutiveFailures)
                    continue
                }
                throw e
            } catch (e: SocketTimeoutException) {
                val converted = UpdateException(UpdateFailure.Timeout)
                if (consecutiveFailures < SEGMENT_MAX_RETRIES) {
                    consecutiveFailures++
                    delay(SEGMENT_RETRY_DELAY_MS * consecutiveFailures)
                    continue
                }
                throw converted
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                val converted = UpdateException(UpdateFailure.Network)
                if (consecutiveFailures < SEGMENT_MAX_RETRIES) {
                    consecutiveFailures++
                    delay(SEGMENT_RETRY_DELAY_MS * consecutiveFailures)
                    continue
                }
                throw converted
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
    }

    private suspend fun assembleSegments(
        dir: File,
        segments: List<SegmentRange>,
        part: File,
        total: Long,
    ) {
        part.delete()
        try {
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                segments.forEach { segment ->
                    val segmentFile = File(dir, "segment-${segment.index}")
                    if (!segmentFile.isFile || segmentFile.length() != segment.length) {
                        throw UpdateException(UpdateFailure.Network, "分片缺失：${segment.index}")
                    }
                    segmentFile.inputStream().use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            part.delete()
            throw UpdateException(UpdateFailure.FileUnavailable, "组装下载分片失败：${e.message}")
        }
        if (part.length() != total) {
            part.delete()
            throw UpdateException(UpdateFailure.ChecksumMismatch, "APK 大小不符")
        }
    }

    private fun finalizeDownloadedPart(
        part: File,
        target: File,
        info: UpdateInfo,
        expectedSha: String?,
    ) {
        if (!part.isFile || part.length() == 0L) {
            part.delete()
            throw UpdateException(UpdateFailure.Network, "下载内容为空")
        }
        if (info.apkSizeBytes > 0 && part.length() != info.apkSizeBytes) {
            part.delete()
            throw UpdateException(UpdateFailure.ChecksumMismatch, "APK 大小不符")
        }
        if (expectedSha != null) {
            val actualSha = sha256Hex(part)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                part.delete()
                throw UpdateException(UpdateFailure.ChecksumMismatch)
            }
        }
        if (target.isFile) target.delete()
        if (!part.renameTo(target)) {
            part.delete()
            throw UpdateException(UpdateFailure.FileUnavailable, "APK 落盘失败")
        }
    }

    private fun assetPath(url: String): String = runCatching { URL(url).path }.getOrNull() ?: url

    /**
     * 进度回调单调包装：分段回退单流、换路重试等场景会让底层重新从 0 计数，
     * 这里只上报严格递增的累计值，避免 UI 进度倒退。
     */
    private fun monotonicProgressCallback(
        onProgress: (Long, Long) -> Unit,
    ): (Long, Long) -> Unit {
        val lock = Any()
        var maxReported = -1L
        return { downloaded, total ->
            synchronized(lock) {
                if (downloaded > maxReported) {
                    maxReported = downloaded
                    onProgress(downloaded, total)
                }
            }
        }
    }

    /** 分片计划：每片至少 [MIN_SEGMENT_BYTES]；配置 ≤1 / 大小未知 / 不足两片时返回空列表（走单流）。 */
    private fun segmentPlanFor(totalBytes: Long): List<SegmentRange> {
        val requested = config.downloadSegments
        if (requested <= 1 || totalBytes <= 0L) return emptyList()
        val count = minOf(requested, (totalBytes / MIN_SEGMENT_BYTES).toInt().coerceAtLeast(1))
        if (count <= 1) return emptyList()
        val base = totalBytes / count
        val remainder = totalBytes % count
        var next = 0L
        return List(count) { index ->
            val length = base + if (index < remainder) 1L else 0L
            val segment = SegmentRange(index, next, next + length - 1L)
            next += length
            segment
        }
    }

    private data class SegmentRange(val index: Int, val start: Long, val endInclusive: Long) {
        val length: Long get() = endInclusive - start + 1L
    }

    private class RangeUnsupportedException : Exception()

    /** 期望的 SHA-256：优先 API digest；否则下载 `.sha256` 资产解析；必要时（配置放宽）返回 null。 */
    private suspend fun resolveExpectedSha(info: UpdateInfo): String? {
        info.sha256?.let { return it }
        val shaUrl = info.sha256Url
        if (shaUrl == null) {
            return if (config.requireChecksum) {
                throw UpdateException(UpdateFailure.NoChecksum)
            } else {
                null
            }
        }
        return withContext(Dispatchers.IO) {
            // `.sha256` 也支持镜像回退（5f598bb）。
            val effectiveMirrors = if (testAllowedHosts.isNotEmpty()) emptyList() else mirrorPrefixes
            val candidates = buildList {
                add(shaUrl to false)
                effectiveMirrors.forEach { add(it + shaUrl to true) }
            }
            var lastFailure: UpdateException? = null
            var sawNotFound = false
            var sawNonNotFound = false
            for ((candidate, mirrored) in candidates) {
                var connection: HttpURLConnection? = null
                try {
                    connection = openFollowingRedirects(
                        url = URL(candidate),
                        mirror = mirrored,
                        rangeFrom = 0L,
                    )
                    val shaCode = connection.responseCode
                    if (shaCode !in 200..299) {
                        lastFailure = UpdateException(UpdateFailure.Http(shaCode))
                        if (shaCode == 404 || shaCode == 410) {
                            sawNotFound = true
                        } else {
                            sawNonNotFound = true
                        }
                        continue
                    }
                    val text = connection.inputStream.use {
                        readLimited(it, UpdateDefaults.MAX_SHA_FILE_BYTES)
                    }
                    val sha = GitHubReleaseParser.parseSha256File(text)
                    if (sha == null) {
                        sawNonNotFound = true
                        lastFailure = UpdateException(UpdateFailure.NoChecksum)
                        continue
                    }
                    return@withContext sha
                } catch (e: UpdateException) {
                    lastFailure = e
                    sawNonNotFound = true
                } catch (e: SocketTimeoutException) {
                    lastFailure = UpdateException(UpdateFailure.Timeout)
                    sawNonNotFound = true
                } catch (e: IOException) {
                    lastFailure = UpdateException(UpdateFailure.Network)
                    sawNonNotFound = true
                } finally {
                    runCatching { connection?.disconnect() }
                }
            }
            if (sawNotFound && !sawNonNotFound) {
                throw UpdateException(UpdateFailure.ReleaseUnavailable)
            }
            throw lastFailure ?: UpdateException(UpdateFailure.NoChecksum)
        }
    }

    private fun openFollowingRedirects(
        url: URL,
        mirror: Boolean,
        rangeFrom: Long,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection = openFollowingRedirectsWithRange(
        url = url,
        mirror = mirror,
        rangeHeader = if (rangeFrom > 0) "bytes=$rangeFrom-" else null,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
    )

    private fun openFollowingRedirectsRange(
        url: URL,
        mirror: Boolean,
        rangeStart: Long,
        rangeEndInclusive: Long,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection = openFollowingRedirectsWithRange(
        url = url,
        mirror = mirror,
        rangeHeader = "bytes=$rangeStart-$rangeEndInclusive",
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
    )

    private fun openFollowingRedirectsWithRange(
        url: URL,
        mirror: Boolean,
        rangeHeader: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var current = url
        repeat(UpdateDefaults.MAX_REDIRECTS + 1) { hop ->
            validateAllowedUrl(current, initial = hop == 0, mirror = mirror)
            val connection = openConnection(current).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/octet-stream")
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
            }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw UpdateException(UpdateFailure.IncompleteRelease, "重定向缺少 Location")
                }
                current = URL(current, location)
            } else {
                return connection
            }
        }
        throw UpdateException(UpdateFailure.IncompleteRelease, "重定向次数过多")
    }

    /**
     * 直连：初始地址限定本仓库 release 资产路径，重定向只做 host 白名单；
     * 镜像：host 必须在配置的镜像域内，且 URL 必须包含本仓库 release 资产路径。
     */
    private fun validateAllowedUrl(url: URL, initial: Boolean, mirror: Boolean) {
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "拒绝非 https 下载地址")
        }
        val host = url.host?.lowercase(Locale.ROOT)
        val releasePath = "/${config.repository}/releases/download/"
        if (testAllowedHosts.isNotEmpty()) {
            if (host == null || host !in testAllowedHosts) {
                throw UpdateException(
                    UpdateFailure.IncompleteRelease,
                    "测试域名白名单拒绝：${url.host}",
                )
            }
            return
        }
        if (mirror) {
            if (initial) {
                if (host == null || host !in mirrorHosts) {
                    throw UpdateException(
                        UpdateFailure.IncompleteRelease,
                        "镜像域名不在白名单：${url.host}",
                    )
                }
                if (!url.toString().contains(releasePath)) {
                    throw UpdateException(UpdateFailure.IncompleteRelease, "镜像路径非法：${url.path}")
                }
            } else {
                // 镜像可能重定向到 GitHub CDN；重定向目标允许镜像域 + GitHub CDN 白名单（5f598bb）。
                if (host == null || (host !in mirrorHosts && host !in GITHUB_HOSTS)) {
                    throw UpdateException(
                        UpdateFailure.IncompleteRelease,
                        "镜像重定向域名不在白名单：${url.host}",
                    )
                }
            }
            return
        }
        if (host == null || host !in GITHUB_HOSTS) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "下载域名不在白名单：${url.host}")
        }
        if (initial && !url.path.orEmpty().startsWith(releasePath)) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "下载路径非法：${url.path}")
        }
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 20_000
        const val MIRROR_CONNECT_TIMEOUT_MS = 10_000
        const val MIRROR_READ_TIMEOUT_MS = 30_000
        const val MIN_SPARE_BYTES = 50L * 1024 * 1024
        const val DEFAULT_APK_BYTES = 80L * 1024 * 1024
        /** 分片下载时每片的最小字节数；过小的包自动走单流。 */
        const val MIN_SEGMENT_BYTES = 256L * 1024L
        /** 分段进度目录后缀（与 `.part` 同目录：`<part>.segments`）。 */
        const val SEGMENT_DIR_SUFFIX = ".segments"
        /** 单个分片遇到 Network/Timeout 时的最大重试次数（重试前保留已写入的字节，按续传语义继续）。 */
        const val SEGMENT_MAX_RETRIES = 2
        /** 分片重试的基础退避（毫秒，按第几次重试线性增长）。 */
        const val SEGMENT_RETRY_DELAY_MS = 200L

        /** 分段状态目录（测试可见）：`<目标目录>/<part 文件名>.segments`。 */
        internal fun segmentDirFor(part: File): File = File(part.parentFile, part.name + SEGMENT_DIR_SUFFIX)

        /** 解析 `Content-Range: bytes START-END/TOTAL` 的 START（测试可见）。 */
        internal fun contentRangeStart(header: String?): Long? =
            io.github.releasekite.core.internal.contentRangeStart(header)

        /** 流式 SHA-256（测试可见）。 */
        internal fun sha256Hex(file: File): String = io.github.releasekite.core.internal.sha256Hex(file)
    }
}
