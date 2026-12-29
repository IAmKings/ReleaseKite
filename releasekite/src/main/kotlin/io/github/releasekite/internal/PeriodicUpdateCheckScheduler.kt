package io.github.releasekite.internal

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * 0.11.0 后台周期检查调度（WorkManager 唯一周期任务）。
 *
 * 省电策略：
 * - 默认只要求非计量网络（Wi‑Fi/以太网）；宿主可显式允许移动网络；
 * - 要求电池不低（`setRequiresBatteryNotLow(true)`）；
 * - 周期下限沿用 WorkManager 的 15 分钟；应用退到后台后由系统按 Doze/省电策略批量调度。
 */
internal object PeriodicUpdateCheckScheduler {

    const val UNIQUE_WORK = "releasekite-periodic-check"
    const val TAG = "releasekite-periodic-check"

    fun buildRequest(intervalMinutes: Long, unmeteredOnly: Boolean): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<ReleaseKitePeriodicCheckWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(
                        if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                    )
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()

    fun schedule(context: Context, intervalMinutes: Long, unmeteredOnly: Boolean) {
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            UNIQUE_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            buildRequest(intervalMinutes, unmeteredOnly),
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_WORK)
    }
}
