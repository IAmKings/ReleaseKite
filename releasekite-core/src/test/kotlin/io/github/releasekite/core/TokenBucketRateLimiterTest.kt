package io.github.releasekite.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.8.0：令牌桶限速器确定性回归（虚拟时钟/可控等待）。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenBucketRateLimiterTest {

    @Test
    fun initialBurstAllowsCapacityThenThrottlesAtConfiguredRate() = runBlocking {
        var now = 0L
        var waited = 0L
        val limiter = TokenBucketRateLimiter(
            bytesPerSecond = 1_000L,
            clockNanos = { now },
            sleepNanos = { nanos ->
                waited += nanos
                now += nanos
            },
        )

        limiter.acquire(1_000L)
        assertEquals(0L, waited)
        limiter.acquire(1_000L)
        assertEquals(1_000_000_000L, waited)
        assertEquals(1_000_000_000L, now)
    }

    @Test
    fun largeAcquireSplitsIntoCapacitySlices() = runBlocking {
        var now = 0L
        var waited = 0L
        val limiter = TokenBucketRateLimiter(
            bytesPerSecond = 500L,
            clockNanos = { now },
            sleepNanos = { nanos ->
                waited += nanos
                now += nanos
            },
        )

        limiter.acquire(1_250L)
        // 首 500B 使用初始突发；剩余 750B 按 500B/s 需要 1.5s。
        assertEquals(1_500_000_000L, waited)
    }

    @Test
    fun concurrentAcquiresShareBucketAndAggregateRate() = runTest {
        val limiter = TokenBucketRateLimiter(
            bytesPerSecond = 1_000L,
            clockNanos = { testScheduler.currentTime * 1_000_000L },
            sleepNanos = { nanos -> delay((nanos + 999_999L) / 1_000_000L) },
        )
        val jobs = List(4) { launch { limiter.acquire(500L) } }
        advanceUntilIdle()
        jobs.forEach { assertTrue(it.isCompleted) }
        // 总量 2000B：首 1000B 突发，剩余 1000B 在 1000B/s 下需要 1s 虚拟时间。
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun cancellationInterruptsThrottleWait() = runTest {
        val limiter = TokenBucketRateLimiter(
            bytesPerSecond = 100L,
            clockNanos = { testScheduler.currentTime * 1_000_000L },
            sleepNanos = { nanos -> delay((nanos + 999_999L) / 1_000_000L) },
        )
        limiter.acquire(100L)
        var cancelled = false
        val job = launch {
            try {
                limiter.acquire(100L)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        runCurrent()
        assertTrue(job.isActive)
        job.cancel()
        job.join()
        assertTrue(cancelled)
    }
}
