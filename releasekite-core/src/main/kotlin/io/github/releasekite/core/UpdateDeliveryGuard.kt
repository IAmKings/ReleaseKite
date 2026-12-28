package io.github.releasekite.core

/** 一次下载结果交付的强类型 token；仅由 [UpdateDeliveryGuard.beginDelivery] 签发。 */
@JvmInline
internal value class DeliveryToken(val value: Long) {
    companion object {
        val None = DeliveryToken(0L)
    }
}

/**
 * 下载成功结果交付守卫（0.5.1）。
 *
 * 参考 Sonlet 的 `SessionGenerationGuard`（命令串行 + 交付窗口 + 代际/去重确认）：
 * - **退休 workId**：任务一旦失败/取消/被新下载替换，之后同一 workId 的 SUCCEEDED/RUNNING
 *   回调都是迟到结果，不能重新进入校验/安装；进程重启时守卫为空，历史 SUCCEEDED 仍按
 *   `consumedWorkId` 去重语义被消费。
 * - **交付 token**：SUCCEEDED 被接受后开启一次交付窗口（校验 → 落库 → 安装/通知）。切通道、
 *   新下载或失败会 revoke，旧 token 的校验结果、异步安装器回调都不能再改写状态/写 pending。
 * - **markDelivered**：同一 token 最多进入一次“落库/失败”交付，防止重复回调重复消费。
 * - **confirmDelivery**：交付进入终态后关闭窗口（Sonlet 的 confirmDelivered 对应物）。
 *
 * 线程模型：所有方法由 UpdateManager 在事件串行入口（transitionLock 内，或 eventLock +
 * transitionLock）调用；不自行加锁。
 */
internal class UpdateDeliveryGuard(
    private val maxRetiredWorkIds: Int = 64,
) {
    private var nextToken = 0L
    private var activeDeliveryToken = DeliveryToken.None
    private var deliveredToken = DeliveryToken.None
    private val retiredWorkIds = LinkedHashSet<String>()

    fun beginDelivery(): DeliveryToken {
        nextToken++
        val token = DeliveryToken(nextToken)
        activeDeliveryToken = token
        deliveredToken = DeliveryToken.None
        return token
    }

    fun canDeliver(token: DeliveryToken): Boolean =
        token != DeliveryToken.None && token == activeDeliveryToken

    fun markDelivered(token: DeliveryToken): Boolean {
        if (!canDeliver(token) || deliveredToken == token) return false
        deliveredToken = token
        return true
    }

    fun confirmDelivery(token: DeliveryToken) {
        if (activeDeliveryToken == token) {
            activeDeliveryToken = DeliveryToken.None
            deliveredToken = DeliveryToken.None
        }
    }

    fun revokeDelivery() {
        activeDeliveryToken = DeliveryToken.None
        deliveredToken = DeliveryToken.None
    }

    fun retireWorkId(workId: String?) {
        if (workId.isNullOrBlank()) return
        retiredWorkIds.remove(workId)
        retiredWorkIds.add(workId)
        while (retiredWorkIds.size > maxRetiredWorkIds) {
            val oldest = retiredWorkIds.first()
            retiredWorkIds.remove(oldest)
        }
    }

    fun isRetired(workId: String?): Boolean =
        workId != null && workId in retiredWorkIds

    internal fun retiredCount(): Int = retiredWorkIds.size
}
