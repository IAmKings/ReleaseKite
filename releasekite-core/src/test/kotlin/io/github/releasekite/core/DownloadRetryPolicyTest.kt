package io.github.releasekite.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.14.0 下载自动重试策略：失败分类、退避/抖动、预算与 TTL 计算。 */
class DownloadRetryPolicyTest {

    private fun config(
        baseDelayMs: Long = 30_000L,
        maxDelayMs: Long = 300_000L,
        maxRetries: Int = 2,
    ) = ReleaseKiteConfig(
        repository = "IAmKings/ZhiBox",
        downloadAutoRetryMaxRetries = maxRetries,
        downloadAutoRetryBaseDelayMs = baseDelayMs,
        downloadAutoRetryMaxDelayMs = maxDelayMs,
    )

    @Test
    fun retryableFailuresAreLimitedToTransientTransportErrors() {
        listOf(
            UpdateFailure.Network,
            UpdateFailure.Timeout,
            UpdateFailure.Http(500),
            UpdateFailure.Http(502),
            UpdateFailure.Http(503),
            UpdateFailure.Http(408),
            UpdateFailure.Http(425),
            UpdateFailure.Http(429),
            UpdateFailure.Http(400, rateLimited = true),
        ).forEach { failure ->
            assertTrue("应可自动重试：$failure", DownloadRetryPolicy.isRetryable(failure))
        }

        listOf(
            UpdateFailure.Parse,
            UpdateFailure.NoRelease,
            UpdateFailure.IncompleteRelease,
            UpdateFailure.NoChecksum,
            UpdateFailure.ChecksumMismatch,
            UpdateFailure.ApkInvalid,
            UpdateFailure.InsufficientSpace,
            UpdateFailure.InstallPermission,
            UpdateFailure.InstallFailed,
            UpdateFailure.FileUnavailable,
            UpdateFailure.Cancelled,
            UpdateFailure.ReleaseUnavailable,
            UpdateFailure.Http(400),
            UpdateFailure.Http(401),
            UpdateFailure.Http(404),
        ).forEach { failure ->
            assertFalse("不得自动重试：$failure", DownloadRetryPolicy.isRetryable(failure))
        }
    }

    @Test
    fun nonRetryableFailuresAreNeverRetried() {
        listOf(
            UpdateFailure.Parse,
            UpdateFailure.NoRelease,
            UpdateFailure.ChecksumMismatch,
            UpdateFailure.ApkInvalid,
            UpdateFailure.Cancelled,
            UpdateFailure.ReleaseUnavailable,
            UpdateFailure.Http(400),
            UpdateFailure.Http(404),
        ).forEach { failure ->
            assertFalse("$failure 不应安排自动重试", DownloadRetryPolicy.isRetryable(failure))
        }
        assertTrue(DownloadRetryPolicy.isRetryable(UpdateFailure.Http(599)))
        assertFalse(DownloadRetryPolicy.isRetryable(UpdateFailure.Http(600)))
    }

    @Test
    fun rateLimitedFailuresUseLongerBoundedBackoff() {
        val cfg = config(baseDelayMs = 10_000L, maxDelayMs = 50_000L)
        assertEquals(10_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network))
        assertEquals(20_000L, DownloadRetryPolicy.retryDelayMs(2, cfg, UpdateFailure.Network))
        assertEquals(40_000L, DownloadRetryPolicy.retryDelayMs(3, cfg, UpdateFailure.Network))
        assertEquals(50_000L, DownloadRetryPolicy.retryDelayMs(4, cfg, UpdateFailure.Network))

        listOf(UpdateFailure.Http(429), UpdateFailure.Http(503, rateLimited = true)).forEach { failure ->
            assertEquals(40_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, failure))
            assertEquals(50_000L, DownloadRetryPolicy.retryDelayMs(2, cfg, failure))
            assertEquals(50_000L, DownloadRetryPolicy.retryDelayMs(3, cfg, failure))
        }
        assertTrue(DownloadRetryPolicy.isRateLimited(UpdateFailure.Http(429)))
        assertFalse(DownloadRetryPolicy.isRateLimited(UpdateFailure.Http(503)))
    }

    @Test
    fun backoffIsBoundedAndDeterministicWithInjectedJitter() {
        val cfg = config()
        assertEquals(30_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network, 0.0))
        assertEquals(24_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network, -0.2))
        assertEquals(36_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network, 0.2))
        assertEquals(60_000L, DownloadRetryPolicy.retryDelayMs(2, cfg, UpdateFailure.Network, 0.0))
        assertEquals(48_000L, DownloadRetryPolicy.retryDelayMs(2, cfg, UpdateFailure.Network, -0.2))
        assertEquals(72_000L, DownloadRetryPolicy.retryDelayMs(2, cfg, UpdateFailure.Network, 0.2))
        assertEquals(120_000L, DownloadRetryPolicy.retryDelayMs(3, cfg, UpdateFailure.Network, 0.0))
        assertEquals(144_000L, DownloadRetryPolicy.retryDelayMs(3, cfg, UpdateFailure.Network, 0.2))
        assertEquals(240_000L, DownloadRetryPolicy.retryDelayMs(4, cfg, UpdateFailure.Network, 0.0))
        assertEquals(288_000L, DownloadRetryPolicy.retryDelayMs(4, cfg, UpdateFailure.Network, 0.2))
        assertEquals(300_000L, DownloadRetryPolicy.retryDelayMs(5, cfg, UpdateFailure.Network, 0.0))
        assertEquals(300_000L, DownloadRetryPolicy.retryDelayMs(5, cfg, UpdateFailure.Network, 0.2))
        assertEquals(240_000L, DownloadRetryPolicy.retryDelayMs(5, cfg, UpdateFailure.Network, -0.2))
        // 超出 ±20% 的注入值被夹紧，避免无界退避。
        assertEquals(36_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network, 1.0))
        assertEquals(24_000L, DownloadRetryPolicy.retryDelayMs(1, cfg, UpdateFailure.Network, -1.0))
        // base=max=0 时立即重试。
        val zero = config(baseDelayMs = 0L, maxDelayMs = 0L)
        assertEquals(0L, DownloadRetryPolicy.retryDelayMs(3, zero, UpdateFailure.Network, 0.2))

        assertEquals(24L * 60 * 60 * 1_000L, DownloadRetryPolicy.ttlMs(300_000L))
        assertEquals(26L * 60 * 60 * 1_000L, DownloadRetryPolicy.ttlMs(13L * 60 * 60 * 1_000L))
        assertEquals(5_000L, DownloadRetryPolicy.remainingDelayMs(1_700_000_005_000L, 1_700_000_000_000L))
        assertEquals(0L, DownloadRetryPolicy.remainingDelayMs(1_699_999_999_000L, 1_700_000_000_000L))
    }

    @Test
    fun retryBudgetAdvancesOnlyOnFailure() {
        val cfg = config(maxRetries = 2)
        assertTrue(DownloadRetryPolicy.canAutoRetry(1, cfg))
        assertTrue(DownloadRetryPolicy.canAutoRetry(2, cfg))
        assertFalse(DownloadRetryPolicy.canAutoRetry(3, cfg))
        assertFalse(DownloadRetryPolicy.canAutoRetry(1, cfg.copy(downloadAutoRetryMaxRetries = 0)))
        assertFalse(DownloadRetryPolicy.canAutoRetry(0, cfg))

        val max = cfg.copy(downloadAutoRetryMaxRetries = 5)
        assertTrue(DownloadRetryPolicy.canAutoRetry(5, max))
        assertFalse(DownloadRetryPolicy.canAutoRetry(6, max))
    }
}
