package io.github.releasekite.internal

import java.util.Locale

/** 下载速度/ETA 采样结果（0 = 尚无有效速度；-1 = ETA 未知）。 */
internal data class TransferMetrics(
    val bytesPerSecond: Long,
    val etaSeconds: Long,
)

/**
 * 用两个单调时钟采样点估算下载速度与 ETA。
 *
 * 不依赖墙钟（可单测）；时间差非正或字节回退时返回无速度/未知 ETA，避免回退/重试时显示负速度。
 */
internal fun estimateTransferMetrics(
    previousBytes: Long,
    previousElapsedMs: Long,
    currentBytes: Long,
    currentElapsedMs: Long,
    totalBytes: Long,
): TransferMetrics {
    val elapsedMs = currentElapsedMs - previousElapsedMs
    if (elapsedMs <= 0L || currentBytes < previousBytes) {
        return TransferMetrics(bytesPerSecond = 0L, etaSeconds = -1L)
    }
    val speed = ((currentBytes - previousBytes) * 1000L) / elapsedMs
    val eta = if (speed > 0L && totalBytes > 0L) {
        val remaining = (totalBytes - currentBytes).coerceAtLeast(0L)
        if (remaining == 0L) 0L else (remaining + speed - 1L) / speed
    } else {
        -1L
    }
    return TransferMetrics(bytesPerSecond = speed.coerceAtLeast(0L), etaSeconds = eta)
}

/**
 * 下载速度采样器：显式记录首个进度到达时的基线字节/时间，避免续传时把既有 `.part`/分片字节
 * 误算进第一秒速度；ticker 每次只对增量求速度。
 */
internal class TransferSampler {
    private var baselineBytes = -1L
    private var baselineAtMs = 0L

    @Synchronized
    fun markFirstProgress(bytes: Long, nowMs: Long) {
        if (baselineBytes < 0L) {
            baselineBytes = bytes
            baselineAtMs = nowMs
        }
    }

    @Synchronized
    fun sample(currentBytes: Long, nowMs: Long, totalBytes: Long): TransferMetrics {
        if (baselineBytes < 0L) {
            baselineBytes = currentBytes
            baselineAtMs = nowMs
            return TransferMetrics(bytesPerSecond = 0L, etaSeconds = -1L)
        }
        val metrics = estimateTransferMetrics(
            previousBytes = baselineBytes,
            previousElapsedMs = baselineAtMs,
            currentBytes = currentBytes,
            currentElapsedMs = nowMs,
            totalBytes = totalBytes,
        )
        baselineBytes = currentBytes
        baselineAtMs = nowMs
        return metrics
    }
}

/** 通知栏下载速度：0/负值返回空串；按 B/s、KB/s、MB/s、GB/s 自适应单位。 */
internal fun formatSpeedForNotification(bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0L) return ""
    val units = arrayOf("B/s", "KB/s", "MB/s", "GB/s")
    var value = bytesPerSecond.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) {
        "$bytesPerSecond B/s"
    } else {
        String.format(Locale.US, "%.1f %s", value, units[unit])
    }
}

/** 通知栏剩余时间：负数/未知返回 null；格式 45s / 2m 5s / 1h 2m。 */
internal fun formatEtaForNotification(etaSeconds: Long): String? {
    if (etaSeconds < 0L) return null
    val hours = etaSeconds / 3600L
    val minutes = (etaSeconds % 3600L) / 60L
    val seconds = etaSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}
