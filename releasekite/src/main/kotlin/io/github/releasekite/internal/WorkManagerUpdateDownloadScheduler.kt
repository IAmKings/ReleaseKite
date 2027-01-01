package io.github.releasekite.internal

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.DownloadWorkState
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WorkManager 实现的 [UpdateDownloadScheduler]（契约 §2）。
 *
 * 契约要点（逐条对应 ZhiBox 回归修复）：
 * - 唯一工作 [UpdateDownloadContract.UNIQUE_WORK] + tag [UpdateDownloadContract.TAG]，
 *   `ExistingWorkPolicy.REPLACE` 保证重试不会叠任务；
 * - **无** Network/Storage 约束（回归 4c2a56c）：约束导致任务长期 ENQUEUED，
 *   UI 会把它映射成不可取消的「0% 下载」，网络预检改由 Worker 执行；
 * - `onRequestId` 在真正提交前同步回调（回归 746b297/733f78a）：Manager 先绑定
 *   WorkRequest id，迟到入队的旧结果才能被识别并清理；
 * - `enqueue` 等待异步入队结果（`await()` 失败抛异常，Manager 转为可重试失败态）。
 *
 * R2 加固（三方深审）：
 * - [enqueue] 用 [Mutex] 把「回调校验 workId → 绑定 target → 提交任务」包成原子步骤，
 *   并发入队时不会出现 A 的 target 被 B 覆盖后 A 才提交的单槽错位；
 * - [observe] 的 map 里**不再 await 取消操作**、target 读取 runCatching 兜底：
 *   map 内抛异常会终止整条 StateFlow 上游 collector，Manager 将永久失去下载状态流；
 * - WorkRequest → [DownloadWorkState] 映射抽成 [toDownloadState]，便于直接覆盖
 *   WAITING/RUNNING/SUCCEEDED 等状态（含绑定的 target info）。
 */
class WorkManagerUpdateDownloadScheduler(context: Context) : UpdateDownloadScheduler {

    private val appContext = context.applicationContext

    private val workManager = WorkManager.getInstance(appContext)

    /** 下载目标（UpdateInfo + workId）独立于主状态 prefs，避免检查缓存刷新污染任务归属。 */
    private val targets = SharedPrefsUpdateStore(
        appContext,
        SharedPrefsUpdateStore.TARGET_PREFS_NAME,
    )

    /** 单槽 target 的并发保护：回调校验 + 绑定 + 入队必须原子完成。 */
    private val enqueueMutex = Mutex()

