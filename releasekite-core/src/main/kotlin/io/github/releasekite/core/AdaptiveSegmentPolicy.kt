package io.github.releasekite.core

/**
 * 0.6.0 自适应分片策略（纯函数，便于 JVM 单测）。
 *
 * 约定：
 * - `downloadSegments=1` 明确关闭分片；`2..16` 明确固定分片数（显式配置优先，不进入本策略）；
 * - `downloadSegments=0` 启用自适应：默认只在非计量网络（Wi‑Fi/以太网）对大文件启用；
 * - 文件越大允许的分片数越多（1MiB 起步，最高 8），网络下行带宽估计（Android
 *   `NetworkCapabilities.linkDownstreamBandwidthKbps`）过慢时收缩并发，避免慢网放大竞争。
 *
 * 真正的最小片长仍由 [SegmentStore.planFor] 按 256KiB 再裁剪，本策略只决定目标并发数。
 */
internal object AdaptiveSegmentPolicy {
    /** 自适应模式的最小文件大小：1 MiB；小文件继续走单流。 */
    const val MIN_ADAPTIVE_FILE_BYTES: Long = 1L * 1024 * 1024
    const val MAX_ADAPTIVE_SEGMENTS: Int = 8
    const val SLOW_NETWORK_BYTES_PER_SECOND: Long = 256L * 1024
    const val MEDIUM_NETWORK_BYTES_PER_SECOND: Long = 2L * 1024 * 1024

    fun resolve(
        totalBytes: Long,
        isUnmeteredNetwork: Boolean,
        unmeteredOnly: Boolean,
        throughputHintBytesPerSecond: Long = 0L,
    ): Int {
        if (unmeteredOnly && !isUnmeteredNetwork) return 1
        if (totalBytes < MIN_ADAPTIVE_FILE_BYTES) return 1
        val sizeBased = when {
            totalBytes >= 64L * 1024 * 1024 -> 8
            totalBytes >= 32L * 1024 * 1024 -> 6
            totalBytes >= 8L * 1024 * 1024 -> 4
            else -> 2
        }
        val throughputBased = when {
            throughputHintBytesPerSecond <= 0L -> sizeBased
            throughputHintBytesPerSecond < SLOW_NETWORK_BYTES_PER_SECOND -> 2
            throughputHintBytesPerSecond < MEDIUM_NETWORK_BYTES_PER_SECOND -> minOf(sizeBased, 4)
            else -> sizeBased
        }
        return throughputBased.coerceIn(1, MAX_ADAPTIVE_SEGMENTS)
    }
}
