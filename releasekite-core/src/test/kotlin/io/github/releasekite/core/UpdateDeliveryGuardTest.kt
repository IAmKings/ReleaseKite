package io.github.releasekite.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.5.1：参考 Sonlet SessionGenerationGuard 的下载成功结果交付守卫。 */
class UpdateDeliveryGuardTest {

    @Test
    fun beginDeliveryInvalidatesOlderToken() {
        val guard = UpdateDeliveryGuard()
        val first = guard.beginDelivery()
        val second = guard.beginDelivery()
        assertTrue(first != second)
        assertFalse("旧交付 token 在新交付开始后必须失效", guard.canDeliver(first))
        assertTrue(guard.canDeliver(second))
    }

    @Test
    fun markDeliveredAllowsOnlyOnceAndConfirmClosesWindow() {
        val guard = UpdateDeliveryGuard()
        val token = guard.beginDelivery()
        assertTrue(guard.markDelivered(token))
        assertFalse("同一 token 不得重复进入落库/安装交付", guard.markDelivered(token))
        guard.confirmDelivery(token)
        assertFalse("确认后交付窗口关闭", guard.canDeliver(token))
        assertFalse("已确认 token 不能再次交付", guard.markDelivered(token))
    }

    @Test
    fun revokeClosesWindowAndStaleTokenIsRejected() {
        val guard = UpdateDeliveryGuard()
        val token = guard.beginDelivery()
        guard.revokeDelivery()
        assertFalse(guard.canDeliver(token))
        assertFalse(guard.markDelivered(token))
        guard.confirmDelivery(token)
        assertFalse(guard.canDeliver(token))
    }

    @Test
    fun retiredWorkIdsAreBoundedAndNewestRetained() {
        val guard = UpdateDeliveryGuard(maxRetiredWorkIds = 3)
        guard.retireWorkId("work-1")
        guard.retireWorkId("work-2")
        guard.retireWorkId("work-3")
        guard.retireWorkId("work-4")
        assertEquals(3, guard.retiredCount())
        assertFalse("最旧退休 workId 应被淘汰", guard.isRetired("work-1"))
        assertTrue(guard.isRetired("work-2"))
        assertTrue(guard.isRetired("work-4"))
        // 重复退休同一 workId 不会占用新槽位，最新位置刷新。
        guard.retireWorkId("work-2")
        assertEquals(3, guard.retiredCount())
        assertTrue(guard.isRetired("work-2"))
        assertTrue(guard.isRetired("work-3"))
    }
}