    override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) =
        enqueueWithDelay(request, 0L, onRequestId)

    override suspend fun enqueueDelayed(
        request: DownloadRequest,
        delayMillis: Long,
        onRequestId: (String) -> Unit,
    ) = enqueueWithDelay(request, delayMillis.coerceAtLeast(0L), onRequestId)

    private suspend fun enqueueWithDelay(
        request: DownloadRequest,
        delayMillis: Long,
        onRequestId: (String) -> Unit,
    ) {
        enqueueMutex.withLock {
            val workRequest = buildWorkRequest(request, delayMillis)
            val workId = workRequest.id.toString()
            // 回调可抛异常拒绝过期任务；拒绝前不能覆盖正在运行任务的目标。
            onRequestId(workId)
            targets.bindDownloadTarget(workId, request.info)
            // 等待 WorkManager 异步入队结果；失败会抛异常，由 Manager 转为可重试失败态。
            workManager.enqueueUniqueWork(
                UpdateDownloadContract.UNIQUE_WORK,
                ExistingWorkPolicy.REPLACE,
                workRequest,
            ).await()
        }
    }

    override fun cancel(workId: String?) {
        if (workId == null) {
            workManager.cancelUniqueWork(UpdateDownloadContract.UNIQUE_WORK)
        } else {
            // 只取消指定任务，避免旧回调取消刚重试的新任务（回归 746b297）。
            runCatching { workManager.cancelWorkById(UUID.fromString(workId)) }
                .onFailure { workManager.cancelUniqueWork(UpdateDownloadContract.UNIQUE_WORK) }
        }
    }

    override fun observe(): Flow<DownloadWorkState> =
        workManager.getWorkInfosForUniqueWorkFlow(UpdateDownloadContract.UNIQUE_WORK)
            .map { mapWorkInfos(it) ?: DownloadWorkState() }
            .distinctUntilChanged()

    override suspend fun currentWorkState(): DownloadWorkState? = withContext(Dispatchers.IO) {
        mapWorkInfos(
            workManager.getWorkInfosForUniqueWork(UpdateDownloadContract.UNIQUE_WORK)
                .get(5, TimeUnit.SECONDS),
        )
    }

    private fun mapWorkInfos(infos: List<WorkInfo>): DownloadWorkState? {
        // REPLACE 后旧的 WorkInfo 仍可能留在列表里；只映射当前绑定的 workId，
        // 没有绑定（首次/旧数据）时才退回列表首项，避免旧 CANCELLED 覆盖新任务。
        val boundId = runCatching { targets.boundWorkId() }.getOrNull()
        val work = if (boundId != null) {
            infos.firstOrNull { it.id.toString() == boundId } ?: return null
        } else {
            infos.firstOrNull() ?: return null
        }
        // target 读取失败（prefs 异常/损坏）不能终止状态流：降级为「无目标任务」。
        val target = runCatching { targets.downloadTarget(work.id.toString()) }.getOrNull()
        if (target == null) {
            // 旧任务没有可靠目标，保留半包供重试，不能把最新缓存误当作它的身份。
            // 取消必须 fire-and-forget：在 map 里 await() 一旦抛异常会终止整个
            // observe collector（Manager 永久收不到后续下载状态）。
            if (!work.state.isFinished) {
                runCatching { workManager.cancelWorkById(work.id) }
            }
            return null
        }
        return work.toDownloadState(target)
    }

    private fun buildWorkRequest(
        request: DownloadRequest,
        initialDelayMillis: Long = 0L,
    ): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<ReleaseKiteDownloadWorker>()
            // 不加 Network/Storage 约束（回归 4c2a56c，见类注释）。
            // Worker 只返回 success/failure（不返回 retry），因此不配置不会生效的 backoff。
            .setInputData(UpdateDownloadContract.inputData(request))
            .apply {
                if (initialDelayMillis > 0L) {
                    setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
                }
            }
            .addTag(UpdateDownloadContract.TAG)
            .build()

}

/**
 * [WorkInfo] → [DownloadWorkState] 映射（含与任务 id 绑定的持久化 target）。
 *
 * 抽成 internal 顶层函数便于测试直接构造 [WorkInfo] 覆盖 WAITING/RUNNING/SUCCEEDED
 * 等状态，而不依赖真实 Worker 执行时序（TestScheduler 会自动执行无约束任务）。
 */
internal fun WorkInfo.toDownloadState(target: UpdateInfo? = null): DownloadWorkState = when (state) {
    WorkInfo.State.RUNNING -> DownloadWorkState(
        workId = id.toString(),
        status = DownloadWorkState.Status.RUNNING,
        downloadedBytes = progress.getLong(UpdateDownloadContract.KEY_DOWNLOADED, 0L),
        totalBytes = progress.getLong(UpdateDownloadContract.KEY_TOTAL, -1L),
        bytesPerSecond = progress.getLong(UpdateDownloadContract.KEY_BYTES_PER_SECOND, 0L),
        etaSeconds = progress.getLong(UpdateDownloadContract.KEY_ETA_SECONDS, -1L),
        info = target,
    )

    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> DownloadWorkState(
        workId = id.toString(),
        status = DownloadWorkState.Status.WAITING,
        info = target,
    )

    WorkInfo.State.SUCCEEDED -> DownloadWorkState(
        workId = id.toString(),
        status = DownloadWorkState.Status.SUCCEEDED,
        apkPath = outputData.getString(UpdateDownloadContract.OUT_APK_PATH),
        info = target,
    )

    WorkInfo.State.FAILED -> DownloadWorkState(
        workId = id.toString(),
        status = DownloadWorkState.Status.FAILED,
        failure = UpdateDownloadContract.decodeUpdateFailure(
            outputData.getString(UpdateDownloadContract.OUT_FAILURE),
        ),
        info = target,
        networkPolicyBlocked = outputData.getBoolean(
            UpdateDownloadContract.OUT_NETWORK_POLICY_BLOCKED,
            false,
        ),
    )

    WorkInfo.State.CANCELLED -> DownloadWorkState(
        workId = id.toString(),
        status = DownloadWorkState.Status.CANCELLED,
        failure = UpdateFailure.Cancelled,
        info = target,
    )
}
