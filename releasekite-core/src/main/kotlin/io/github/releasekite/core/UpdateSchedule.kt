package io.github.releasekite.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay

/**
 * 下载调度契约（Android 模块用 WorkManager 实现，测试用 fake）。
 *
 * 移植自 ZhiBox `UpdateDownloadScheduler.kt`；相对源接口多了一个 [DownloadRequest]：
 * 源把 `UpdateInfo` 直接交给 WorkManager 调度器（调度器内部再读 `UpdateConfig.*`），
 * ReleaseKite 把下载所需配置随请求一起下发，core 不依赖任何编译期常量。
 */

/**
 * 一次后台下载请求。
 *
 * 字段与 Android Worker 的 input Data 一一对应（契约 §2）：
 * `version` / `apk_url` / `apk_size` / `sha256` / `sha256_url` / `file_prefix` /
 * `user_agent` / `mirrors` / `require_checksum` / `timeout_ms`。
 */
data class DownloadRequest(
    val info: UpdateInfo,
    /** GitHub 仓库 `owner/repo`：Worker 进程内重建下载器时校验 release 路径白名单。 */
    val repository: String,
    /** 下载文件名前缀（已清洗，见 [ReleaseKiteConfig.sanitizedDownloadFilePrefix]）。 */
    val filePrefix: String,
    val userAgent: String,
    val mirrors: List<String>,
    val requireChecksum: Boolean,
    /** 单链接并行分片数；1 = 关闭（旧行为），2..16 = 固定分片，0 = 自适应（0.6.0）。 */
    val segments: Int = 1,
    val timeoutMs: Long,
    /** 仅 segments=0 自适应模式使用：是否只在非计量网络启用（默认 true）。 */
    val adaptiveSegmentsUnmeteredOnly: Boolean = true,
    /** 0.8.0 全局限速（bytes/s）；0 = 不限速（缺省，兼容旧任务数据）。 */
    val maxBytesPerSecond: Long = 0L,
    /** 0.9.0 下载网络策略；缺省 ANY 保持既有行为。 */
    val networkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy.ANY,
    /** 0.9.0 自定义源下载 host 白名单；空集合 = GitHub release 路径模式。 */
    val downloadHostAllowlist: Set<String> = emptySet(),
)

/** 下载工作状态（manager 订阅后映射为 [UpdatePhase]）。 */
data class DownloadWorkState(
    /** 后台任务 id（a253ff9：任务归属判断，跨进程/旧回调不能影响新重试）。 */
    val workId: String? = null,
    val status: Status = Status.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val apkPath: String? = null,
    val failure: UpdateFailure? = null,
    /** 与任务 ID 绑定的持久化下载目标，独立于最新版本检查缓存。 */
    val info: UpdateInfo? = null,
    /** 最近采样窗口的下载速度（bytes/s）；0 表示尚无有效样本。 */
    val bytesPerSecond: Long = 0L,
    /** 预计剩余秒数；-1 表示总大小/速度未知。 */
    val etaSeconds: Long = -1L,
    /** 0.9.0：失败由计量网络策略拦截（`UpdateFailure.Network` 仅作为兼容载体）。 */
    val networkPolicyBlocked: Boolean = false,
) {
    enum class Status { IDLE, WAITING, RUNNING, SUCCEEDED, FAILED, CANCELLED }
}

/** 后台下载调度抽象（便于 manager 单测注入 fake，不依赖 WorkManager/Robolectric）。 */
interface UpdateDownloadScheduler {
    /**
     * 入队并等待后台任务结果。
     *
     * [onRequestId] 必须在任务实际提交前同步回调，让 Manager 先绑定任务 id，
     * 避免 RUNNING 观察早于 enqueue 返回时被看门狗误杀（回归提交 4c2a56c/746b297/733f78a）。
     * 回调抛异常表示拒绝提交；实现必须在修改持久化目标和入队之前调用并传播异常。
     */
    suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit)

    /**
     * 0.14.0：延迟入队（自动重试退避）。
     *
     * 默认实现只在当前进程内延迟后调用 [enqueue]，保证旧自定义调度器源码兼容；
     * 跨进程存活由 `UpdateStore.download_retry` 恢复后重新调度兜底。支持持久化延迟的
     * 调度器（WorkManager 的 `setInitialDelay`）应覆盖本方法。
     */
    suspend fun enqueueDelayed(
        request: DownloadRequest,
        delayMillis: Long,
        onRequestId: (String) -> Unit,
    ) {
        if (delayMillis > 0L) delay(delayMillis)
        enqueue(request, onRequestId)
    }

    /**
     * 0.14.0：查询当前唯一/绑定下载工作的状态，供 Manager 在进程重启后对齐已有 WorkInfo。
     *
     * 旧自定义调度器默认返回 null，Manager 按“无已有任务”处理并按剩余延迟重排；
     * WorkManager 默认实现返回绑定 target 的当前 WorkInfo 映射，缺失或 legacy 无目标返回 null。
     */
    suspend fun currentWorkState(): DownloadWorkState? = null

    fun observe(): Flow<DownloadWorkState>

    /** 终止并清理下载任务；传入 workId 时只取消该任务，避免旧回调取消新重试。 */
    fun cancel(workId: String? = null)
}
