package io.github.releasekite.core

/**
 * 通知契约：由 manager 在下载完成/清理待安装记录时调用。
 *
 * 移植自 ZhiBox `UpdateNotifications` 的调用点；Android 实现（通知渠道、通知权限、
 * PendingIntent、`R.drawable` 图标）留在 `releasekite` 模块，core 不引任何 android.*。
 */
interface UpdateNotifier {
    /** 创建通知渠道等一次性准备；等价源 `UpdateNotifications.ensureChannel` 的调用点。 */
    fun prepare()

    /** 后台下载完成通知：用户点击进入应用并触发安装。 */
    fun notifyDownloadComplete(info: UpdateInfo)

    /** 取消完成通知（等价源 `UpdateNotifications.cancelComplete`）。 */
    fun cancelDownloadComplete()

    /**
     * 0.11.0：取消「发现新版本」后台提醒。
     *
     * 默认 no-op，保证旧自定义 notifier 源码/二进制兼容；Android 默认实现会清除
     * `UPDATE_AVAILABLE_NOTIFICATION_ID`。Manager 在用户 dismiss、关闭自动检查、切换通道、
     * 前台检查完成或开始下载时调用，避免旧通知残留。
     */
    fun cancelUpdateAvailable() {}

    /**
     * 0.13.0：下载进入暂停态时展示可继续的暂停通知。
     *
     * 默认 no-op，保证旧自定义 notifier 源码/二进制兼容；Android 默认实现以独立通知 id
     * 展示暂停态与「继续」动作。Manager 在暂停、进程重建恢复暂停快照时调用。
     */
    fun notifyDownloadPaused(
        info: UpdateInfo,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {}

    /**
     * 0.13.0：离开暂停态时清除暂停通知。
     *
     * 默认 no-op；Manager 在继续、取消、切换通道、开始新检查/下载、清理失效暂停快照时调用。
     * 应与正在进行的下载进度通知使用不同通知 id，避免 Worker 取消清理误删暂停通知。
     */
    fun cancelDownloadPaused() {}
}
