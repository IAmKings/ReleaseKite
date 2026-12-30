package io.github.releasekite.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.releasekite.ReleaseKite

/**
 * 0.13.0：通知栏下载暂停/继续动作接收器。
 *
 * 仅由库内 Notification 的显式 PendingIntent 触发，manifest 中 `exported=false`；
 * Intent 只携带动作常量，不携带配置、下载地址或 token。进程被广播冷启动时，宿主按既有
 * 集成契约在 Application.onCreate() 调用 ReleaseKite.initialize()；未初始化时安全忽略并记录日志，
 * 不从 Intent 重建配置。
 */
class DownloadControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != ACTION_PAUSE && action != ACTION_RESUME) return
        if (!ReleaseKite.isInitialized()) {
            Log.w(TAG, "ReleaseKite 未初始化，忽略通知栏下载控制动作：$action")
            return
        }
        runCatching {
            when (action) {
                ACTION_PAUSE -> ReleaseKite.manager.pauseDownload()
                ACTION_RESUME -> ReleaseKite.manager.resumeDownload()
            }
        }.onFailure {
            Log.w(TAG, "处理通知栏下载控制动作失败：$action", it)
        }
    }

    companion object {
        private const val TAG = "ReleaseKite"
        const val ACTION_PAUSE = "io.github.releasekite.action.PAUSE_DOWNLOAD"
        const val ACTION_RESUME = "io.github.releasekite.action.RESUME_DOWNLOAD"
    }
}
