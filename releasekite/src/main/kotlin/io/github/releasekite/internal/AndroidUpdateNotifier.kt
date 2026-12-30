package io.github.releasekite.internal

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.releasekite.R
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateNotifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用更新通知（契约 §2）：渠道 `releasekite_update`，进度 4201 / 完成 4202 / 更新可用 4204、
 * PendingIntent requestCode 4203/4205，小图标 `R.drawable.releasekite_ic_notification`。
 *
 * 与 ZhiBox `UpdateNotifications` 的差异：
 * - 通知点击不再硬编码宿主 MainActivity，而是用 PackageManager 的 launch intent 打开宿主，
 *   并携带 [EXTRA_INSTALL_UPDATE] 供宿主决定是否立即 `installDownloadedIfReady()`；
 * - 进度通知/取消是 Android 实现细节（契约 §2），以 public 方法供 Worker 使用，
 *   core 的 [UpdateNotifier] 接口保持 prepare/notifyDownloadComplete/cancelDownloadComplete。
 */
class AndroidUpdateNotifier(context: Context) : UpdateNotifier {

    private val appContext = context.applicationContext
    private val permissionWarningLogged = AtomicBoolean(false)

    /** 创建通知渠道；重复调用幂等（渠道已存在时直接返回）。 */
    override fun prepare() {
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    appContext.getString(R.string.releasekite_notification_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = appContext.getString(R.string.releasekite_notification_channel_desc)
                    setShowBadge(false)
                },
            )
        }.onFailure {
            Log.w(TAG, "创建更新通知渠道失败（更新通知不可用，下载/安装不受影响）", it)
        }
    }

    /** 前台服务/通知栏进度通知（不直接 notify；由 Worker 的 setForeground 负责）。 */
    fun progressNotification(
        info: UpdateInfo,
        downloadedBytes: Long,
        totalBytes: Long,
        bytesPerSecond: Long = 0L,
        etaSeconds: Long = -1L,
    ): Notification {
        prepare()
        val total = totalBytes.takeIf { it > 0 }
        val pct = if (total != null) {
            (downloadedBytes * 100 / total).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val speedText = formatSpeedForNotification(bytesPerSecond)
        val etaText = formatEtaForNotification(etaSeconds)
        val contentText = when {
            speedText.isNotEmpty() && etaText != null -> appContext.getString(
                R.string.releasekite_notification_progress_text_speed_eta,
                info.versionName,
                pct,
                speedText,
                etaText,
            )

            speedText.isNotEmpty() -> appContext.getString(
                R.string.releasekite_notification_progress_text_speed,
                info.versionName,
                pct,
                speedText,
            )

            else -> appContext.getString(
                R.string.releasekite_notification_progress_text,
                info.versionName,
                pct,
            )
        }
        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.releasekite_ic_notification)
            .setContentTitle(appContext.getString(R.string.releasekite_notification_progress_title))
            .setContentText(contentText)
            .setProgress(100, pct, total == null)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .addAction(
                R.drawable.releasekite_ic_pause,
                appContext.getString(R.string.releasekite_notification_action_pause),
                controlPendingIntent(
                    DownloadControlReceiver.ACTION_PAUSE,
                    REQUEST_PAUSE,
                ),
            )
            .build()
    }

    /**
     * 更新通知栏进度（轮询调用；权限被拒/渠道关闭时跳过并记录一次警告）。
     *
     * 通知是 **best-effort**：Android 13+ 的 POST_NOTIFICATIONS 与系统渠道开关已由
     * [canPostNotifications] 在调用前检查，`runCatching` 再兜底 SecurityException；
     * 权限被拒时通知不可见并输出警告日志，但下载/校验/前台续装链路完全不受影响（源实现同样 best-effort）。
     * 因此这里用 @SuppressLint 声明「已显式检查 + 已处理异常」，而不是把检查内联到 notify 紧邻处重复。
     */
    @SuppressLint("MissingPermission")
    fun notifyProgress(
        info: UpdateInfo,
        downloadedBytes: Long,
        totalBytes: Long,
        bytesPerSecond: Long = 0L,
        etaSeconds: Long = -1L,
    ) {
        runCatching {
            if (!canPostNotifications()) return
            NotificationManagerCompat.from(appContext).notify(
                PROGRESS_NOTIFICATION_ID,
                progressNotification(
                    info,
                    downloadedBytes,
                    totalBytes,
                    bytesPerSecond,
                    etaSeconds,
                ),
            )
        }.onFailure {
            Log.w(TAG, "更新进度通知发送失败（请检查 POST_NOTIFICATIONS 与通知渠道）", it)
        }
    }

    /** 下载结束（成功/失败/取消）时清掉常驻进度通知。 */
    fun cancelProgress() {
        runCatching { NotificationManagerCompat.from(appContext).cancel(PROGRESS_NOTIFICATION_ID) }
    }

    /**
     * 0.13.0：下载进入暂停态时展示的可继续通知。
     *
     * 使用独立通知 id（[PAUSED_NOTIFICATION_ID]），不与 Worker 的进度/FGS 通知共用；
     * 用户点击「继续」只发送显式内部广播，不在 Intent 中携带配置或任何鉴权信息。
     */
    fun pausedNotification(
        info: UpdateInfo,
        downloadedBytes: Long,
        totalBytes: Long,
    ): Notification {
        prepare()
        val total = totalBytes.takeIf { it > 0 }
        val pct = if (total != null) {
            (downloadedBytes * 100 / total).coerceIn(0L, 100L).toInt()
        } else {
            0
        }
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.releasekite_ic_notification)
            .setContentTitle(appContext.getString(R.string.releasekite_notification_paused_title))
            .setContentText(
                appContext.getString(
                    R.string.releasekite_notification_paused_text,
                    info.versionName,
                    pct,
                ),
            )
            .setProgress(100, pct, total == null)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(true)
            .addAction(
                R.drawable.releasekite_ic_resume,
                appContext.getString(R.string.releasekite_notification_action_resume),
                controlPendingIntent(
                    DownloadControlReceiver.ACTION_RESUME,
                    REQUEST_RESUME,
                ),
            )
        launchPendingIntent(
            includeInstall = false,
            requestCode = REQUEST_PAUSED_VIEW,
        )?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    override fun notifyDownloadPaused(
        info: UpdateInfo,
        downloadedBytes: Long,
        totalBytes: Long,
    ) {
        runCatching {
            if (!canPostNotifications()) return
            NotificationManagerCompat.from(appContext).notify(
                PAUSED_NOTIFICATION_ID,
                pausedNotification(info, downloadedBytes, totalBytes),
            )
        }.onFailure {
            Log.w(TAG, "暂停下载通知发送失败（请检查 POST_NOTIFICATIONS 与通知渠道）", it)
        }
    }

    override fun cancelDownloadPaused() {
        runCatching { NotificationManagerCompat.from(appContext).cancel(PAUSED_NOTIFICATION_ID) }
    }

    /**
     * 后台下载完成通知：点击进入宿主应用并携带安装标记。
     *
     * 与 [notifyProgress] 相同的 best-effort 语义：权限/渠道检查在前（[canPostNotifications]），
     * `runCatching` 兜底 SecurityException；通知不可见不影响 APK 已持久化到 UpdateStore，
     * 用户下次回到应用时 Manager 仍会自动续装（`onAppResumed → installDownloadedIfReady`）。
     */
    @SuppressLint("MissingPermission")
    override fun notifyDownloadComplete(info: UpdateInfo) {
        runCatching {
            prepare()
            cancelUpdateAvailable()
            if (!canPostNotifications()) return
            val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.releasekite_ic_notification)
                .setContentTitle(
                    appContext.getString(R.string.releasekite_notification_complete_title),
                )
                .setContentText(
                    appContext.getString(
                        R.string.releasekite_notification_complete_text,
                        info.versionName,
                    ),
                )
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
            launchPendingIntent()?.let { builder.setContentIntent(it) }
            NotificationManagerCompat.from(appContext)
                .notify(COMPLETE_NOTIFICATION_ID, builder.build())
        }.onFailure {
            Log.w(TAG, "下载完成通知发送失败（请检查 POST_NOTIFICATIONS 与通知渠道）", it)
        }
    }

    override fun cancelDownloadComplete() {
        runCatching { NotificationManagerCompat.from(appContext).cancel(COMPLETE_NOTIFICATION_ID) }
    }

    /**
     * 0.11.0 后台周期检查发现可用新版本时的通知（best-effort；点击打开宿主应用）。
     * 与下载完成通知分离：展示「有新版本」而非「点击安装」，安装标记不会误触发。
     */
    fun updateAvailableNotification(info: UpdateInfo): Notification {
        prepare()
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.releasekite_ic_notification)
            .setContentTitle(appContext.getString(R.string.releasekite_notification_available_title))
            .setContentText(
                appContext.getString(
                    R.string.releasekite_notification_available_text,
                    info.versionName,
                ),
            )
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        launchPendingIntent(includeInstall = false, requestCode = REQUEST_VIEW_UPDATE)?.let {
            builder.setContentIntent(it)
        }
        return builder.build()
    }

    @SuppressLint("MissingPermission")
    fun notifyUpdateAvailable(info: UpdateInfo) {
        runCatching {
            if (!canPostNotifications()) return
            NotificationManagerCompat.from(appContext)
                .notify(UPDATE_AVAILABLE_NOTIFICATION_ID, updateAvailableNotification(info))
        }.onFailure {
            Log.w(TAG, "发现新版本通知发送失败（请检查 POST_NOTIFICATIONS 与通知渠道）", it)
        }
    }

    override fun cancelUpdateAvailable() {
        runCatching { NotificationManagerCompat.from(appContext).cancel(UPDATE_AVAILABLE_NOTIFICATION_ID) }
    }

    /**
     * 宿主启动入口的 PendingIntent：库态下不引用宿主 Activity 类名，
     * 用 `getLaunchIntentForPackage` + 安装标记 extra（宿主在入口读取并调用安装）。
     */
    private fun launchPendingIntent(
        includeInstall: Boolean = true,
        requestCode: Int = REQUEST_INSTALL,
    ): PendingIntent? {
        val launch = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
            ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (includeInstall) launch.putExtra(EXTRA_INSTALL_UPDATE, true)
        return PendingIntent.getActivity(
            appContext,
            requestCode,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun controlPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(appContext, DownloadControlReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            warnPermissionOnce(
                "缺少 POST_NOTIFICATIONS 权限（Android 13+ 运行时权限）：更新通知不可见；" +
                    "请在 Host 中请求通知权限或在系统设置中开启（下载/安装继续）",
            )
            return false
        }
        val enabled = runCatching {
            NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        }.getOrElse {
            Log.w(TAG, "读取通知开关失败，按通知不可用处理", it)
            false
        }
        if (!enabled) {
            warnPermissionOnce(
                "系统通知已关闭：更新通知不可见；请在系统设置中为应用开启通知（下载/安装继续）",
            )
        }
        return enabled
    }

    private fun warnPermissionOnce(message: String) {
        if (permissionWarningLogged.compareAndSet(false, true)) {
            Log.w(TAG, message)
        }
    }

    companion object {
        private const val TAG = "ReleaseKite"

        /** 通知渠道 id（契约 §2）。 */
        const val CHANNEL_ID = "releasekite_update"

        /** 下载进度/前台服务通知 id（契约 §2）。 */
        const val PROGRESS_NOTIFICATION_ID = 4201

        /** 下载完成通知 id（契约 §2）。 */
        const val COMPLETE_NOTIFICATION_ID = 4202

        /** 「点击安装」PendingIntent requestCode（契约 §2）。 */
        const val REQUEST_INSTALL = 4203

        /** 0.11.0：后台周期检查「发现新版本」通知 id。 */
        const val UPDATE_AVAILABLE_NOTIFICATION_ID = 4204

        /** 0.11.0：「发现新版本」点击打开宿主的 PendingIntent requestCode。 */
        const val REQUEST_VIEW_UPDATE = 4205

        /** 0.13.0：下载暂停通知 id（独立于 Worker 的前台服务进度通知）。 */
        const val PAUSED_NOTIFICATION_ID = 4206

        /** 0.13.0：通知栏「暂停」动作 PendingIntent requestCode。 */
        const val REQUEST_PAUSE = 4207

        /** 0.13.0：通知栏「继续」动作 PendingIntent requestCode。 */
        const val REQUEST_RESUME = 4208

        /** 0.13.0：暂停通知正文点击打开宿主的 PendingIntent requestCode。 */
        const val REQUEST_PAUSED_VIEW = 4209

        /** 通知点击时附带给宿主的 extra：宿主入口可据此调用 installDownloadedIfReady()。 */
        const val EXTRA_INSTALL_UPDATE = "io.github.releasekite.extra.INSTALL_UPDATE"
    }
}
