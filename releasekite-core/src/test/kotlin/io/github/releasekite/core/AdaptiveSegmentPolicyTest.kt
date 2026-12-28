package io.github.releasekite.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 0.6.0：自适应分片策略（网络类型 + 文件大小 + 下载带宽估计）。 */
class AdaptiveSegmentPolicyTest {

    private val mib = 1024L * 1024L

    @Test
    fun unmeteredLargeFilesScaleBySizeWithUpperBound() {
        assertEquals(2, AdaptiveSegmentPolicy.resolve(2 * mib, true, true))
        assertEquals(4, AdaptiveSegmentPolicy.resolve(8 * mib, true, true))
        assertEquals(6, AdaptiveSegmentPolicy.resolve(32 * mib, true, true))
        assertEquals(8, AdaptiveSegmentPolicy.resolve(64 * mib, true, true))
        assertEquals(8, AdaptiveSegmentPolicy.resolve(512 * mib, true, true))
    }

    @Test
    fun smallFilesOrMeteredNetworkStaySingleStreamByDefault() {
        assertEquals(1, AdaptiveSegmentPolicy.resolve(1 * mib - 1, true, true))
        assertEquals(1, AdaptiveSegmentPolicy.resolve(64 * mib, false, true))
        // 宿主可显式允许计量网络也走自适应
        assertEquals(8, AdaptiveSegmentPolicy.resolve(64 * mib, false, false))
    }

    @Test
    fun slowThroughputHintShrinksConcurrency() {
        // <256 KiB/s → 最多 2；<2 MiB/s → 最多 4；>=2 MiB/s → 按文件大小。
        assertEquals(2, AdaptiveSegmentPolicy.resolve(64 * mib, true, true, 128 * 1024))
        assertEquals(4, AdaptiveSegmentPolicy.resolve(64 * mib, true, true, 1024 * 1024))
        assertEquals(8, AdaptiveSegmentPolicy.resolve(64 * mib, true, true, 4 * 1024 * 1024))
        // 未知带宽（0）由文件大小兜底
        assertEquals(6, AdaptiveSegmentPolicy.resolve(32 * mib, true, true, 0L))
    }
}
