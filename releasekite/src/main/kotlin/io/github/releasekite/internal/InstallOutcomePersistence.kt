package io.github.releasekite.internal

import android.content.BroadcastReceiver
import android.util.Log

/**
 * 0.7.2：安装结果接收器落盘改到后台线程执行，避免在 `onReceive` 主线程做 SharedPreferences
 * 同步 commit；`goAsync()` 保留广播窗口直到 `finish()`，落盘/通知异常只记录日志、不崩溃应用。
 */
internal fun BroadcastReceiver.runInstallOutcomeAsync(work: () -> Unit) {
    val pendingResult = goAsync()
    Thread({
        try {
            work()
        } catch (e: Exception) {
            Log.w(TAG, "保存安装结果失败", e)
        } finally {
            pendingResult.finish()
        }
    }, "releasekite-install-outcome").apply {
        isDaemon = true
        start()
    }
}

private const val TAG = "ReleaseKite"
