package io.github.releasekite.core

/**
 * 0.14.0 下载自动重试策略（M0 清理/校验阶段）。
 *
 * 这里只承载状态有效性与目标一致性判断；自动重试调度与退避计算在后续实现阶段补充。
 * 位于 core 且不依赖 Android，测试/Manager 共用同一判定，避免 Store 与 Manager 口径漂移。
 */
internal object DownloadRetryPolicy {

    /** M0 约定：重试状态最短 TTL 为 24h，且不早于 2 倍最大退避。 */
    internal const val STATE_TTL_FLOOR_MS = 24L * 60 * 60 * 1_000L

    /** 容忍轻微时钟回拨/调时的未来截止时间容差。 */
    internal const val CLOCK_SKEW_TOLERANCE_MS = 5L * 60 * 1_000L

    internal fun ttlMs(maxDelayMs: Long): Long {
        val doubled = if (maxDelayMs > Long.MAX_VALUE / 2) {
            Long.MAX_VALUE
        } else {
            maxDelayMs * 2
        }
        return maxOf(STATE_TTL_FLOOR_MS, doubled)
    }

    internal fun isRetryStateValid(
        state: DownloadRetryState,
        config: ReleaseKiteConfig,
        now: Long,
        channel: UpdateChannel,
        currentVersionName: String,
    ): Boolean {
        if (state.channel != channel) return false
        if (!isNewerVersion(state.info.versionName, currentVersionName)) return false
        if (config.downloadAutoRetryMaxRetries <= 0) return false
        if (state.autoRetryNumber !in 1..config.downloadAutoRetryMaxRetries) return false
        if (state.updatedAtMillis <= 0L) return false
        if (now - state.updatedAtMillis > ttlMs(config.downloadAutoRetryMaxDelayMs)) return false
        if (state.nextRetryAtMillis < 0L) return false
        val maxFuture = config.downloadAutoRetryMaxDelayMs
            .coerceAtMost(Long.MAX_VALUE - CLOCK_SKEW_TOLERANCE_MS) +
            CLOCK_SKEW_TOLERANCE_MS
        if (state.nextRetryAtMillis - now > maxFuture) return false
        return true
    }

    internal fun sameRetryTarget(state: DownloadRetryState, info: UpdateInfo): Boolean {
        val saved = state.info
        return saved.versionName == info.versionName &&
            saved.tagName == info.tagName &&
            saved.apkUrl == info.apkUrl &&
            saved.apkSizeBytes == info.apkSizeBytes &&
            saved.sha256 == info.sha256 &&
            saved.sha256Url == info.sha256Url
    }
}
