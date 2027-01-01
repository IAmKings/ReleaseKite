package io.github.releasekite.core

import kotlin.math.roundToLong

/**
 * 0.14.0 下载自动重试策略。
 *
 * 位于 core 且不依赖 Android，测试/Manager 共用同一判定，避免 Store 与 Manager 口径漂移。
 */
internal object DownloadRetryPolicy {

    /** M0 约定：重试状态最短 TTL 为 24h，且不早于 2 倍最大退避。 */
    internal const val STATE_TTL_FLOOR_MS = 24L * 60 * 60 * 1_000L

    /** 容忍轻微时钟回拨/调时的未来截止时间容差。 */
    internal const val CLOCK_SKEW_TOLERANCE_MS = 5L * 60 * 1_000L

    /** 固定策略：指数退避倍率 2。 */
    private const val BACKOFF_MULTIPLIER = 2L

    /** 固定策略：限流失败退避倍率 4。 */
    private const val RATE_LIMIT_MULTIPLIER = 4L

    /** 固定策略：退避抖动 ±20%。 */
    internal const val JITTER_FRACTION = 0.2

    /** 只有瞬时传输/限流错误可自动重试；解析、校验、安装、释放下架等一律不重试。 */
    internal fun isRetryable(failure: UpdateFailure): Boolean = when (failure) {
        UpdateFailure.Network,
        UpdateFailure.Timeout,
        -> true

        is UpdateFailure.Http -> failure.rateLimited ||
            failure.code == 408 ||
            failure.code == 425 ||
            failure.code == 429 ||
            failure.code in 500..599

        else -> false
    }

    /** HTTP 429 或明确 rateLimited 的 Http 失败使用更长退避。 */
    internal fun isRateLimited(failure: UpdateFailure): Boolean =
        failure is UpdateFailure.Http && (failure.rateLimited || failure.code == 429)

    /** 是否还允许安排第 [nextRetryNumber] 次自动重试；`maxRetries=0` 时始终关闭。 */
    internal fun canAutoRetry(nextRetryNumber: Int, config: ReleaseKiteConfig): Boolean =
        config.downloadAutoRetryMaxRetries > 0 &&
            nextRetryNumber in 1..config.downloadAutoRetryMaxRetries

    /**
     * 第 [retryNumber] 次自动重试（从 1 开始）的等待时间。
     *
     * 公式：`min(maxDelay, baseDelay × 2^(retryNumber-1) × (rateLimited ? 4 : 1))`，
     * 再对结果应用 `±JITTER_FRACTION`（默认 ±20%）抖动并夹紧到 `0..maxDelay`。
     * [jitterFraction] 由调用方注入（-0.2..0.2，超出范围会被夹紧），便于确定性测试。
     */
    internal fun retryDelayMs(
        retryNumber: Int,
        config: ReleaseKiteConfig,
        failure: UpdateFailure,
        jitterFraction: Double = 0.0,
    ): Long {
        val maxDelay = config.downloadAutoRetryMaxDelayMs
        var delay = config.downloadAutoRetryBaseDelayMs.coerceAtMost(maxDelay)
        if (delay == 0L || maxDelay == 0L) return 0L
        if (isRateLimited(failure)) {
            delay = saturatedMultiply(delay, RATE_LIMIT_MULTIPLIER, maxDelay)
        }
        var remainingSteps = (retryNumber.coerceAtLeast(1) - 1)
        while (remainingSteps > 0 && delay < maxDelay) {
            delay = saturatedMultiply(delay, BACKOFF_MULTIPLIER, maxDelay)
            remainingSteps--
        }
        val clampedJitter = jitterFraction.coerceIn(-JITTER_FRACTION, JITTER_FRACTION)
        val jittered = (delay.toDouble() * (1.0 + clampedJitter)).roundToLong()
        return jittered.coerceIn(0L, maxDelay)
    }

    private fun saturatedMultiply(value: Long, factor: Long, cap: Long): Long {
        if (value <= 0L || cap <= 0L) return 0L
        if (value > cap / factor) return cap
        return minOf(cap, value * factor)
    }

    /** 恢复时计算距离绝对截止时间的剩余等待；已过期返回 0（立即重试）。 */
    internal fun remainingDelayMs(nextRetryAtMillis: Long, now: Long): Long =
        if (nextRetryAtMillis <= now) 0L else nextRetryAtMillis - now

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
