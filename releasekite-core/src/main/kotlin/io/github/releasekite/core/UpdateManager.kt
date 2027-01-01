package io.github.releasekite.core

import io.github.releasekite.core.internal.downloadFileVersion
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 下载状态管道异常后的重连退避（深审 P1，2026-10-30）。 */
private const val WORK_STATE_RECONNECT_DELAY_MS = 1_000L

/**
 * 应用内更新的全局服务（宿主 App 作用域单例）。
 *
 * 逐段移植 ZhiBox `AppUpdateManager.kt`（857 行），**不简化任何**回归修复：
 * - 任务代际：手动检查取消在途检查并生成新任务，旧结果丢弃（源 `taskId`）；
 * - 下载代际 + 任务归属：迟到入队结果/旧 WorkRequest 回调不得影响新重试
 *   （4c2a56c / a253ff9 / 746b297 / 733f78a）；
 * - 20s 启动看门狗：异步入队失败或后台任务长时间不启动时主动失败，避免 0% 卡死（4c2a56c）；
 * - 成功去重：`consumedWorkId` + 待安装记录，防止重启后重复消费 SUCCEEDED（6110dfc）；
 * - 历史 FAILED/CANCELLED 静默：进程重启后回放的旧终态不重新弹「更新失败」（4ff01e7）；
 * - 强制缓存：冷启动缓存必须保留 `forced`（21ba14b），服务端不再提供时清缓存（0ea927d）；
 * - ReleaseUnavailable：清缓存/清强制/一次性可关闭失败（0ea927d）；
 * - 接管下载态：进程重启后首个 WAITING/RUNNING 被接管，冷启动检查不得覆盖恢复中的下载；
 * - 重试/取消规则：forced 不可 dismiss、连续失败达到阈值后允许暂时退出。
 *
 * 0.5.0 状态机串行化（R4）：
 * - 所有 UI 状态与非持久化字段的迁移都经 `dispatch(Event)` 这一个入口，由 `reduce`
 *   在 `transitionLock` 内以纯状态迁移方式执行；不再有散落的 `@Synchronized` 方法；
 * - 网络请求、APK 校验、安装器等挂起/磁盘 I/O 只作为副作用在 reducer 外执行，
 *   完成后把结果作为事件送回 `dispatch`（事件队列的等价 reducer 模型）；
 * - 持久化关键标记（`markInstallerLaunched`、`downloadedVersion/Path`）仍在 reducer 外写，
 *   避免在锁内/UI 线程上做同步 `commit()`。
 *
 * 与源的替换点（契约 §1.9）：
 * - `BuildConfig.VERSION_NAME` → [UpdateEnvironment.currentVersionName]；
 * - `appContext.cacheDir/updates` → [UpdateEnvironment.workDir]；
 * - `UpdateConfig.*` → [ReleaseKiteConfig]；
 * - `UpdateNotifications.*` → [UpdateNotifier]；
 * - `foreground()` → [UpdateEnvironment.isAppForeground]；
 * - `withContext(Dispatchers.Main) { installer.install(...) }` → `installer.install(...)`（实现内部切 Main）；
 * - `installer.installPermissionIntent()` → `installer.openInstallPermissionSettings()`；
 * - 删除 `companion get(Context)`、`debugInjectMockState`、`UpdateConfig.ensureChannel` 调用
 *   （改为 `notifier.prepare()`）。
 */
