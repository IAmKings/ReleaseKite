package io.github.releasekite.core

import kotlinx.coroutines.delay

/** 0.8.0：下载限速抽象（测试可注入计数/虚拟时钟实现）。 */
internal interface TransferThrottle {
    /** 申请 [bytes] 字节的读取配额；不足时挂起等待（可取消）。 */
    suspend fun acquire(bytes: Long)
}

/**
 * 0.8.0：令牌桶限速器。
 *
 * - 速率 = [bytesPerSecond] 字节/秒；桶容量为 1 秒配额（允许首秒突发，长期平均不超过上限）；
 * - 令牌按单调时钟（[clockNanos]）补充；等待通过可挂起 [sleepNanos] 执行，默认使用 `delay`，
 *   因此取消/超时会直接中断等待；
 * - 单次申请超过桶容量时按桶容量切片循环，不会因低速率 + 大读取块而无法满足；
 * - 时钟与等待函数可注入，供确定性单测使用。
 */
internal class TokenBucketRateLimiter(
    private val bytesPerSecond: Long,
    private val clockNanos: () -> Long = System::nanoTime,
    private val sleepNanos: suspend (Long) -> Unit = { nanos ->
        if (nanos > 0L) delay((nanos + 999_999L) / 1_000_000L)
    },
) : TransferThrottle {

    init {
        require(bytesPerSecond > 0L) { "bytesPerSecond 必须 > 0" }
    }

    private val capacity = bytesPerSecond.toDouble()
    private var tokens = capacity
    private var lastRefillNanos = clockNanos()
    private val lock = Any()

    override suspend fun acquire(bytes: Long) {
        if (bytes <= 0L) return
        var remaining = bytes
        while (remaining > 0L) {
            val slice = minOf(remaining, bytesPerSecond)
            var waitNanos = 0L
            synchronized(lock) {
                val now = clockNanos()
                val elapsed = (now - lastRefillNanos).coerceAtLeast(0L)
                if (elapsed > 0L) {
                    tokens = minOf(
                        capacity,
                        tokens + elapsed.toDouble() * bytesPerSecond / 1_000_000_000.0,
                    )
                    lastRefillNanos = now
                }
                if (tokens >= slice.toDouble()) {
                    tokens -= slice
                    remaining -= slice
                } else {
                    val deficit = slice - tokens
                    waitNanos = ((deficit * 1_000_000_000.0) / bytesPerSecond)
                        .toLong()
                        .coerceAtLeast(1L)
                }
            }
            if (waitNanos > 0L) sleepNanos(waitNanos)
        }
    }
}
