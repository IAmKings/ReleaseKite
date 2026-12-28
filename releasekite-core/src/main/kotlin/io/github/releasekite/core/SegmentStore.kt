package io.github.releasekite.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 单链接多分片下载的磁盘状态：`<part>.segments/` 目录、`plan` 文件、`segment-<i>` 进度、
 * 组装与清理。
 *
 * 不变量：
 * - `plan` 绑定资产身份（总长、分片数、版本/tag、资产路径、SHA-256），任一变化或不可读都
 *   丢弃旧分片重下；
 * - 每个分片文件长度就是该段已下载进度，长度超过段长视为损坏并清空整个目录；
 * - 组装后 `.part` 长度必须等于总长，IO 失败归类为 `FileUnavailable`。
 */
internal class SegmentStore(private val dir: File) {

    fun segmentFile(index: Int): File = File(dir, "segment-$index")

    private fun planText(info: UpdateInfo, segments: List<SegmentRange>): String = buildString {
        append("v1|").append(info.apkSizeBytes).append('|').append(segments.size)
        append('|').append(info.versionName).append('|').append(info.tagName)
        // 用 path 而不是完整 URL：同一资产经不同镜像/主机重试时仍能识别为同一内容。
        append('|').append(assetPath(info.apkUrl)).append('|').append(info.sha256.orEmpty())
    }

    /** 校验/初始化分段目录；不可复用时清空目录并写入新 plan。 */
    fun prepare(info: UpdateInfo, segments: List<SegmentRange>, allowResume: Boolean) {
        val planFile = File(dir, "plan")
        val expectedPlan = planText(info, segments)
        val usable = allowResume &&
            dir.isDirectory &&
            planFile.isFile &&
            runCatching { planFile.readText() }.getOrNull() == expectedPlan &&
            segments.all { segment ->
                val segmentFile = segmentFile(segment.index)
                !segmentFile.isFile || segmentFile.length() <= segment.length
            }
        if (!usable) {
            try {
                dir.deleteRecursively()
                if (!dir.mkdirs()) throw IOException("无法创建分段目录：$dir")
                planFile.writeText(expectedPlan)
            } catch (e: IOException) {
                throw UpdateException(UpdateFailure.FileUnavailable, "分段目录初始化失败：${e.message}")
            }
        }
    }

    /** 当前磁盘上可续传的分片字节总数。 */
    fun downloadedBytes(segments: List<SegmentRange>): Long = segments.sumOf { segment ->
        segmentFile(segment.index).takeIf { it.isFile }?.length() ?: 0L
    }

    /** 按序拼接所有分片为 `.part`；分片缺失/长度不符按网络不完整处理，IO 失败归类为文件问题。 */
    suspend fun assemble(segments: List<SegmentRange>, part: File, total: Long) {
        part.delete()
        try {
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                segments.forEach { segment ->
                    val segmentFile = segmentFile(segment.index)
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

    fun clear() {
        dir.deleteRecursively()
    }

    companion object {
        /** 分段进度目录：`<part>.segments`（与 `.part` 同目录）。 */
        fun dirFor(part: File): File = File(part.parentFile, part.name + ".segments")

        /**
         * 分片计划：每片至少 [HttpUpdateDownloader.MIN_SEGMENT_BYTES]；配置 ≤1 / 大小未知 /
         * 不足两片时返回空列表（走单流）。
         */
        fun planFor(totalBytes: Long, requested: Int): List<SegmentRange> {
            if (requested <= 1 || totalBytes <= 0L) return emptyList()
            val count = minOf(
                requested,
                (totalBytes / HttpUpdateDownloader.MIN_SEGMENT_BYTES).toInt().coerceAtLeast(1),
            )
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

        private fun assetPath(url: String): String =
            runCatching { URL(url).path }.getOrNull() ?: url
    }
}

/** 连续闭区间 `[start, endInclusive]` 的分片；`index` 用于分片文件名。 */
internal data class SegmentRange(val index: Int, val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1L
}