class UpdateManager(
    val config: ReleaseKiteConfig,
    private val environment: UpdateEnvironment,
    private val source: UpdateSource,
    private val scheduler: UpdateDownloadScheduler,
    private val installer: UpdateInstaller,
    private val validator: ApkValidator,
    private val store: UpdateStore,
    private val notifier: UpdateNotifier,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** 0.14.0：自动重试退避抖动注入（返回值按 ±0.2 夹紧）；生产默认 ±20% 随机。 */
    private val retryJitter: () -> Double = { kotlin.random.Random.nextDouble(-0.2, 0.2) },
) {

    private val _state = MutableStateFlow(
        UpdateUiState(currentVersionName = environment.currentVersionName),
    )
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<UpdateEvent>(extraBufferCapacity = 32)

    /**
     * 0.7.0 宿主可观测事件流（best-effort、不阻塞状态机；慢消费者可能丢事件）。
     * 覆盖检查完成、下载开始/完成/失败、安装开始与安装结果细分。
     */
    val events: SharedFlow<UpdateEvent> = _events.asSharedFlow()

    private val entered = AtomicBoolean(false)
    /** 安装流程防重入（5f598bb）：并发 onResume/成功回调只允许一次拉起安装器。 */
    private val installInProgress = AtomicBoolean(false)

    // 以下字段只允许在 transitionLock 内（即 dispatch/reduce）读写。
    private val transitionLock = Any()
    // 串行化「事件状态迁移 + 该事件产生的副作用」，保证副作用按事件顺序执行；
    // 副作用本身在 transitionLock 之外执行，不阻塞状态机。
    private val eventLock = Any()
    private var taskId = 0L
    private var checkJob: Job? = null
    private var verifyCachedJob: Job? = null
    private var downloadWatchdogJob: Job? = null

    /** 当前下载对应的后台任务 id；旧任务回调不能影响新重试。 */
    private var activeDownloadWorkId: String? = null

    /**
     * 每次 startDownload 递增；迟到入队结果/看门狗只能操作自己的代际
     * （a253ff9 引入、746b297 补强：异常/await 返回/看门狗均校验代际）。
     */
    private var downloadGeneration = 0L

    /** 强制更新下载失败次数（达到配置阈值后允许暂时退出，避免锁死）。 */
    private var downloadFailureCount = 0
    private var activeForced = false

    /**
     * 本进程是否正在跟踪一次下载。
     * 后台调度会在进程重启后回放历史的 FAILED/CANCELLED 终端状态；若没有本进程的
     * 下载上下文（startDownload 或先观察到 RUNNING），这些历史失败不能重新弹「更新失败」。
     */
    private var downloadActiveInProcess = false
    private var lastForcedVerifyAtMillis = 0L

    /** 0.8.0 暂停快照：内存快照用于进程内恢复，异步串行写回 store 负责跨进程。 */
    @Volatile
    private var pausedDownload: PausedDownload? = null
    private val pausedPersistLock = Any()
    /** 0.14.0：下载自动重试计划（与 PausedDownload 互斥；== null 时不得残留 Store key）。 */
    @Volatile
    private var downloadRetryState: DownloadRetryState? = null
    /** 当前待执行/已绑定但尚未进入 RUNNING 的重试 Work id；清理时同步取消。 */
    private var retryWorkId: String? = null
    private val retryPersistLock = Any()
    /** 串行化 retry 状态写入/清除，防止异步旧写入覆盖新状态。 */
    @Volatile
    private var retryPersistEpoch = 0L
    /** Init 异步完成信号：冷启动通知栏动作必须等暂停快照恢复后再 dispatch。 */
    private val initCompleted = CompletableDeferred<Unit>()
    /**
     * 0.14.0：冷启动通知栏立即「暂停」但首个 Downloading/RUNNING 尚未到达。
     * 只影响冷启动后的首个下载态；新下载/恢复/dismiss/切通道会清除，避免误暂停后续任务。
     */
    private var pendingPause = false

    /** 下载结果交付守卫（0.5.1，参考 Sonlet SessionGenerationGuard）：迟到 workId 与旧交付 token 隔离。 */
    private val deliveryGuard = UpdateDeliveryGuard()

    /** 串行状态机事件：所有 UI 状态迁移都经 [dispatch] 进入 [reduce]。 */
    private sealed interface Event {
        data object Init : Event
        data object ResolveInstallerOutcome : Event
        data object IsDownloadInProgress : Event
        data class StartCheck(val trigger: UpdateTrigger) : Event
        data object CheckNow : Event
        data class SetAutoCheckEnabled(val enabled: Boolean) : Event
        data class SetChannel(val channel: UpdateChannel) : Event
        data object ResetRouteHealth : Event
        data class ShowCached(val info: UpdateInfo) : Event
        data class ShowRolloutPending(val info: UpdateInfo) : Event
        data class CheckCompleted(
            val id: Long,
            val trigger: UpdateTrigger,
            val result: Result<UpdateInfo>,
        ) : Event
        data class BackgroundCheckCompleted(
            val channel: UpdateChannel,
            val taskId: Long,
            val result: Result<UpdateInfo>,
        ) : Event
        data object BackgroundCheckStart : Event
        data class VerifyCachedCompleted(
            val id: Long,
            val result: Result<UpdateInfo>,
        ) : Event
        data object StartDownload : Event
        data class BindWork(val generation: Long, val workId: String) : Event
        data class BindRetryWork(val generation: Long, val workId: String) : Event
        data class ReconcileRetryWork(
            val generation: Long,
            val state: DownloadRetryState,
            val existing: DownloadWorkState?,
        ) : Event
        data class AfterEnqueue(val generation: Long, val workId: String?) : Event
        data class IsCurrentGeneration(val generation: Long) : Event
        data class EnqueueFailed(
            val generation: Long,
            val info: UpdateInfo,
            val error: Throwable,
            val workId: String?,
        ) : Event
        data class WorkState(val work: DownloadWorkState) : Event
        data class WatchdogFired(
            val generation: Long,
            val info: UpdateInfo,
            val workId: String?,
        ) : Event
        data class AcceptDownloadSuccess(
            val info: UpdateInfo?,
            val apkPath: String?,
            val workId: String?,
            val pendingPath: String?,
            val pendingFileExists: Boolean,
            val candidateExists: Boolean,
        ) : Event
        data class DownloadVerificationFailed(
            val info: UpdateInfo,
            val workId: String?,
            val failure: UpdateFailure,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class DownloadStoreFailed(
            val info: UpdateInfo,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class DownloadCompletedInBackground(
            val info: UpdateInfo,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class ClaimDownloadDelivery(val deliveryToken: DeliveryToken) : Event
        data class IsDeliveryCurrent(val deliveryToken: DeliveryToken) : Event
        data class ConfirmDelivery(val deliveryToken: DeliveryToken) : Event
        data class InstallerLaunched(
            val info: UpdateInfo,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class InstallerPermissionRequired(
            val info: UpdateInfo,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class InstallerFailed(
            val info: UpdateInfo,
            val failure: UpdateFailure,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class EmitUpdateEvent(val updateEvent: UpdateEvent) : Event
        data object PauseDownload : Event
        data object ResumeDownload : Event
        data class PrepareInstallPending(
            val version: String,
            val path: String,
            val fileExists: Boolean,
        ) : Event
        data class PendingVerificationFailed(
            val info: UpdateInfo,
            val failure: UpdateFailure,
            val deliveryToken: DeliveryToken,
        ) : Event
        data class PendingNeedsInstallPermission(
            val info: UpdateInfo,
            val deliveryToken: DeliveryToken,
        ) : Event
        data object ConsumeInstallOutcome : Event
        data class RouteHealthLoaded(val routeHealth: Map<String, RouteHealth>) : Event
        data object Dismiss : Event
        data object Retry : Event
        data object OnAppResumed : Event
    }

    private data class SuccessTarget(
        val apkPath: String?,
        val workId: String?,
        val info: UpdateInfo?,
    )

    private data class VerifyDownload(
        val info: UpdateInfo,
        val file: File,
        val workId: String?,
        val deliveryToken: DeliveryToken,
    )

    private data class BackgroundCheckContext(
        val channel: UpdateChannel,
        val taskId: Long,
    )

    private data class AppResumedAction(
        val checkInstallPermission: Boolean,
        val resolvePending: Boolean,
    )

    /** 在 transitionLock 之外抓取的 store 快照；reducer 只读该快照，不直接访问 store。 */
    private data class StoreSnapshot(
        val autoCheckEnabled: Boolean,
        val channel: UpdateChannel,
        val installId: String,
        val lastSuccessAtMillis: Long,
        val dismissedVersion: String?,
        val cachedInfo: UpdateInfo?,
        val routeHealth: Map<String, RouteHealth>,
        val downloadedVersion: String?,
        val downloadedApkPath: String?,
        val installerLaunchedVersion: String?,
        val installerLaunchedVersionCode: Long?,
        val consumedWorkId: String?,
        val pendingInstallOutcome: InstallOutcome?,
        val pausedDownload: PausedDownload?,
        val downloadRetryState: DownloadRetryState?,
    )

    private sealed interface InstallPendingPlan {
        data object None : InstallPendingPlan
        data class Verify(
            val info: UpdateInfo,
            val file: File,
            val deliveryToken: DeliveryToken,
        ) : InstallPendingPlan
    }

    /** 单个事件产生的副作用（磁盘/存储/通知/调度器/日志），在状态锁之外执行。 */
    private class Effects {
        private val actions = mutableListOf<() -> Unit>()

        fun add(action: () -> Unit) {
            actions += action
        }

        fun run() {
            actions.forEach { it() }
        }
    }

    /**
     * 单一串行事件入口：
     * 1. `transitionLock` 内只执行 [reduce]（纯状态迁移并收集副作用）；
     * 2. 释放状态锁后，在 `eventLock` 内按顺序执行副作用，保证事件及其副作用全局有序。
     */
    /** 安装/通知终态确认交付窗口仍有效并关闭；旧 token 返回 false 拒绝落状态。 */
    private fun completeDelivery(token: DeliveryToken): Boolean {
        if (!deliveryGuard.canDeliver(token)) return false
        deliveryGuard.confirmDelivery(token)
        return true
    }

    private fun captureStore(event: Event): StoreSnapshot {
        val needsCachedInfo = event is Event.WorkState ||
            event is Event.CheckCompleted ||
            event is Event.PrepareInstallPending ||
            event is Event.ResolveInstallerOutcome ||
            event is Event.ConsumeInstallOutcome
        return StoreSnapshot(
            autoCheckEnabled = store.autoCheckEnabled,
            channel = store.channel,
            installId = store.installId,
            lastSuccessAtMillis = store.lastSuccessAtMillis,
            dismissedVersion = store.dismissedVersion,
            cachedInfo = if (needsCachedInfo) store.cachedInfo() else null,
            routeHealth = if (event is Event.Init) store.routeHealth() else emptyMap(),
            downloadedVersion = store.downloadedVersion,
            downloadedApkPath = store.downloadedApkPath,
            installerLaunchedVersion = store.installerLaunchedVersion,
            installerLaunchedVersionCode = store.installerLaunchedVersionCode,
            consumedWorkId = store.consumedWorkId,
            pendingInstallOutcome = if (event is Event.ConsumeInstallOutcome) {
                store.pendingInstallOutcome()
            } else {
                null
            },
            pausedDownload = if (
                event is Event.Init || event is Event.BackgroundCheckCompleted
            ) {
                store.pausedDownload()
            } else {
                null
            },
            downloadRetryState = if (event is Event.Init) {
                runCatching { store.downloadRetryState() }.getOrNull()
            } else {
                null
            },
        )
    }

    private fun dispatch(event: Event): Any? = synchronized(eventLock) {
        val effects = Effects()
        // store 读取（含首次 installId 生成、routeHealth JSON 解析）全部在状态锁之外完成。
        val snapshot = captureStore(event)
        val result = synchronized(transitionLock) {
            reduce(event, effects, snapshot)
        }
        effects.run()
        result
    }

    private fun reduce(event: Event, effects: Effects, snapshot: StoreSnapshot): Any? {
        when (event) {
        Event.Init -> {
            restoreDownloadRetryOnInit(snapshot, effects)
            val restored = snapshot.pausedDownload
            if (restored != null && isNewerVersion(restored.info.versionName, environment.currentVersionName)) {
                pausedDownload = restored
                _state.update {
                    it.copy(
                        autoCheckEnabled = snapshot.autoCheckEnabled,
                        channel = snapshot.channel,
                        betaChannelEnabled = config.betaChannelEnabled,
                        routeHealth = snapshot.routeHealth,
                        phase = phaseFromPaused(restored, paused = true),
                    )
                }
                effects.add {
                    notifier.notifyDownloadPaused(
                        restored.info,
                        restored.downloadedBytes.coerceAtLeast(0L),
                        pausedTotalBytes(restored.info, restored.totalBytes),
                    )
                }
            } else {
                if (restored != null) {
                    pausedDownload = null
                    persistPausedSnapshot(effects)
                }
                effects.add { notifier.cancelDownloadPaused() }
                _state.update {
                    it.copy(
                        autoCheckEnabled = snapshot.autoCheckEnabled,
                        channel = snapshot.channel,
                        betaChannelEnabled = config.betaChannelEnabled,
                        routeHealth = snapshot.routeHealth,
                    )
                }
            }
        }

        Event.ResolveInstallerOutcome -> return reduceResolveInstallerOutcome(effects, snapshot)
        Event.ConsumeInstallOutcome -> return consumeInstallOutcome(effects, snapshot)
        Event.IsDownloadInProgress -> return isDownloadInProgressPhase(_state.value.phase)
        Event.BackgroundCheckStart -> return BackgroundCheckContext(snapshot.channel, taskId)

        is Event.StartCheck -> startCheckInternal(event.trigger, snapshot, effects)
        Event.CheckNow -> checkNowInternal(snapshot, effects)

        is Event.SetAutoCheckEnabled -> {
            if (!event.enabled) effects.add { notifier.cancelUpdateAvailable() }
            effects.add { store.autoCheckEnabled = event.enabled }
            _state.update { it.copy(autoCheckEnabled = event.enabled) }
        }

        is Event.SetChannel -> {
            val channel = event.channel
            // Beta 通道被配置关闭时忽略切换（配置是最终事实来源）。
            if (channel == UpdateChannel.BETA && !config.betaChannelEnabled) return null
            if (snapshot.channel == channel) return null
            effects.add {
                store.channel = channel
                store.clearCache()
                store.lastSuccessAtMillis = 0L
                store.lastAttemptAtMillis = 0L
                store.dismissedVersion = null
            }
            effects.add { notifier.cancelUpdateAvailable() }
            taskId++
            checkJob?.cancel()
            deliveryGuard.revokeDelivery()
            val wasDownloading = _state.value.phase is UpdatePhase.Downloading
            pendingPause = false
            clearPausedSnapshot(effects)
            clearDownloadRetry(effects)
            if (wasDownloading) abortActiveDownload(effects)
            _state.update { it.copy(channel = channel, phase = UpdatePhase.Idle) }
        }

        Event.ResetRouteHealth -> {
            effects.add { store.updateRouteHealth(emptyMap()) }
            _state.update { it.copy(routeHealth = emptyMap()) }
        }

        is Event.ShowCached -> {
            if (isDownloadInProgressPhase(_state.value.phase)) return null
            effects.add { notifier.cancelUpdateAvailable() }
            // 冷启动展示缓存时也必须重新计算 forced 与灰度资格（21ba14b / 038699a）：
            // - 否则「暂时退出」后重启的强制弹窗会丢失 forced，变成可取消；
            // - 未命中灰度的设备也不能因为缓存而绕过 rollout。
            val forced = UpdateRollout.isForced(event.info, environment.currentVersionName)
            val eligible = UpdateRollout.isEligible(snapshot.installId, event.info)
            val phase = if (forced) {
                UpdatePhase.Available(UpdateTrigger.AUTO, event.info, forced = true)
            } else if (eligible) {
                UpdatePhase.Available(UpdateTrigger.AUTO, event.info)
            } else {
                UpdatePhase.RolloutPending(event.info, event.info.rolloutPercent)
            }
            _state.update { current ->
                if (isDownloadInProgressPhase(current.phase)) {
                    current
                } else {
                    current.copy(
                        phase = phase,
                        lastCheckAtMillis = snapshot.lastSuccessAtMillis,
                    )
                }
            }
            if (forced) verifyCachedForcedInternal(snapshot)
        }

        is Event.ShowRolloutPending -> {
            if (isDownloadInProgressPhase(_state.value.phase)) return null
            effects.add { notifier.cancelUpdateAvailable() }
            _state.update { current ->
                if (isDownloadInProgressPhase(current.phase)) {
                    current
                } else {
                    current.copy(
                        phase = UpdatePhase.RolloutPending(
                            event.info,
                            event.info.rolloutPercent,
                        ),
                        lastCheckAtMillis = snapshot.lastSuccessAtMillis,
                    )
                }
            }
        }

        is Event.CheckCompleted -> {
            if (event.id != taskId) return null
            event.result.fold(
                onSuccess = { info ->
                    revalidateRetryAfterCheck(info, effects)
                    val nowSuccess = clock()
                    val nowAttempt = clock()
                    effects.add {
                        store.lastSuccessAtMillis = nowSuccess
                        store.lastAttemptAtMillis = nowAttempt
                        store.saveCached(info)
                    }
                    effects.add { notifier.cancelUpdateAvailable() }
                    effects.add { _events.tryEmit(UpdateEvent.CheckCompleted(event.trigger, info, null)) }
                    // 新检查结果代表新一轮更新：清空上一次强制更新的失败计数。
                    downloadFailureCount = 0
                    val newer = isNewerVersion(info.versionName, environment.currentVersionName)
                    val forced = UpdateRollout.isForced(info, environment.currentVersionName)
                    val eligible = UpdateRollout.isEligible(snapshot.installId, info)
                    val phase = when {
                        !newer -> {
                            effects.add { store.clearCache() }
                            UpdatePhase.UpToDate(event.trigger, environment.currentVersionName)
                        }
                        // 强制更新优先于「用户取消过该版本」与灰度分桶。
                        forced -> UpdatePhase.Available(event.trigger, info, forced = true)
                        event.trigger == UpdateTrigger.AUTO &&
                            !UpdatePolicy.shouldAutoPrompt(
                                info,
                                environment.currentVersionName,
                                snapshot.dismissedVersion,
                            ) -> UpdatePhase.UpToDate(event.trigger, environment.currentVersionName)

                        eligible -> UpdatePhase.Available(event.trigger, info)
                        else -> UpdatePhase.RolloutPending(info, info.rolloutPercent)
                    }
                    _state.update { current ->
                        if (isDownloadInProgressPhase(current.phase)) {
                            current
                        } else {
                            current.copy(phase = phase, lastCheckAtMillis = clock())
                        }
                    }
                },
                onFailure = { error ->
                    val failure = (error as? UpdateException)?.failure ?: UpdateFailure.Network
                    clearRetryOnNoRelease(failure, effects)
                    val attemptNow = clock()
                    effects.add {
                        store.lastAttemptAtMillis = attemptNow
                        if (failure == UpdateFailure.NoRelease) store.clearCache()
                    }
                    effects.add {
                        environment.log(
                            "更新检查失败：$failure" +
                                "（若持续 Network，请确认 INTERNET 权限未被宿主移除且网络可用）",
                            error,
                        )
                    }
                    if (failure == UpdateFailure.NoRelease) {
                        effects.add { notifier.cancelUpdateAvailable() }
                    }
                    effects.add { _events.tryEmit(UpdateEvent.CheckCompleted(event.trigger, null, failure)) }
                    // NoRelease 的 clearCache 已在副作用中排队；本次 fallback 读取必须按清空后处理。
                    val fallbackCached = if (event.trigger == UpdateTrigger.AUTO &&
                        failure != UpdateFailure.NoRelease
                    ) {
                        snapshot.cachedInfo?.takeIf {
                            isNewerVersion(it.versionName, environment.currentVersionName)
                        }
                    } else {
                        null
                    }
                    val fallbackPhase = when {
                        event.trigger == UpdateTrigger.MANUAL ->
                            UpdatePhase.CheckFailed(event.trigger, failure)

                        fallbackCached == null -> UpdatePhase.Idle

                        UpdateRollout.isForced(fallbackCached, environment.currentVersionName) ->
                            UpdatePhase.Available(event.trigger, fallbackCached, forced = true)

                        !UpdateRollout.isEligible(snapshot.installId, fallbackCached) ->
                            UpdatePhase.RolloutPending(fallbackCached, fallbackCached.rolloutPercent)

                        fallbackCached.versionName == snapshot.dismissedVersion ->
                            UpdatePhase.Idle

                        else -> UpdatePhase.Available(event.trigger, fallbackCached)
                    }
                    _state.update { current ->
                        if (isDownloadInProgressPhase(current.phase)) {
                            current
                        } else {
                            current.copy(phase = fallbackPhase, lastCheckAtMillis = clock())
                        }
                    }
                },
            )
        }

        is Event.BackgroundCheckCompleted -> return reduceBackgroundCheckCompleted(
            event,
            effects,
            snapshot,
        )

        is Event.VerifyCachedCompleted -> {
            if (event.id != taskId) return null
            if (_state.value.phase !is UpdatePhase.Available) return null
            event.result.onSuccess { latest ->
                revalidateRetryAfterCheck(latest, effects)
                val nowSuccess = clock()
                val nowAttempt = clock()
                effects.add {
                    store.lastSuccessAtMillis = nowSuccess
                    store.lastAttemptAtMillis = nowAttempt
                }
                val newer = isNewerVersion(latest.versionName, environment.currentVersionName)
                val forced = UpdateRollout.isForced(latest, environment.currentVersionName)
                val eligible = UpdateRollout.isEligible(snapshot.installId, latest)
                val phase = when {
                    !newer -> {
                        effects.add { store.clearCache() }
                        UpdatePhase.UpToDate(UpdateTrigger.AUTO, environment.currentVersionName)
                    }

                    forced -> {
                        effects.add { store.saveCached(latest) }
                        UpdatePhase.Available(UpdateTrigger.AUTO, latest, forced = true)
                    }

                    !eligible -> {
                        effects.add { store.saveCached(latest) }
                        UpdatePhase.RolloutPending(latest, latest.rolloutPercent)
                    }

                    else -> {
                        effects.add { store.saveCached(latest) }
                        UpdatePhase.Available(UpdateTrigger.AUTO, latest)
                    }
                }
                _state.update { it.copy(phase = phase, lastCheckAtMillis = clock()) }
            }.onFailure { error ->
                val failure = (error as? UpdateException)?.failure ?: UpdateFailure.Network
                clearRetryOnNoRelease(failure, effects)
                // 先取失败尝试时间：clock 是宿主回调，必须在 phase 守卫之前求值（与 0.4.0 一致，
                // 也覆盖“clock 期间用户切到下载态”的真实竞态窗口）。
                val attemptNow = clock()
                // 深审 P1：NoRelease（Release 已删除/回滚）应撤销缓存强制提示；
                // 但 verify 在途期间用户可能已开始下载/进入待安装/校验，此时清缓存或置 Idle 会
                // 覆盖真实下载态——只有仍停留在 Available（强制提示本身）才允许关闭。
                val releaseUnavailable = failure == UpdateFailure.NoRelease
                val shouldClear = releaseUnavailable && _state.value.phase is UpdatePhase.Available
                effects.add {
                    // 先持久化失败尝试时间（节流；与源 `store.lastAttemptAtMillis = clock()` 一致）。
                    store.lastAttemptAtMillis = attemptNow
                    if (shouldClear) store.clearCache()
                }
                if (shouldClear) {
                    _state.update { it.copy(phase = UpdatePhase.Idle) }
                }
                // 离线/其它网络异常：保留缓存强制，退避窗口内不再重复后台校验（手动检查不受限）。
            }
        }

        Event.StartDownload -> startDownloadInternal(effects)
        Event.PauseDownload -> pauseDownloadInternal(effects)
        Event.ResumeDownload -> resumeDownloadInternal(effects)

        is Event.BindWork -> return if (event.generation == downloadGeneration) {
            activeDownloadWorkId = event.workId
            true
        } else {
            false
        }

        is Event.BindRetryWork -> {
            if (event.generation != downloadGeneration || !isRetryWaiting()) return false
            retryWorkId = event.workId
            val state = downloadRetryState
            if (state != null && state.workId != event.workId) {
                val updated = state.copy(workId = event.workId)
                downloadRetryState = updated
                persistRetryStateOnly(updated, effects)
            }
            return true
        }

        is Event.ReconcileRetryWork -> reconcileRetryWork(event, effects)

        is Event.AfterEnqueue -> {
            if (event.generation != downloadGeneration) {
                deliveryGuard.retireWorkId(event.workId)
                event.workId?.let { id -> effects.add { scheduler.cancel(id) } }
            } else if (_state.value.phase !is UpdatePhase.Downloading && !isRetryWaiting()) {
                deliveryGuard.retireWorkId(event.workId)
                event.workId?.let { id -> effects.add { scheduler.cancel(id) } }
                activeDownloadWorkId = null
            }
        }

        is Event.IsCurrentGeneration -> return event.generation == downloadGeneration

        is Event.EnqueueFailed -> {
            deliveryGuard.retireWorkId(event.workId)
            event.workId?.let { id -> effects.add { scheduler.cancel(id) } }
            if (event.generation != downloadGeneration) return null
            effects.add { environment.log("更新下载入队失败", event.error) }
            cancelDownloadWatchdog()
            pendingPause = false
            retryWorkId = null
            activeDownloadWorkId = null
            downloadActiveInProcess = false
            if (_state.value.phase is UpdatePhase.Downloading || isRetryWaiting()) {
                downloadGeneration++
                handleDownloadFailure(
                    info = event.info,
                    failure = UpdateFailure.Network,
                    effects = effects,
                    channel = snapshot.channel,
                )
            }
        }

        is Event.WorkState -> return reduceWorkState(event.work, effects, snapshot)

        is Event.WatchdogFired -> {
            if (event.generation != downloadGeneration) return null
            if (_state.value.phase is UpdatePhase.Downloading) {
                // 异步入队失败/后台调度长时间不启动：主动失败并取消任务，
                // 避免不可取消的「0%」界面卡死（4c2a56c）。先使代际失效，迟到的入队结果只能清理自己。
                downloadGeneration++
                val currentId = event.workId ?: activeDownloadWorkId
                deliveryGuard.retireWorkId(currentId)
                effects.add { scheduler.cancel(currentId) }
                activeDownloadWorkId = null
                downloadActiveInProcess = false
                retryWorkId = null
                effects.add { environment.log("更新下载启动看门狗超时：$currentId") }
                pendingPause = false
                handleDownloadFailure(
                    info = event.info,
                    failure = UpdateFailure.Timeout,
                    effects = effects,
                    channel = snapshot.channel,
                )
            }
        }

        is Event.RouteHealthLoaded -> {
            _state.update { it.copy(routeHealth = event.routeHealth) }
        }

        is Event.AcceptDownloadSuccess -> return reduceAcceptDownloadSuccess(
            event.info,
            event.apkPath,
            event.workId,
            event.pendingPath,
            event.pendingFileExists,
            event.candidateExists,
            effects,
            snapshot,
        )

        is Event.DownloadVerificationFailed -> {
            if (!deliveryGuard.markDelivered(event.deliveryToken)) return null
            if (event.workId != null) effects.add { store.consumedWorkId = event.workId }
            failDownloadInternal(event.info, event.failure, effects)
        }

        is Event.DownloadStoreFailed -> {
            if (!deliveryGuard.canDeliver(event.deliveryToken)) return null
            failDownloadInternal(event.info, UpdateFailure.FileUnavailable, effects)
        }

        is Event.DownloadCompletedInBackground -> {
            if (!completeDelivery(event.deliveryToken)) return null
            effects.add { notifier.cancelUpdateAvailable() }
            effects.add { notifier.notifyDownloadComplete(event.info) }
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }

        is Event.ClaimDownloadDelivery -> return deliveryGuard.markDelivered(event.deliveryToken)
        is Event.IsDeliveryCurrent -> return deliveryGuard.canDeliver(event.deliveryToken)
        is Event.ConfirmDelivery -> deliveryGuard.confirmDelivery(event.deliveryToken)

        is Event.InstallerLaunched -> {
            if (!completeDelivery(event.deliveryToken)) return null
            clearPendingInstall(effects)
            effects.add { _events.tryEmit(UpdateEvent.InstallStarted(event.info)) }
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }

        is Event.InstallerPermissionRequired -> {
            if (!completeDelivery(event.deliveryToken)) return null
            _state.update { it.copy(phase = UpdatePhase.NeedInstallPermission(event.info)) }
        }

        is Event.InstallerFailed -> {
            if (!deliveryGuard.canDeliver(event.deliveryToken)) return null
            effects.add {
                _events.tryEmit(
                    UpdateEvent.InstallFinished(
                        event.info.versionName,
                        InstallOutcome(
                            event.info.versionName,
                            InstallOutcomeKind.FAILED,
                            event.failure.toString(),
                        ),
                    ),
                )
            }
            failDownloadInternal(event.info, event.failure, effects)
        }

        is Event.EmitUpdateEvent -> effects.add { _events.tryEmit(event.updateEvent) }

        is Event.PrepareInstallPending -> return prepareInstallPending(event, effects, snapshot)

        is Event.PendingVerificationFailed -> {
            if (!deliveryGuard.canDeliver(event.deliveryToken)) return null
            clearPendingInstall(effects)
            failDownloadInternal(event.info, event.failure, effects)
        }

        is Event.PendingNeedsInstallPermission -> {
            if (!completeDelivery(event.deliveryToken)) return null
            _state.update { it.copy(phase = UpdatePhase.NeedInstallPermission(event.info)) }
        }

        Event.Dismiss -> reduceDismiss(effects)

        Event.Retry -> reduceRetry(effects, snapshot)

            Event.OnAppResumed -> return reduceAppResumed()
        }
        return Unit
    }

    init {
        // 先归一化缓存，防止冷启动协程先读到旧 Beta 目标。
        if (!config.betaChannelEnabled && store.channel == UpdateChannel.BETA) {
            store.clearCache()
            store.channel = UpdateChannel.STABLE
            store.lastSuccessAtMillis = 0L
            store.lastAttemptAtMillis = 0L
            store.dismissedVersion = null
        }
        // 构造期同步种子化暂停快照：cleanupOldDownloadCache 与 onAppEntered 在异步 Init 前
        // 可能先运行，Manager 字段必须是清理逻辑的唯一内存事实源。
        pausedDownload = runCatching { store.pausedDownload() }
            .getOrNull()
            ?.takeIf { isNewerVersion(it.info.versionName, environment.currentVersionName) }
        scope.launch {
            try {
                dispatch(Event.Init)
            } finally {
                initCompleted.complete(Unit)
            }
        }
        // 后台下载状态是下载阶段的单一事实来源（跨进程恢复）。
        // 深审 P1：唯一管道必须有异常恢复——任何 observe/collect/onWorkState 异常都不能
        // 让下载状态永久静默；CancellationException 必须原样重抛（scope 取消语义）。
        scope.launch {
            while (true) {
                try {
                    scheduler.observe().collect { work -> onWorkState(work) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    environment.log(
                        "下载状态管道异常，${WORK_STATE_RECONNECT_DELAY_MS}ms 后重连",
                        e,
                    )
                }
                // 正常结束或异常后都短暂退避再重连，避免坏实现导致热循环。
                delay(WORK_STATE_RECONNECT_DELAY_MS)
            }
        }
    }

    // ── 检查 ─────────────────────────────────────────────────────

    fun onAppEntered() {
        if (!entered.compareAndSet(false, true)) return
        scope.launch {
            // 平台安装器/重装广播留下的细分结果优先消费；非成功结果直接接管 UI。
            if (dispatch(Event.ConsumeInstallOutcome) as Boolean) return@launch
            // 上次拉起安装器后未完成（取消/被 Play Protect 拦截）：先提示，避免冷启动检查覆盖。
            if (dispatch(Event.ResolveInstallerOutcome) as Boolean) return@launch
            // 后台下载已完成但尚未安装：先处理安装，再做常规检查。
            // 如果安装恢复/授权提示已接管流程，不能被冷启动检查覆盖。
            if (installPendingIfAny()) return@launch
            cleanupOldDownloadCache()
            if (dispatch(Event.IsDownloadInProgress) as Boolean) return@launch
            val action = UpdatePolicy.decideOnLaunch(
                nowMillis = clock(),
                store = store,
                currentVersionName = environment.currentVersionName,
                config = config,
            )
            when (action) {
                is UpdatePolicy.LaunchAction.ShowCached ->
                    dispatch(Event.ShowCached(action.info))

                is UpdatePolicy.LaunchAction.RolloutPending ->
                    dispatch(Event.ShowRolloutPending(action.info))

                UpdatePolicy.LaunchAction.Check ->
                    dispatch(Event.StartCheck(UpdateTrigger.AUTO))

                UpdatePolicy.LaunchAction.Skip -> Unit
            }
        }
    }

    /** 设置里的「检查更新」：取消在途检查 + 代际 +1，强制重查。 */
    fun checkNow() {
        dispatch(Event.CheckNow)
    }

    /**
     * 后台周期检查入口（0.11.0）：供 Android WorkManager 周期 Worker 调用。
     *
     * 与前台检查共享 source/config/store，不打断下载/安装流程：
     * - 自动检查关闭、应用在前台、下载/校验/待安装/暂停快照/待安装记录存在时跳过（不联网）；
     * - 成功后按既有检查语义写入 `lastSuccessAtMillis`/`saveCached`，不高于当前版本时清缓存；
     *   应用仍在后台且非 busy 时同步 phase（Available/UpToDate/RolloutPending）与 lastCheckAt，
     *   保证通知点击回到同一进程时立即展示结果；不发 UpdateEvent；
     * - 失败只记录 `lastAttemptAtMillis`（`NoRelease` 同时清缓存并回到 Idle），不弹出前台失败状态；
     * - 强制更新优先于 dismissed/灰度，其余已 dismissed 版本返回 [BackgroundCheckResult.Dismissed]；
     *   灰度未命中返回 [BackgroundCheckResult.RolloutPending]，均不提示。
     *
     * 调用方（Host/Worker）负责仅在后台执行，并按 [BackgroundCheckResult.UpdateAvailable] 发通知。
     */
    suspend fun checkForUpdateInBackground(): BackgroundCheckResult {
        if (!store.autoCheckEnabled) return BackgroundCheckResult.Skipped
        if (environment.isAppForeground) return BackgroundCheckResult.Skipped
        if (store.downloadedVersion != null || store.downloadedApkPath != null) {
            return BackgroundCheckResult.Skipped
        }
        if (store.pausedDownload() != null) return BackgroundCheckResult.Skipped
        val phase = _state.value.phase
        if (isDownloadInProgressPhase(phase) || phase is UpdatePhase.InstallNotCompleted) {
            return BackgroundCheckResult.Skipped
        }
        val context = dispatch(Event.BackgroundCheckStart) as BackgroundCheckContext
        val result = try {
            source.fetchLatest(context.channel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(UpdateException(UpdateFailure.Network, e.message))
        }
        return dispatch(
            Event.BackgroundCheckCompleted(context.channel, context.taskId, result),
        ) as BackgroundCheckResult
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun reduceBackgroundCheckCompleted(
        event: Event.BackgroundCheckCompleted,
        effects: Effects,
        snapshot: StoreSnapshot,
    ): BackgroundCheckResult {
        // 后台请求在途期间若通道切换、前台/手动检查启动（taskId 递增），旧结果直接丢弃且不写任何状态。
        if (event.taskId != taskId || event.channel != snapshot.channel) return BackgroundCheckResult.Skipped
        if (!snapshot.autoCheckEnabled) return BackgroundCheckResult.Skipped
        if (snapshot.downloadedVersion != null || snapshot.downloadedApkPath != null) {
            return BackgroundCheckResult.Skipped
        }
        if (snapshot.pausedDownload != null) return BackgroundCheckResult.Skipped
        val phase = _state.value.phase
        if (isDownloadInProgressPhase(phase) || phase is UpdatePhase.InstallNotCompleted) {
            return BackgroundCheckResult.Skipped
        }
        if (environment.isAppForeground) return BackgroundCheckResult.Skipped
        return event.result.fold(
            onSuccess = { info ->
                revalidateRetryAfterCheck(info, effects)
                val nowSuccess = clock()
                val nowAttempt = clock()
                effects.add {
                    store.lastSuccessAtMillis = nowSuccess
                    store.lastAttemptAtMillis = nowAttempt
                }
                val newer = isNewerVersion(info.versionName, environment.currentVersionName)
                if (!newer) {
                    effects.add { store.clearCache() }
                    val outcome = BackgroundCheckResult.UpToDate(info)
                    publishBackgroundPhase(outcome, info, nowSuccess)
                    outcome
                } else {
                    effects.add { store.saveCached(info) }
                    val forced = UpdateRollout.isForced(info, environment.currentVersionName)
                    val outcome = when {
                        forced -> BackgroundCheckResult.UpdateAvailable(info, forced = true)
                        info.versionName == snapshot.dismissedVersion -> BackgroundCheckResult.Dismissed(info)
                        !UpdateRollout.isEligible(snapshot.installId, info) ->
                            BackgroundCheckResult.RolloutPending(info)

                        else -> BackgroundCheckResult.UpdateAvailable(info)
                    }
                    publishBackgroundPhase(outcome, info, nowSuccess)
                    outcome
                }
            },
            onFailure = { error ->
                val failure = (error as? UpdateException)?.failure ?: UpdateFailure.Network
                clearRetryOnNoRelease(failure, effects)
                val attemptNow = clock()
                effects.add {
                    store.lastAttemptAtMillis = attemptNow
                    if (failure == UpdateFailure.NoRelease) store.clearCache()
                }
                if (failure == UpdateFailure.NoRelease) {
                    _state.update { current ->
                        if (isDownloadInProgressPhase(current.phase)) {
                            current
                        } else {
                            current.copy(phase = UpdatePhase.Idle)
                        }
                    }
                }
                BackgroundCheckResult.Failed(failure)
            },
        )
    }

    /**
     * 仅允许在 reducer 内调用：后台检查不打断下载/安装，但把已缓存的检查结果同步到非活跃
     * UI 状态，保证通知点击回到同一进程时立即展示更新（而不是停留在此前的 UpToDate/CheckFailed）。
     */
    private fun publishBackgroundPhase(
        outcome: BackgroundCheckResult,
        info: UpdateInfo,
        checkedAt: Long,
    ) {
        val phase = when (outcome) {
            is BackgroundCheckResult.UpdateAvailable ->
                UpdatePhase.Available(UpdateTrigger.AUTO, info, forced = outcome.forced)

            is BackgroundCheckResult.RolloutPending ->
                UpdatePhase.RolloutPending(info, info.rolloutPercent)

            is BackgroundCheckResult.Dismissed,
            is BackgroundCheckResult.UpToDate,
            -> UpdatePhase.UpToDate(UpdateTrigger.AUTO, environment.currentVersionName)

            else -> return
        }
        _state.update { current ->
            if (isDownloadInProgressPhase(current.phase) || current.phase is UpdatePhase.InstallNotCompleted) {
                current
            } else {
                current.copy(phase = phase, lastCheckAtMillis = checkedAt)
            }
        }
    }

    private fun checkNowInternal(snapshot: StoreSnapshot, effects: Effects) {
        if (!isDownloadInProgressPhase(_state.value.phase)) {
            startCheckInternal(UpdateTrigger.MANUAL, snapshot, effects)
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun startCheckInternal(trigger: UpdateTrigger, snapshot: StoreSnapshot, effects: Effects) {
        val id = ++taskId
        // 用 store 快照通道而不是尚未被 Init 事件同步的 UI state（冷启动立即 checkNow）。
        val channel = snapshot.channel
        effects.add { store.savePendingInstallOutcome(null) }
        clearPausedSnapshot(effects)
        checkJob?.cancel()
        _state.update { it.copy(phase = UpdatePhase.Checking(trigger)) }
        checkJob = scope.launch {
            val result = source.fetchLatest(channel)
            // 任务代际在 CheckCompleted reducer 中校验；过期任务（含成功/失败）一律丢弃。
            dispatch(Event.CheckCompleted(id, trigger, result))
        }
    }

    // ── 设置项 ───────────────────────────────────────────────────

    fun setAutoCheckEnabled(enabled: Boolean) {
        dispatch(Event.SetAutoCheckEnabled(enabled))
    }

    fun setChannel(channel: UpdateChannel) {
        dispatch(Event.SetChannel(channel))
    }

    fun resetRouteHealth() {
        dispatch(Event.ResetRouteHealth)
    }

    // ── 下载（后台调度） ─────────────────────────────────────────

    /** 弹窗点「立即更新」：入队后台下载。 */
    fun startDownload() {
        dispatch(Event.StartDownload)
    }

    /** 0.8.0：暂停当前下载（保留 .part/分片进度，不视为失败）。 */
    fun pauseDownload() {
        dispatchAfterInit(Event.PauseDownload)
    }

    /** 0.8.0：从暂停态恢复下载（按当前配置重新入队并续传）。 */
    fun resumeDownload() {
        dispatchAfterInit(Event.ResumeDownload)
    }

    /**
     * 0.13.0：冷启动广播可能早于异步 Init 到达；等待 Init 恢复暂停快照后再分发动作，
     * 避免首次点击「继续」因初始 phase 仍为 Idle 而静默失效。
     */
    private fun dispatchAfterInit(event: Event) {
        if (initCompleted.isCompleted) {
            dispatch(event)
        } else {
            scope.launch {
                initCompleted.await()
                dispatch(event)
            }
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）；外部副作用写入 [effects]。 */
    private fun startDownloadInternal(effects: Effects) {
        val available = _state.value.phase as? UpdatePhase.Available ?: return
        pendingPause = false
        val info = available.info
        deliveryGuard.retireWorkId(activeDownloadWorkId)
        deliveryGuard.revokeDelivery()
        effects.add { notifier.prepare() }
        effects.add { notifier.cancelUpdateAvailable() }
        effects.add { store.savePendingInstallOutcome(null) }
        clearPausedSnapshot(effects)
        clearDownloadRetry(effects)
        clearPendingInstall(effects)
        effects.add {
            store.installerLaunchedVersion = null
            store.installerLaunchedVersionCode = null
            store.consumedWorkId = null
        }
        activeForced = available.forced
        downloadActiveInProcess = true
        activeDownloadWorkId = null
        cancelDownloadWatchdog()
        _state.update {
            it.copy(
                phase = UpdatePhase.Downloading(info, 0L, info.apkSizeBytes),
                forcedEscapeAllowed = false,
            )
        }
        effects.add { _events.tryEmit(UpdateEvent.DownloadStarted(info)) }
        val generation = ++downloadGeneration
        // 进入下载态立即武装启动看门狗（不能等 WAITING 回调，异步入队失败时也要能恢复）。
        armDownloadWatchdog(info, workId = null, generation = generation)
        enqueueDownload(info, generation, effects)
    }

    /** 启动/恢复下载共用的入队流程（代际校验与迟到任务清理）。 */
    private fun enqueueDownload(info: UpdateInfo, generation: Long, effects: Effects) {
        effects.add {
            scope.launch {
                var boundWorkId: String? = null
                try {
                    scheduler.enqueue(buildDownloadRequest(info)) { id ->
                        boundWorkId = id
                        if (dispatch(Event.BindWork(generation, id)) as Boolean) {
                            // 已绑定当前代际；等待入队完成事件继续检查。
                        } else {
                            // 尚未提交的旧 id 无法被取消，必须在持久化目标和入队前终止。
                            throw CancellationException("Superseded download generation")
                        }
                    }
                    // 迟到入队结果/看门狗淘汰的旧任务只清理自己的任务。
                    dispatch(Event.AfterEnqueue(generation, boundWorkId))
                } catch (e: CancellationException) {
                    val current = dispatch(Event.IsCurrentGeneration(generation)) as Boolean
                    if (current) throw e
                } catch (e: Exception) {
                    dispatch(Event.EnqueueFailed(generation, info, e, boundWorkId))
                }
            }
        }
    }

    private fun buildDownloadRequest(info: UpdateInfo): DownloadRequest = DownloadRequest(
        info = info,
        repository = config.repository,
        filePrefix = config.sanitizedDownloadFilePrefix,
        userAgent = config.userAgent,
        mirrors = config.downloadMirrors,
        requireChecksum = config.requireChecksum,
        timeoutMs = config.downloadTimeoutMs,
        segments = config.downloadSegments,
        adaptiveSegmentsUnmeteredOnly = config.adaptiveSegmentsUnmeteredOnly,
        maxBytesPerSecond = config.downloadMaxBytesPerSecond,
        networkPolicy = config.downloadNetworkPolicy,
        downloadHostAllowlist = normalizeDownloadHosts(config.downloadHostAllowlist),
    )

    /** 自动重试失败分类、预算推进与终态决策；中间失败不弹失败 UI、不增强制计数。 */
    private fun handleDownloadFailure(
        info: UpdateInfo,
        failure: UpdateFailure,
        effects: Effects,
        channel: UpdateChannel,
        networkPolicyBlocked: Boolean = false,
    ) {
        if (!networkPolicyBlocked && DownloadRetryPolicy.isRetryable(failure)) {
            val currentRetry = downloadRetryState
                ?.takeIf {
                    it.channel == channel && DownloadRetryPolicy.sameRetryTarget(it, info)
                }
                ?.autoRetryNumber
                ?: 0
            val nextRetry = currentRetry + 1
            if (DownloadRetryPolicy.canAutoRetry(nextRetry, config)) {
                scheduleDownloadRetry(info, failure, nextRetry, channel, effects)
                refreshRouteHealthFromStore(effects)
                return
            }
        }
        failDownloadInternal(info, failure, effects, networkPolicyBlocked)
    }

    /**
     * 安排一次自动重试：先登记内存状态，再在 IO 协程里按 epoch 校验持久化，
     * 只有写入完成后才调用延迟调度；任一步被取消/代际变化都不会复活旧计划。
     */
    private fun scheduleDownloadRetry(
        info: UpdateInfo,
        failure: UpdateFailure,
        retryNumber: Int,
        channel: UpdateChannel,
        effects: Effects,
    ) {
        val delayMs = DownloadRetryPolicy.retryDelayMs(
            retryNumber = retryNumber,
            config = config,
            failure = failure,
            jitterFraction = retryJitter(),
        )
        val now = clock()
        val nextRetryAtMillis = addMillisSaturated(now, delayMs)
        val state = DownloadRetryState(
            info = info,
            channel = channel,
            autoRetryNumber = retryNumber,
            nextRetryAtMillis = nextRetryAtMillis,
            updatedAtMillis = now,
        )
        downloadRetryState = state
        retryWorkId = null
        downloadActiveInProcess = false
        activeDownloadWorkId = null
        cancelDownloadWatchdog()
        activeForced = activeForced || UpdateRollout.isForced(info, environment.currentVersionName)
        _state.update { current ->
            val downloading = current.phase as? UpdatePhase.Downloading
            if (downloading != null && downloading.info == info) {
                current.copy(
                    phase = downloading.copy(
                        bytesPerSecond = 0L,
                        etaSeconds = -1L,
                        autoRetryNumber = retryNumber,
                        nextRetryAtMillis = nextRetryAtMillis,
                    ),
                )
            } else {
                current
            }
        }
        val generation = ++downloadGeneration
        persistAndScheduleRetry(state, delayMs, generation, effects)
    }

    private fun persistAndScheduleRetry(
        state: DownloadRetryState,
        delayMs: Long,
        generation: Long,
        effects: Effects,
    ) {
        val epoch = ++retryPersistEpoch
        effects.add {
            scope.launch {
                val stillCurrent = synchronized(retryPersistLock) {
                    if (retryPersistEpoch != epoch) {
                        false
                    } else {
                        runCatching { store.saveDownloadRetryState(state) }
                            .onFailure { environment.log("保存下载自动重试状态失败", it) }
                        true
                    }
                }
                if (!stillCurrent || retryPersistEpoch != epoch) return@launch
                if (dispatch(Event.IsCurrentGeneration(generation)) != true) return@launch
                enqueueRetryWork(state.info, generation, delayMs)
            }
        }
    }

    private suspend fun enqueueRetryWork(info: UpdateInfo, generation: Long, delayMs: Long) {
        var boundWorkId: String? = null
        try {
            scheduler.enqueueDelayed(
                request = buildDownloadRequest(info),
                delayMillis = delayMs,
            ) { id ->
                boundWorkId = id
                if (dispatch(Event.BindRetryWork(generation, id)) as Boolean) {
                    // 延迟重试 work 已绑定；真正 RUNNING 前仍不启动 20s 启动看门狗。
                } else {
                    throw CancellationException("Superseded retry generation")
                }
            }
            dispatch(Event.AfterEnqueue(generation, boundWorkId))
        } catch (e: CancellationException) {
            val current = dispatch(Event.IsCurrentGeneration(generation)) as Boolean
            if (current) throw e
        } catch (e: Exception) {
            dispatch(Event.EnqueueFailed(generation, info, e, boundWorkId))
        }
    }

    private fun addMillisSaturated(now: Long, delayMs: Long): Long {
        if (delayMs <= 0L) return now
        return if (now > Long.MAX_VALUE - delayMs) Long.MAX_VALUE else now + delayMs
    }

    private fun pausedTotalBytes(info: UpdateInfo, totalBytes: Long): Long =
        totalBytes.takeIf { it > 0L } ?: info.apkSizeBytes

    private fun snapshotFromDownloading(phase: UpdatePhase.Downloading): PausedDownload =
        PausedDownload(
            info = phase.info,
            downloadedBytes = phase.downloadedBytes.coerceAtLeast(0L),
            totalBytes = pausedTotalBytes(phase.info, phase.totalBytes),
            pausedAtMillis = clock(),
        )

    private fun phaseFromPaused(snapshot: PausedDownload, paused: Boolean): UpdatePhase.Downloading =
        UpdatePhase.Downloading(
            info = snapshot.info,
            downloadedBytes = snapshot.downloadedBytes.coerceAtLeast(0L),
            totalBytes = pausedTotalBytes(snapshot.info, snapshot.totalBytes),
            bytesPerSecond = 0L,
            etaSeconds = -1L,
            paused = paused,
        )

    /** 中止当前下载（暂停/切通道/关闭暂停态共用）：代际失效、看门狗与旧 Work 清理。 */
    private fun abortActiveDownload(effects: Effects, workId: String? = activeDownloadWorkId) {
        deliveryGuard.revokeDelivery()
        deliveryGuard.retireWorkId(workId)
        cancelDownloadWatchdog()
        downloadGeneration++
        downloadActiveInProcess = false
        activeDownloadWorkId = null
        effects.add { scheduler.cancel(workId) }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun pauseDownloadInternal(effects: Effects) {
        val currentPhase = _state.value.phase
        if (isRetryWaiting()) {
            pendingPause = false
            abortRetryWait(effects)
            _state.update { it.copy(phase = UpdatePhase.Idle) }
            return
        }
        if (currentPhase !is UpdatePhase.Downloading) {
            when (currentPhase) {
                is UpdatePhase.Idle,
                is UpdatePhase.Checking,
                is UpdatePhase.Available,
                is UpdatePhase.UpToDate,
                is UpdatePhase.CheckFailed,
                is UpdatePhase.RolloutPending,
                -> pendingPause = true

                else -> Unit
            }
            return
        }
        val phase = currentPhase
        if (phase.paused) {
            pendingPause = false
            return
        }
        pendingPause = false
        clearDownloadRetry(effects)
        val snapshot = snapshotFromDownloading(phase)
        pausedDownload = snapshot
        abortActiveDownload(effects)
        _state.update { current ->
            val p = current.phase as? UpdatePhase.Downloading ?: return@update current
            if (p.paused) {
                current
            } else {
                current.copy(
                    phase = p.copy(paused = true, bytesPerSecond = 0L, etaSeconds = -1L),
                )
            }
        }
        persistPausedSnapshot(effects)
        effects.add {
            notifier.notifyDownloadPaused(
                snapshot.info,
                snapshot.downloadedBytes,
                snapshot.totalBytes,
            )
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun resumeDownloadInternal(effects: Effects) {
        pendingPause = false
        val phase = _state.value.phase as? UpdatePhase.Downloading ?: return
        if (!phase.paused) return
        clearDownloadRetry(effects)
        val snapshot = pausedDownload ?: snapshotFromDownloading(phase).also { pausedDownload = it }
        if (!isNewerVersion(snapshot.info.versionName, environment.currentVersionName)) {
            pausedDownload = null
            persistPausedSnapshot(effects)
            effects.add { notifier.cancelDownloadPaused() }
            _state.update { it.copy(phase = UpdatePhase.Idle) }
            return
        }
        downloadActiveInProcess = true
        activeDownloadWorkId = null
        cancelDownloadWatchdog()
        effects.add { notifier.cancelUpdateAvailable() }
        effects.add { notifier.cancelDownloadPaused() }
        activeForced = activeForced ||
            UpdateRollout.isForced(snapshot.info, environment.currentVersionName)
        _state.update {
            it.copy(
                phase = phaseFromPaused(snapshot, paused = false),
                forcedEscapeAllowed = false,
            )
        }
        val generation = ++downloadGeneration
        armDownloadWatchdog(snapshot.info, workId = null, generation = generation)
        enqueueDownload(snapshot.info, generation, effects)
    }

    private fun persistPausedSnapshot(effects: Effects) {
        effects.add {
            scope.launch {
                synchronized(pausedPersistLock) {
                    runCatching { store.savePausedDownload(pausedDownload) }
                        .onFailure { environment.log("保存暂停下载快照失败", it) }
                }
            }
        }
    }

    private fun clearPausedSnapshot(effects: Effects) {
        if (pausedDownload == null) return
        pausedDownload = null
        persistPausedSnapshot(effects)
        effects.add { notifier.cancelDownloadPaused() }
    }

    /** Init 恢复/清理持久化重试计划；无效/过期状态不产生失败 UI，仅清理并记录日志。 */
    private fun restoreDownloadRetryOnInit(snapshot: StoreSnapshot, effects: Effects) {
        val stored = snapshot.downloadRetryState ?: return
        val hasPendingInstalledDownload =
            snapshot.downloadedVersion != null ||
                snapshot.downloadedApkPath != null ||
                snapshot.installerLaunchedVersion == stored.info.versionName
        val valid = snapshot.pausedDownload == null &&
            !hasPendingInstalledDownload &&
            DownloadRetryPolicy.isRetryStateValid(
                state = stored,
                config = config,
                now = clock(),
                channel = snapshot.channel,
                currentVersionName = environment.currentVersionName,
            )
        if (valid) {
            downloadRetryState = stored
            retryWorkId = null
            downloadActiveInProcess = false
            activeDownloadWorkId = null
            activeForced = UpdateRollout.isForced(stored.info, environment.currentVersionName)
            val generation = ++downloadGeneration
            effects.add {
                scope.launch {
                    val existing = runCatching { scheduler.currentWorkState() }
                        .onFailure { environment.log("查询已有重试任务状态失败", it) }
                        .getOrNull()
                    dispatch(Event.ReconcileRetryWork(generation, stored, existing))
                }
            }
            return
        }
        environment.log("清理过期或无效的下载自动重试状态")
        clearDownloadRetry(effects, cancelUniqueWork = true)
    }

    /** 清理重试计划：先失效内存/待执行 Work，再异步落盘删除 download_retry（不阻塞主线程）。 */
    private fun clearDownloadRetry(
        effects: Effects,
        cancelUniqueWork: Boolean = false,
    ) {
        downloadRetryState = null
        cancelPendingRetryWork(effects, cancelUniqueWork)
        val epoch = ++retryPersistEpoch
        effects.add {
            scope.launch {
                synchronized(retryPersistLock) {
                    if (retryPersistEpoch == epoch) {
                        runCatching { store.saveDownloadRetryState(null) }
                            .onFailure { environment.log("清理下载自动重试状态失败", it) }
                    }
                }
            }
        }
    }

    /**
     * Init 恢复后对齐已有 WorkInfo：
     * WAITING 接管绑定 workId；RUNNING 接管为当前下载；FAILED 结算当前重试槽位；
     * 无已有 WorkInfo（或旧自定义调度器返回 null）才按剩余延迟重新入队。
     */
    private fun reconcileRetryWork(event: Event.ReconcileRetryWork, effects: Effects) {
        if (event.generation != downloadGeneration) return
        val state = downloadRetryState
        if (state != event.state) return
        if (downloadActiveInProcess) return
        val existing = event.existing
        if (existing == null || existing.status == DownloadWorkState.Status.IDLE) {
            scheduleRestoredRetry(state, event.generation, effects)
            return
        }
        val sameTarget = existing.info == null ||
            DownloadRetryPolicy.sameRetryTarget(state, existing.info)
        if (!sameTarget) {
            existing.workId?.let { id ->
                deliveryGuard.retireWorkId(id)
                effects.add { scheduler.cancel(id) }
            }
            scheduleRestoredRetry(state, event.generation, effects)
            return
        }
        val matchesScheduledWork = state.workId != null && existing.workId == state.workId
        when (existing.status) {
            DownloadWorkState.Status.WAITING -> {
                if (state.workId != null && !matchesScheduledWork) {
                    discardExistingRetryWorkAndReschedule(existing, state, event.generation, effects)
                    return
                }
                existing.workId?.let { id ->
                    retryWorkId = id
                    if (state.workId != id) {
                        val updated = state.copy(workId = id)
                        downloadRetryState = updated
                        persistRetryStateOnly(updated, effects)
                    }
                }
            }

            DownloadWorkState.Status.RUNNING -> {
                if (state.workId != null && !matchesScheduledWork) {
                    discardExistingRetryWorkAndReschedule(existing, state, event.generation, effects)
                    return
                }
                val bindingState = if (existing.workId != null && state.workId != existing.workId) {
                    val updated = state.copy(workId = existing.workId)
                    downloadRetryState = updated
                    persistRetryStateOnly(updated, effects)
                    updated
                } else {
                    state
                }
                if (existing.workId != null) {
                    activeDownloadWorkId = existing.workId
                    downloadActiveInProcess = true
                    retryWorkId = null
                }
                val info = existing.info ?: state.info
                activeForced = activeForced ||
                    UpdateRollout.isForced(info, environment.currentVersionName)
                _state.update { current ->
                    current.copy(
                        phase = UpdatePhase.Downloading(
                            info = info,
                            downloadedBytes = existing.downloadedBytes,
                            totalBytes = existing.totalBytes,
                            bytesPerSecond = existing.bytesPerSecond,
                            etaSeconds = existing.etaSeconds,
                            autoRetryNumber = bindingState.autoRetryNumber,
                            nextRetryAtMillis = 0L,
                        ),
                    )
                }
            }

            DownloadWorkState.Status.FAILED -> {
                if (!matchesScheduledWork) {
                    discardExistingRetryWorkAndReschedule(existing, state, event.generation, effects)
                    return
                }
                existing.workId?.let { deliveryGuard.retireWorkId(it) }
                downloadActiveInProcess = false
                activeDownloadWorkId = null
                retryWorkId = null
                handleDownloadFailure(
                    info = state.info,
                    failure = existing.failure ?: UpdateFailure.Network,
                    effects = effects,
                    channel = state.channel,
                    networkPolicyBlocked = existing.networkPolicyBlocked,
                )
            }

            DownloadWorkState.Status.CANCELLED -> {
                if (!matchesScheduledWork) {
                    discardExistingRetryWorkAndReschedule(existing, state, event.generation, effects)
                    return
                }
                existing.workId?.let { deliveryGuard.retireWorkId(it) }
                clearDownloadRetry(effects)
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            DownloadWorkState.Status.SUCCEEDED -> {
                if (!matchesScheduledWork) {
                    discardExistingRetryWorkAndReschedule(existing, state, event.generation, effects)
                    return
                }
                effects.add { scope.launch { onWorkState(existing) } }
            }

            DownloadWorkState.Status.IDLE -> Unit
        }
    }

    private fun discardExistingRetryWorkAndReschedule(
        existing: DownloadWorkState,
        state: DownloadRetryState,
        generation: Long,
        effects: Effects,
    ) {
        existing.workId?.let { id ->
            deliveryGuard.retireWorkId(id)
            effects.add { scheduler.cancel(id) }
        }
        scheduleRestoredRetry(state, generation, effects)
    }

    private fun scheduleRestoredRetry(
        state: DownloadRetryState,
        generation: Long,
        effects: Effects,
    ) {
        val cleared = if (state.workId == null) state else state.copy(workId = null)
        downloadRetryState = cleared
        val remainingDelayMs = DownloadRetryPolicy.remainingDelayMs(
            cleared.nextRetryAtMillis,
            clock(),
        )
        persistAndScheduleRetry(cleared, remainingDelayMs, generation, effects)
    }

    private fun persistRetryStateOnly(state: DownloadRetryState, effects: Effects) {
        val epoch = ++retryPersistEpoch
        effects.add {
            // 该 effect 在 BindRetryWork/Init 对账的 dispatch 内同步执行（Manager scope 为 IO），
            // 必须在调度器继续 bindTarget/enqueueUniqueWork 前落盘 workId，否则 Work 失败后
            // 重启会因 workId 未提交而把失败槽位误判为未绑定并重跑。
            synchronized(retryPersistLock) {
                if (retryPersistEpoch == epoch) {
                    runCatching { store.saveDownloadRetryState(state) }
                        .onFailure { environment.log("保存下载自动重试状态失败", it) }
                }
            }
        }
    }

    private fun clearRetryOnNoRelease(failure: UpdateFailure, effects: Effects) {
        if (failure == UpdateFailure.NoRelease) clearDownloadRetry(effects)
    }

    private fun cancelPendingRetryWork(effects: Effects, cancelUniqueWork: Boolean) {
        val workId = retryWorkId
        retryWorkId = null
        if (workId != null) {
            deliveryGuard.retireWorkId(workId)
            effects.add { scheduler.cancel(workId) }
        } else if (cancelUniqueWork) {
            // 冷启动没有 retryWorkId；取消唯一工作名，避免待执行的重试任务在后台继续。
            effects.add { scheduler.cancel(null) }
        }
    }

    /** 重试计划已登记、但当前还没有下载任务在运行（等待自动重试开始或延迟入队）。 */
    private fun isRetryWaiting(): Boolean =
        downloadRetryState != null && !downloadActiveInProcess

    /** 退出重试等待：清 retry、取消待重试 Work 并让当前异步代际失效；不创建暂停快照。 */
    private fun abortRetryWait(effects: Effects, alreadyCleared: Boolean = false) {
        if (!alreadyCleared) clearDownloadRetry(effects)
        cancelDownloadWatchdog()
        deliveryGuard.revokeDelivery()
        downloadGeneration++
        downloadActiveInProcess = false
        activeDownloadWorkId = null
    }

    /** 检查成功时保留同目标有效计划；目标变化/不再更新/过期时清理。 */
    private fun revalidateRetryAfterCheck(info: UpdateInfo, effects: Effects) {
        val state = downloadRetryState ?: return
        val stillValid = DownloadRetryPolicy.isRetryStateValid(
            state = state,
            config = config,
            now = clock(),
            channel = state.channel,
            currentVersionName = environment.currentVersionName,
        )
        if (!stillValid || !DownloadRetryPolicy.sameRetryTarget(state, info)) {
            val wasWaiting = isRetryWaiting()
            clearDownloadRetry(effects)
            if (wasWaiting) {
                abortRetryWait(effects, alreadyCleared = true)
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }
        }
    }

    private suspend fun onWorkState(work: DownloadWorkState) {
        val success = dispatch(Event.WorkState(work)) as? SuccessTarget ?: return
        handleDownloadSucceeded(success.apkPath, success.workId, success.info)
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun reduceWorkState(
        work: DownloadWorkState,
        effects: Effects,
        snapshot: StoreSnapshot,
    ): SuccessTarget? {
        val isFailureOrCancel = work.status == DownloadWorkState.Status.FAILED ||
            work.status == DownloadWorkState.Status.CANCELLED
        if (!claimWorkEvent(work)) {
            // 被忽略的失败/取消同样退休，防止其后再来 SUCCEEDED 时被误当历史成功消费。
            if (isFailureOrCancel) deliveryGuard.retireWorkId(work.workId)
            return null
        }
        // 已经处理过的失败/取消任务退休：之后同一 workId 的 SUCCEEDED/RUNNING 都是迟到回调。
        if (isFailureOrCancel) deliveryGuard.retireWorkId(work.workId)
        val target = work.info ?: currentActionInfo() ?: snapshot.cachedInfo
        if (target != null) {
            activeForced = UpdateRollout.isForced(target, environment.currentVersionName)
        }
        return when (work.status) {
            DownloadWorkState.Status.IDLE -> null

            DownloadWorkState.Status.WAITING -> {
                val info = target ?: return null
                downloadActiveInProcess = true
                clearPausedSnapshot(effects)
                _state.update { current ->
                    if (current.phase is UpdatePhase.Downloading) {
                        current
                    } else {
                        current.copy(phase = UpdatePhase.Downloading(info, 0L, info.apkSizeBytes))
                    }
                }
                armDownloadWatchdog(info, work.workId, downloadGeneration)
                null
            }

            DownloadWorkState.Status.RUNNING -> {
                cancelDownloadWatchdog()
                val info = target ?: return null
                downloadActiveInProcess = true
                clearPausedSnapshot(effects)
                val retryNumber = downloadRetryState?.autoRetryNumber ?: 0
                _state.update { current ->
                    // 下载任务已在运行：即使冷启动检查尚在 Checking，也以真实下载态为准。
                    current.copy(
                        phase = UpdatePhase.Downloading(
                            info = info,
                            downloadedBytes = work.downloadedBytes,
                            totalBytes = work.totalBytes,
                            bytesPerSecond = work.bytesPerSecond,
                            etaSeconds = work.etaSeconds,
                            autoRetryNumber = retryNumber,
                            nextRetryAtMillis = 0L,
                        ),
                    )
                }
                if (pendingPause) {
                    pendingPause = false
                    pauseDownloadInternal(effects)
                }
                null
            }

            DownloadWorkState.Status.SUCCEEDED -> {
                pendingPause = false
                cancelDownloadWatchdog()
                clearPausedSnapshot(effects)
                clearDownloadRetry(effects)
                downloadGeneration++
                downloadActiveInProcess = false
                activeDownloadWorkId = null
                // 只取消当前任务；不要取消唯一任务队列，否则可能误伤刚重试的新任务。
                effects.add { scheduler.cancel(work.workId) }
                // 安装/校验可能挂起，不能持锁执行；返回给 onWorkState 在锁外继续处理。
                SuccessTarget(work.apkPath, work.workId, target)
            }

            DownloadWorkState.Status.FAILED,
            DownloadWorkState.Status.CANCELLED,
            -> {
                pendingPause = false
                cancelDownloadWatchdog()
                downloadGeneration++
                deliveryGuard.revokeDelivery()
                if (!downloadActiveInProcess) {
                    // 历史会话的 FAILED/CANCELLED（进程重启后回放，4ff01e7）：
                    // 静默清理，不再用缓存信息弹「更新失败」。
                    effects.add { scheduler.cancel(work.workId) }
                    clearPendingInstall(effects)
                    clearDownloadRetry(effects)
                    _state.update { current ->
                        if (current.phase is UpdatePhase.Downloading ||
                            current.phase is UpdatePhase.Verifying
                        ) {
                            current.copy(phase = UpdatePhase.Idle)
                        } else {
                            current
                        }
                    }
                    // 历史任务同样可能带着 Worker 写回的线路健康，静默清理时一并同步（#1）。
                    refreshRouteHealthFromStore(effects)
                    return null
                }
                downloadActiveInProcess = false
                activeDownloadWorkId = null
                retryWorkId = null
                clearPausedSnapshot(effects)
                val info = target
                clearPendingInstall(effects)
                // 失败弹窗展示后同样取消该任务；重试会重新入队，不再回放旧 FAILED。
                effects.add { scheduler.cancel(work.workId) }
                if (info != null) {
                    handleDownloadFailure(
                        info = info,
                        failure = work.failure
                            ?: if (work.status == DownloadWorkState.Status.CANCELLED) {
                                UpdateFailure.Cancelled
                            } else {
                                UpdateFailure.Network
                            },
                        effects = effects,
                        channel = snapshot.channel,
                        networkPolicyBlocked = work.networkPolicyBlocked,
                    )
                } else {
                    clearDownloadRetry(effects)
                    _state.update { it.copy(phase = UpdatePhase.Idle) }
                }
                null
            }
        }
    }

    /**
     * 判断回调是否属于当前下载：忽略旧任务的 CANCELLED/FAILED 回调，避免旧任务取消
     * 刚重试的新任务；进程重启时允许首个 RUNNING/WAITING 被接管。
     *
     * 仅允许在 reducer 内调用（已持有 transitionLock）。
     */
    private fun claimWorkEvent(work: DownloadWorkState): Boolean {
        if ((_state.value.phase as? UpdatePhase.Downloading)?.paused == true) return false
        if (work.status == DownloadWorkState.Status.WAITING && downloadRetryState != null) {
            // 重试计划存在时，延迟/重试 Work 的 WAITING 不是新的 0% 下载开始。
            return false
        }
        if (isRetryWaiting()) {
            if (work.status == DownloadWorkState.Status.WAITING ||
                work.status == DownloadWorkState.Status.IDLE
            ) {
                // 延迟 Work 的 WAITING/ENQUEUED 只表示退避等待，不是开始下载；
                // 不启动看门狗，也不把进度改成 0%。
                return false
            }
            val id = work.workId
            if (id != null && deliveryGuard.isRetired(id)) return false
            val expected = retryWorkId
            if (id != null && expected != null && id != expected) return false
            return when (work.status) {
                DownloadWorkState.Status.RUNNING,
                DownloadWorkState.Status.FAILED,
                DownloadWorkState.Status.CANCELLED,
                -> {
                    activeDownloadWorkId = id
                    downloadActiveInProcess = true
                    retryWorkId = null
                    true
                }

                DownloadWorkState.Status.SUCCEEDED -> {
                    activeDownloadWorkId = id
                    retryWorkId = null
                    true
                }

            }
        }
        val id = work.workId ?: return true
        if (deliveryGuard.isRetired(id)) return false
        val active = activeDownloadWorkId
        if (active != null) return id == active
        if (downloadActiveInProcess) {
            // 新下载正在创建、尚未绑定 id：此阶段任何事件都不能当作本轮结果
            // （尤其是旧任务的 SUCCEEDED/CANCELLED）。绑定后的真实事件会正常进入。
            return false
        }
        return when (work.status) {
            DownloadWorkState.Status.RUNNING,
            DownloadWorkState.Status.WAITING,
            -> {
                activeDownloadWorkId = id
                downloadActiveInProcess = true
                true
            }

            DownloadWorkState.Status.SUCCEEDED -> {
                // 进程重启后恢复的历史成功结果仍需消费（安装/通知），由 consumedWorkId 去重。
                activeDownloadWorkId = id
                true
            }

            DownloadWorkState.Status.FAILED,
            DownloadWorkState.Status.CANCELLED,
            DownloadWorkState.Status.IDLE,
            -> false
        }
    }

    private suspend fun handleDownloadSucceeded(
        apkPath: String?,
        workId: String?,
        info: UpdateInfo?,
    ) {
        // 文件存在性检查是磁盘 I/O，放在 reducer 之外，把结果随事件传入。
        val pendingPath = store.downloadedApkPath
        val pendingFileExists = pendingPath?.let { File(it).isFile } == true
        val candidateExists = apkPath?.let { File(it).isFile } == true
        val verify = dispatch(
            Event.AcceptDownloadSuccess(
                info = info,
                apkPath = apkPath,
                workId = workId,
                pendingPath = pendingPath,
                pendingFileExists = pendingFileExists,
                candidateExists = candidateExists,
            ),
        ) as? VerifyDownload ?: return
        val file = verify.file
        // 校验与落库在锁外进行（磁盘 I/O 不持状态锁；此时 phase=Verifying，UI 动作会被状态机忽略）。
        val invalid = validator.validate(file)
        if (invalid != null) {
            file.delete()
            dispatch(
                Event.DownloadVerificationFailed(
                    verify.info,
                    workId,
                    invalid,
                    verify.deliveryToken,
                ),
            )
            return
        }
        // 校验结果可能在等待期间失效（切通道/新下载/失败）：经 dispatch 确认交付权并 markDelivered。
        if (!(dispatch(Event.ClaimDownloadDelivery(verify.deliveryToken)) as Boolean)) return
        // 再次确认 token 仍有效后才写 pending（避免切通道后写入旧通道待安装记录）。
        if (!isDeliveryCurrent(verify.deliveryToken)) return
        try {
            store.downloadedVersion = verify.info.versionName
            store.downloadedApkPath = file.absolutePath
            // 校验通过并写入待安装记录后再标记消费；重复成功回调不会清掉这条记录。
            if (verify.workId != null) store.consumedWorkId = verify.workId
        } catch (e: Exception) {
            environment.log("写入待安装记录失败", e)
            dispatch(Event.DownloadStoreFailed(verify.info, verify.deliveryToken))
            return
        }
        dispatch(Event.EmitUpdateEvent(UpdateEvent.DownloadCompleted(verify.info, file.absolutePath)))
        if (environment.isAppForeground) {
            if (installInProgress.compareAndSet(false, true)) {
                try {
                    launchInstaller(verify.info, file, verify.deliveryToken)
                } finally {
                    installInProgress.set(false)
                }
            } else {
                // 另一条安装流程在处理；本交付已落库，关闭窗口避免迟到回调覆盖状态。
                dispatch(Event.ConfirmDelivery(verify.deliveryToken))
            }
        } else {
            // Android 后台启动 Activity 受限：发通知，用户点通知/下次进入时安装。
            dispatch(Event.DownloadCompletedInBackground(verify.info, verify.deliveryToken))
        }
    }

    private fun isDeliveryCurrent(token: DeliveryToken): Boolean =
        dispatch(Event.IsDeliveryCurrent(token)) as Boolean

    /** 仅允许在 reducer 内调用（已持有 transitionLock）；磁盘/存储/调度副作用写入 [effects]。 */
    private fun reduceAcceptDownloadSuccess(
        info: UpdateInfo?,
        apkPath: String?,
        workId: String?,
        pendingPath: String?,
        pendingFileExists: Boolean,
        candidateExists: Boolean,
        effects: Effects,
        snapshot: StoreSnapshot,
    ): VerifyDownload? {
        if (info == null) {
            // 无对应更新信息：旧任务残留，静默清理，不能弹失败。
            cleanupStaleDownload(apkPath, workId, effects)
            return null
        }
        val currentPendingPath = snapshot.downloadedApkPath
        val pendingMatches = snapshot.downloadedVersion == info.versionName &&
            pendingPath != null && pendingPath == currentPendingPath && pendingFileExists
        if (snapshot.installerLaunchedVersion == info.versionName) {
            // 已交给系统安装器但用户取消安装：不自动再次拉起。待安装记录若仍有效则保留。
            if (!pendingMatches) finishConsumedSuccess(workId, effects)
            return null
        }
        if (workId != null && snapshot.consumedWorkId == workId) {
            // 同一个 SUCCEEDED 结果已处理过：若后台完成/待授权记录仍有效，不能清掉安装入口。
            if (pendingMatches) return null
            finishConsumedSuccess(workId, effects)
            return null
        }
        if (!isNewerVersion(info.versionName, environment.currentVersionName)) {
            if (workId != null) effects.add { store.consumedWorkId = workId }
            cleanupStaleDownload(apkPath, workId, effects)
            // 已装更新的迟到成功同样是终态：Worker 写回的线路健康要能反映到 state（#1）。
            refreshRouteHealthFromStore(effects)
            return null
        }
        val candidate = apkPath?.let { File(it) }
        _state.update { it.copy(phase = UpdatePhase.Verifying(info)) }
        // Worker 在返回 SUCCEEDED 前已把成功线路写回 store，这里同步给 state（#1）。
        refreshRouteHealthFromStore(effects)
        if (candidate == null || !candidateExists) {
            if (workId != null) effects.add { store.consumedWorkId = workId }
            failDownloadInternal(info, UpdateFailure.FileUnavailable, effects)
            return null
        }
        val deliveryToken = deliveryGuard.beginDelivery()
        return VerifyDownload(info, candidate, workId, deliveryToken)
    }

    /** 已消费的成功结果：只清待安装记录/取消旧任务，不删除安装器可能仍在读取的 APK。 */
    private fun finishConsumedSuccess(workId: String?, effects: Effects) {
        effects.add { if (workId != null) store.consumedWorkId = workId }
        clearPendingInstall(effects)
        clearDownloadRetry(effects)
        effects.add { scheduler.cancel(workId) }
        _state.update { if (it.phase is UpdatePhase.Idle) it else it.copy(phase = UpdatePhase.Idle) }
    }

    /** 清理“目标版本已安装/无更新信息”场景的残留下载与后台任务状态。 */
    private fun cleanupStaleDownload(apkPath: String?, workId: String? = null, effects: Effects) {
        effects.add {
            runCatching { apkPath?.let { File(it).delete() } }
            runCatching { environment.workDir.listFiles()?.forEach { it.delete() } }
        }
        clearPendingInstall(effects)
        clearDownloadRetry(effects)
        effects.add { scheduler.cancel(workId) }
        _state.update { if (it.phase is UpdatePhase.Idle) it else it.copy(phase = UpdatePhase.Idle) }
    }

    /** 前台/点通知后安装已下载的 APK（从持久化 store 恢复，跨进程可用）。 */
    fun installDownloadedIfReady() {
        scope.launch { installPendingIfAny() }
    }

    /** @return true 表示安装/授权/校验流程已接管 UI，冷启动检查不得覆盖。 */
    private suspend fun installPendingIfAny(): Boolean {
        if (!installInProgress.compareAndSet(false, true)) return true
        return try {
            installPendingIfAnyLocked()
        } finally {
            installInProgress.set(false)
        }
    }

    private suspend fun installPendingIfAnyLocked(): Boolean {
        val version = store.downloadedVersion ?: return false
        val path = store.downloadedApkPath ?: return false
        val fileExists = File(path).isFile
        val plan = dispatch(Event.PrepareInstallPending(version, path, fileExists)) as InstallPendingPlan
        return when (plan) {
            InstallPendingPlan.None -> false
            is InstallPendingPlan.Verify -> {
                val token = plan.deliveryToken
                val invalid = validator.validate(plan.file)
                if (invalid != null) {
                    plan.file.delete()
                    dispatch(Event.PendingVerificationFailed(plan.info, invalid, token))
                    return true
                }
                // 校验唤醒后可能是旧交付（切通道/新下载已 revoke）：不得再启动安装器。
                if (!isDeliveryCurrent(token)) return true
                if (!installer.canInstallPackages()) {
                    dispatch(Event.PendingNeedsInstallPermission(plan.info, token))
                    return true
                }
                launchInstaller(plan.info, plan.file, token)
                true
            }
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）；磁盘/存储副作用写入 [effects]。 */
    private fun prepareInstallPending(
        event: Event.PrepareInstallPending,
        effects: Effects,
        snapshot: StoreSnapshot,
    ): InstallPendingPlan {
        // store 快照与文件检查之间状态可能被其它并发事件改写：不匹配时放弃本次安装尝试。
        if (snapshot.downloadedVersion != event.version || snapshot.downloadedApkPath != event.path) {
            return InstallPendingPlan.None
        }
        if (!isNewerVersion(event.version, environment.currentVersionName)) {
            effects.add { File(event.path).delete() }
            clearPendingInstall(effects)
            return InstallPendingPlan.None
        }
        if (snapshot.installerLaunchedVersion == event.version) {
            // 已经拉起过安装器（用户取消/未完成）：不自动重复拉起。
            clearPendingInstall(effects)
            return InstallPendingPlan.None
        }
        if (!event.fileExists) {
            clearPendingInstall(effects)
            return InstallPendingPlan.None
        }
        val info = snapshot.cachedInfo?.takeIf { it.versionName == event.version }
            ?: syntheticInfo(event.version)
        _state.update { it.copy(phase = UpdatePhase.Verifying(info)) }
        // 待安装恢复同样是异步校验→安装交付：开具 delivery token，防止切通道/新下载后旧结果落地。
        val deliveryToken = deliveryGuard.beginDelivery()
        return InstallPendingPlan.Verify(info, File(event.path), deliveryToken)
    }

    private suspend fun launchInstaller(
        info: UpdateInfo,
        file: File,
        deliveryToken: DeliveryToken,
    ) {
        // 启动前复验：校验/落库与真正拉起安装器之间可能已切通道、开始新下载或失败。
        if (!isDeliveryCurrent(deliveryToken)) return
        // 与源不同：Main 线程切换由 UpdateInstaller 实现负责（契约 §1.9）。
        val result = installer.install(file, info.versionName)
        // install() 是唯一挂起点；返回后再次复验 token，旧交付不得写安装器标记或派发结果。
        if (!isDeliveryCurrent(deliveryToken)) return
        // 结果处理不持锁落盘（标记 commit 在锁外，避免 UI 线程等锁）。
        when (result) {
            InstallResult.Launched -> {
                try {
                    store.markInstallerLaunched(info.versionName, environment.currentVersionCode)
                } catch (e: Exception) {
                    // 落盘失败不能把已发出的安装流程倒回；记录日志并继续清理待安装记录。
                    environment.log("记录安装器拉起标记失败", e)
                }
                dispatch(Event.InstallerLaunched(info, deliveryToken))
            }

            InstallResult.PermissionRequired ->
                dispatch(Event.InstallerPermissionRequired(info, deliveryToken))

            is InstallResult.Failed ->
                dispatch(Event.InstallerFailed(info, result.failure, deliveryToken))
        }
    }

    /**
     * 强制缓存展示后后台校验：Release 被删除/元数据回滚时，服务端结果会清缓存并关闭弹窗
     * （0ea927d）；网络失败则保留缓存的强制提示（离线降级）。
     *
     * 仅允许在 reducer 内调用（已持有 transitionLock）。
     */
    private fun verifyCachedForcedInternal(snapshot: StoreSnapshot) {
        if (!snapshot.autoCheckEnabled) return
        if (verifyCachedJob?.isActive == true) return
        val now = clock()
        if (now - lastForcedVerifyAtMillis < config.autoRetryIntervalMs) return
        lastForcedVerifyAtMillis = now
        val id = taskId
        val channel = snapshot.channel
        verifyCachedJob = scope.launch {
            val result = source.fetchLatest(channel)
            dispatch(Event.VerifyCachedCompleted(id, result))
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun armDownloadWatchdog(info: UpdateInfo, workId: String?, generation: Long) {
        if (downloadWatchdogJob?.isActive == true) return
        downloadWatchdogJob = scope.launch {
            delay(config.downloadStartTimeoutMs)
            // 深审 P2：delay 是被取消点，但仍显式 ensureActive，避免边界情况下
            // 已取消看门狗继续走失败逻辑；代际/phase 校验在 WatchdogFired reducer 内。
            currentCoroutineContext().ensureActive()
            dispatch(Event.WatchdogFired(generation, info, workId))
        }
    }

    private fun cancelDownloadWatchdog() {
        downloadWatchdogJob?.cancel()
        downloadWatchdogJob = null
    }

    private fun isDownloadInProgressPhase(phase: UpdatePhase): Boolean =
        phase is UpdatePhase.Downloading ||
            phase is UpdatePhase.Verifying ||
            phase is UpdatePhase.NeedInstallPermission

    /** 清理已安装/过期的 APK 缓存（5f598bb：安装后清理）；更高版本、暂停快照对应版本保留（含超过 7 天）。 */
    private fun cleanupOldDownloadCache() {
        val files = environment.workDir.listFiles() ?: return
        val now = clock()
        val prefix = config.sanitizedDownloadFilePrefix + "-"
        val pausedVersion = pausedDownload
            ?.info?.versionName
            ?.let(::downloadFileVersion)
        files.forEach { file ->
            val name = file.name
            val version = name
                .removePrefix(prefix)
                .removeSuffix(".segments")
                .removeSuffix(".part")
                .removeSuffix(".apk")
            if (pausedVersion != null && version == pausedVersion) return@forEach
            val keepForUpdate = version.isNotBlank() &&
                isNewerVersion(version, environment.currentVersionName)
            val tooOld = now - file.lastModified() >= 7L * 24 * 60 * 60 * 1_000L
            if (!keepForUpdate || tooOld) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }
    }

    private fun currentActionInfo(): UpdateInfo? = when (val phase = _state.value.phase) {
        is UpdatePhase.Available -> phase.info
        is UpdatePhase.Downloading -> phase.info
        is UpdatePhase.Verifying -> phase.info
        is UpdatePhase.NeedInstallPermission -> phase.info
        is UpdatePhase.InstallNotCompleted -> phase.info
        is UpdatePhase.DownloadFailed -> phase.info
        else -> null
    }

    /**
     * 把 store 里的线路健康同步进 state（#1）。
     *
     * 线路健康由后台 Worker 进程写进 store，`UpdateUiState.routeHealth` 却只在 init 读过一次；
     * 若下载终态不刷新，`state.routeHealth` 会一直是冷启动快照，设置面板随之显示陈旧数据。
     */
    private fun refreshRouteHealthFromStore(effects: Effects) {
        effects.add {
            val health = store.routeHealth()
            dispatch(Event.RouteHealthLoaded(health))
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）；外部副作用写入 [effects]。 */
    private fun failDownloadInternal(
        info: UpdateInfo,
        failure: UpdateFailure,
        effects: Effects,
        networkPolicyBlocked: Boolean = false,
    ) {
        pendingPause = false
        deliveryGuard.revokeDelivery()
        clearPausedSnapshot(effects)
        clearDownloadRetry(effects)
        if (failure == UpdateFailure.ReleaseUnavailable) {
            // Release/资产已下架（0ea927d + 5f598bb 重置节流）：清缓存与强制状态，弹可关闭的一次性失败提示，
            // 避免用同一缓存 URL 无限重试/重启后再次强制。
            effects.add {
                store.clearCache()
                store.lastSuccessAtMillis = 0L
                store.lastAttemptAtMillis = 0L
            }
            clearPendingInstall(effects)
            effects.add { scheduler.cancel() }
            downloadActiveInProcess = false
            activeForced = false
            _state.update {
                it.copy(
                    phase = UpdatePhase.DownloadFailed(
                        info = info,
                        failure = failure,
                        forced = false,
                        escapeAllowed = true,
                    ),
                    forcedEscapeAllowed = true,
                )
            }
            refreshRouteHealthFromStore(effects)
            return
        }
        if (!isNewerVersion(info.versionName, environment.currentVersionName)) {
            // 已安装完成后的迟到失败（旧任务/旧回调）不应再打扰用户。
            cleanupStaleDownload(null, effects = effects)
            refreshRouteHealthFromStore(effects)
            return
        }
        effects.add { _events.tryEmit(UpdateEvent.DownloadFailed(info, failure)) }
        val forced = activeForced ||
            (_state.value.phase as? UpdatePhase.DownloadFailed)?.forced == true
        // 计量网络策略拦截不是下载失败，不计入强制更新的失败逃生阈值。
        val failures = if (networkPolicyBlocked) downloadFailureCount else ++downloadFailureCount
        val escapeAllowed = forced && failures >= config.forcedEscapeFailures
        _state.update {
            it.copy(
                phase = UpdatePhase.DownloadFailed(
                    info = info,
                    failure = failure,
                    forced = forced,
                    escapeAllowed = escapeAllowed,
                    networkPolicyBlocked = networkPolicyBlocked,
                ),
                forcedEscapeAllowed = escapeAllowed,
            )
        }
        refreshRouteHealthFromStore(effects)
    }

    private fun clearPendingInstall(effects: Effects) {
        effects.add {
            store.downloadedVersion = null
            store.downloadedApkPath = null
            notifier.cancelDownloadComplete()
        }
    }

    // ── 弹窗交互 ────────────────────────────────────────────────

    fun dismiss() {
        dispatch(Event.Dismiss)
    }

    private fun reduceDismiss(effects: Effects) {
        pendingPause = false
        val phase = _state.value.phase
        val retryWaiting = isRetryWaiting()
        if (retryWaiting) {
            abortRetryWait(effects)
        }
        when (phase) {
            is UpdatePhase.Available -> {
                if (phase.forced) return
                if (!retryWaiting) clearDownloadRetry(effects)
                val version = phase.info.versionName
                effects.add { store.dismissedVersion = version }
                effects.add { notifier.cancelUpdateAvailable() }
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.DownloadFailed -> {
                if (!retryWaiting) clearDownloadRetry(effects)
                if (phase.forced && !phase.escapeAllowed) return
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.NeedInstallPermission -> {
                clearDownloadRetry(effects)
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.Downloading -> {
                if (retryWaiting) {
                    _state.update { it.copy(phase = UpdatePhase.Idle) }
                    return
                }
                if (!phase.paused) return
                clearDownloadRetry(effects)
                clearPausedSnapshot(effects)
                abortActiveDownload(effects)
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.InstallNotCompleted -> {
                clearDownloadRetry(effects)
                // 用户已确认提示：清理标记、待消费结果与待安装记录，避免每次回前台重复弹出。
                effects.add {
                    store.installerLaunchedVersion = null
                    store.installerLaunchedVersionCode = null
                    store.savePendingInstallOutcome(null)
                }
                clearPendingInstall(effects)
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            else -> if (retryWaiting) {
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }
        }
    }

    fun retry() {
        dispatch(Event.Retry)
    }

    private fun reduceRetry(effects: Effects, snapshot: StoreSnapshot) {
        when (val phase = _state.value.phase) {
            is UpdatePhase.CheckFailed -> checkNowInternal(snapshot, effects)
            is UpdatePhase.DownloadFailed -> {
                clearDownloadRetry(effects)
                if (phase.failure == UpdateFailure.ReleaseUnavailable) {
                    checkNowInternal(snapshot, effects)
                    return
                }
                _state.update {
                    it.copy(
                        phase = UpdatePhase.Available(
                            UpdateTrigger.MANUAL,
                            phase.info,
                            forced = phase.forced,
                        ),
                    )
                }
                startDownloadInternal(effects)
            }

            else -> Unit
        }
    }

    /**
     * 0.7.0 消费平台安装器（PackageInstaller 状态回调 / MY_PACKAGE_REPLACED）留下的结果。
     *
     * - 成功（或目标版本已安装）：清理标记/结果并发出 InstallFinished(SUCCESS)，返回 false 允许继续冷启动检查；
     * - 取消/Play Protect 拦截/失败/未知：进入带原因的 [UpdatePhase.InstallNotCompleted]，
     *   保留待消费结果以便进程重启后仍能解释原因，dismiss 或开始新检查/下载时清除。
     *
     * @return true 表示已接管 UI（非成功结果），调用方不得覆盖该状态。
     */
    private fun consumeInstallOutcome(effects: Effects, snapshot: StoreSnapshot): Boolean {
        val raw = snapshot.pendingInstallOutcome ?: return false
        val version = raw.versionName.ifBlank {
            snapshot.installerLaunchedVersion ?: snapshot.downloadedVersion.orEmpty()
        }
        if (version.isBlank()) {
            effects.add { store.savePendingInstallOutcome(null) }
            return false
        }
        val outcome = raw.copy(versionName = version)
        val installed = outcome.kind == InstallOutcomeKind.SUCCESS ||
            !isNewerVersion(version, environment.currentVersionName)
        if (installed) {
            effects.add {
                store.savePendingInstallOutcome(null)
                store.installerLaunchedVersion = null
                store.installerLaunchedVersionCode = null
                store.lastSuccessAtMillis = clock()
            }
            effects.add {
                _events.tryEmit(
                    UpdateEvent.InstallFinished(version, outcome.copy(kind = InstallOutcomeKind.SUCCESS)),
                )
            }
            return false
        }
        val info = snapshot.cachedInfo?.takeIf { it.versionName == version }
            ?: syntheticInfo(version)
        val current = _state.value.phase
        if (current is UpdatePhase.InstallNotCompleted &&
            current.info.versionName == version &&
            current.reason == outcome.kind &&
            current.detail == outcome.message
        ) {
            // 冷启动时 onAppEntered 与 onAppResumed 可能先后消费同一保留结果：已展示时不重复发事件。
            return true
        }
        _state.update {
            it.copy(
                phase = UpdatePhase.InstallNotCompleted(
                    info = info,
                    reason = outcome.kind,
                    detail = outcome.message,
                ),
            )
        }
        effects.add { _events.tryEmit(UpdateEvent.InstallFinished(version, outcome)) }
        return true
    }

    /**
     * 比对「拉起安装器时的 versionCode」与当前 versionCode，判定上次安装是否真正完成。
     *
     * Launched 只代表 Intent 已发出；旧系统安装 Intent 无法拿到取消/拦截细分原因，
     * versionCode 未变化时以 UNKNOWN 进入 [UpdatePhase.InstallNotCompleted]。
     * PackageInstaller 路径的细分结果优先由 [consumeInstallOutcome] 消费。
     *
     * @return true 表示已展示 [UpdatePhase.InstallNotCompleted]（调用方不应再覆盖该状态）。
     */
    private fun reduceResolveInstallerOutcome(effects: Effects, snapshot: StoreSnapshot): Boolean {
        val launchedVersion = snapshot.installerLaunchedVersion ?: return false
        val launchedCode = snapshot.installerLaunchedVersionCode ?: return false
        if (environment.currentVersionCode != launchedCode) {
            effects.add {
                store.installerLaunchedVersion = null
                store.installerLaunchedVersionCode = null
                store.lastSuccessAtMillis = clock()
            }
            effects.add {
                _events.tryEmit(
                    UpdateEvent.InstallFinished(
                        launchedVersion,
                        InstallOutcome(launchedVersion, InstallOutcomeKind.SUCCESS),
                    ),
                )
            }
            return false
        }
        val current = _state.value.phase
        if (current is UpdatePhase.InstallNotCompleted &&
            current.info.versionName == launchedVersion &&
            current.reason == InstallOutcomeKind.UNKNOWN
        ) {
            return true
        }
        val info = snapshot.cachedInfo?.takeIf { it.versionName == launchedVersion }
            ?: syntheticInfo(launchedVersion)
        _state.update {
            it.copy(phase = UpdatePhase.InstallNotCompleted(info, reason = InstallOutcomeKind.UNKNOWN))
        }
        effects.add {
            _events.tryEmit(
                UpdateEvent.InstallFinished(
                    launchedVersion,
                    InstallOutcome(launchedVersion, InstallOutcomeKind.UNKNOWN),
                ),
            )
        }
        return true
    }

    private fun syntheticInfo(version: String) = UpdateInfo(
        versionName = version,
        tagName = "v$version",
        title = version,
        notes = "",
        publishedAt = null,
        htmlUrl = "",
        apkUrl = "",
        apkSizeBytes = 0L,
        sha256 = null,
        sha256Url = null,
    )

    /**
     * 应用回到前台：处理「安装权限」返回续装，以及**通知被拒/后台完成**场景。
     * 后台下载完成时若通知不可见，管理器只会把 APK 落到 store；用户下一次回到应用时
     * 在这里自动继续安装（无需等进程重启）。
     */
    fun onAppResumed() {
        val action = dispatch(Event.OnAppResumed) as AppResumedAction
        if (action.checkInstallPermission && installer.canInstallPackages()) {
            scope.launch { installPendingIfAny() }
        }
        if (action.resolvePending) {
            scope.launch {
                if (dispatch(Event.ConsumeInstallOutcome) as Boolean) return@launch
                if (!(dispatch(Event.ResolveInstallerOutcome) as Boolean)) {
                    installPendingIfAny()
                }
            }
        }
    }

    private fun reduceAppResumed(): AppResumedAction {
        val phase = _state.value.phase
        return AppResumedAction(
            checkInstallPermission = phase is UpdatePhase.NeedInstallPermission,
            // InstallNotCompleted 也重新尝试消费：早期仅 UNKNOWN 时若细分结果随后到达可替换原因；
            // consumeInstallOutcome/resolveInstallerOutcome 已保证已展示时幂等不重复发事件。
            resolvePending = phase is UpdatePhase.Idle ||
                phase is UpdatePhase.UpToDate ||
                phase is UpdatePhase.InstallNotCompleted,
        )
    }

    fun openInstallPermissionSettings() {
        runCatching { installer.openInstallPermissionSettings() }
    }
}
