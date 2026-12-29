package io.github.releasekite.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 0.6.0：下载速度/ETA 纯函数采样。 */
class DownloadMetricsTest {

    @Test
    fun estimatesSpeedAndRoundedUpEta() {
        val metrics = estimateTransferMetrics(
            previousBytes = 0L,
            previousElapsedMs = 1_000L,
            currentBytes = 2_048L,
            currentElapsedMs = 2_000L,
            totalBytes = 6_144L,
        )
        assertEquals(2_048L, metrics.bytesPerSecond)
        // remaining 4096 / 2048 = 2s
        assertEquals(2L, metrics.etaSeconds)
    }

    @Test
    fun unknownTotalGivesNoEtaAndZeroSpeedWhenNoNewBytes() {
        val noTotal = estimateTransferMetrics(0L, 0L, 1_000L, 1_000L, -1L)
        assertEquals(1_000L, noTotal.bytesPerSecond)
        assertEquals(-1L, noTotal.etaSeconds)

        val idle = estimateTransferMetrics(1_000L, 1_000L, 1_000L, 2_000L, 5_000L)
        assertEquals(0L, idle.bytesPerSecond)
        assertEquals(-1L, idle.etaSeconds)
    }

    @Test
    fun nonPositiveElapsedOrRewindingBytesAreRejected() {
        val badClock = estimateTransferMetrics(0L, 1_000L, 1_000L, 1_000L, 5_000L)
        assertEquals(0L, badClock.bytesPerSecond)
        assertEquals(-1L, badClock.etaSeconds)

        val rewound = estimateTransferMetrics(2_000L, 1_000L, 1_000L, 2_000L, 5_000L)
        assertEquals(0L, rewound.bytesPerSecond)
        assertEquals(-1L, rewound.etaSeconds)
    }

    @Test
    fun samplerIgnoresResumedBytesInFirstSampleWindow() {
        val sampler = TransferSampler()
        // 续传：首回调已有 10 MiB，基线必须是 10 MiB 而不是 0。
        sampler.markFirstProgress(bytes = 10L * 1024 * 1024, nowMs = 1_000L)
        val first = sampler.sample(
            currentBytes = 10L * 1024 * 1024 + 1024 * 1024,
            nowMs = 2_000L,
            totalBytes = 20L * 1024 * 1024,
        )
        assertEquals(1024L * 1024, first.bytesPerSecond)
        assertEquals(9L, first.etaSeconds)
    }

    @Test
    fun etaRoundsUpToAtLeastOneSecondAndZeroWhenComplete() {
        val partial = estimateTransferMetrics(0L, 0L, 1L, 1_000L, 1_001L)
        assertEquals(1L, partial.bytesPerSecond)
        // remaining 1000 bytes at 1 B/s -> 1000s
        assertEquals(1_000L, partial.etaSeconds)

        val complete = estimateTransferMetrics(0L, 0L, 2_000L, 1_000L, 2_000L)
        assertEquals(0L, complete.etaSeconds)
    }

    @Test
    fun formatsNotificationSpeedAndEta() {
        assertEquals("", formatSpeedForNotification(0L))
        assertEquals("512 B/s", formatSpeedForNotification(512L))
        assertEquals("1.5 KB/s", formatSpeedForNotification(1536L))
        assertEquals("2.0 MB/s", formatSpeedForNotification(2L * 1024 * 1024))
        assertEquals("1.0 GB/s", formatSpeedForNotification(1024L * 1024 * 1024))
        assertEquals("45s", formatEtaForNotification(45L))
        assertEquals("2m 5s", formatEtaForNotification(125L))
        assertEquals("1h 2m", formatEtaForNotification(3720L))
        assertNull(formatEtaForNotification(-1L))
    }
}
