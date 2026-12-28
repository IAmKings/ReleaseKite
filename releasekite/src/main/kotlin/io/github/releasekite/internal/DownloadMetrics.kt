package io.github.releasekite.internal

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
