package io.github.releasekite.internal

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.releasekite.ReleaseKite
import io.github.releasekite.core.BackgroundCheckResult
import io.github.releasekite.core.UpdateFailure
import kotlinx.coroutines.CancellationException

/**
 * 0.11.0 后台周期更新检查 Worker。
 *
 * 复用门面持有的 [io.github.releasekite.core.UpdateManager]（含自定义 UpdateSource/config/store），
 * 通过 [io.github.releasekite.core.UpdateManager.checkForUpdateInBackground] 在后台检查：
 * - 发现可提示的新版本 → 发「发现新版本」通知（点击打开宿主，不携带安装标记）；
 * - 无更新/灰度未命中/已取消/服务端版本消失 → 取消旧「发现新版本」通知；
 * - 自动检查关闭、应用在前台、下载/安装进行中 → 跳过；
 * - 检查失败保持周期任务存活，只记录日志，不做高频重试。
 */
class ReleaseKitePeriodicCheckWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val environment = AndroidUpdateEnvironment(applicationContext)
        if (!ReleaseKite.isInitialized()) {
            environment.log("ReleaseKite 周期检查跳过：尚未初始化")
            return Result.success()
        }
        val result = try {
            ReleaseKite.manager.checkForUpdateInBackground()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            environment.log("ReleaseKite 周期检查异常", e)
            return Result.retry()
        }
        val notifier = AndroidUpdateNotifier(applicationContext)
        when (result) {
            is BackgroundCheckResult.UpdateAvailable -> notifier.notifyUpdateAvailable(result.info)
            is BackgroundCheckResult.UpToDate,
            is BackgroundCheckResult.Dismissed,
            is BackgroundCheckResult.RolloutPending,
            -> notifier.cancelUpdateAvailable()

            is BackgroundCheckResult.Failed -> {
                Log.w(
                    "ReleaseKite",
                    "ReleaseKite 周期检查失败：${result.failure}" +
                        "（持续 Network 请确认 INTERNET 权限未被宿主移除）",
                )
                if (result.failure == UpdateFailure.NoRelease) notifier.cancelUpdateAvailable()
            }

            BackgroundCheckResult.Skipped -> notifier.cancelUpdateAvailable()
        }
        return Result.success()
    }
}
