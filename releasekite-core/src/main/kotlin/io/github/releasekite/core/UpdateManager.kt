package io.github.releasekite.core

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
) {

    private val _state = MutableStateFlow(
        UpdateUiState(currentVersionName = environment.currentVersionName),
    )
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val entered = AtomicBoolean(false)
    /** 安装流程防重入（5f598bb）：并发 onResume/成功回调只允许一次拉起安装器。 */
    private val installInProgress = AtomicBoolean(false)

    // 以下字段只允许在 transitionLock 内（即 dispatch/reduce）读写。
    private val transitionLock = Any()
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
        data class VerifyCachedCompleted(
            val id: Long,
            val result: Result<UpdateInfo>,
        ) : Event
        data object StartDownload : Event
        data class BindWork(val generation: Long, val workId: String) : Event
        data class AfterEnqueue(val generation: Long, val workId: String?) : Event
        data class IsCurrentGeneration(val generation: Long) : Event
        data class EnqueueFailed(
            val generation: Long,
            val info: UpdateInfo,
            val error: Throwable,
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
        ) : Event
        data class DownloadVerificationFailed(
            val info: UpdateInfo,
            val workId: String?,
            val failure: UpdateFailure,
        ) : Event
        data class DownloadStoreFailed(val info: UpdateInfo) : Event
        data class DownloadCompletedInBackground(val info: UpdateInfo) : Event
        data class InstallerLaunched(val info: UpdateInfo) : Event
        data class InstallerPermissionRequired(val info: UpdateInfo) : Event
        data class InstallerFailed(val info: UpdateInfo, val failure: UpdateFailure) : Event
        data object PrepareInstallPending : Event
        data class PendingVerificationFailed(val info: UpdateInfo, val failure: UpdateFailure) : Event
        data class PendingNeedsInstallPermission(val info: UpdateInfo) : Event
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
    )

    private sealed interface InstallPendingPlan {
        data object None : InstallPendingPlan
        data class Verify(val info: UpdateInfo, val file: File) : InstallPendingPlan
    }

    /** 单一串行状态入口：同一时刻只有一个线程执行 [reduce]；事件处理保持 reentrant。 */
    private fun dispatch(event: Event): Any? = synchronized(transitionLock) {
        reduce(event)
    }

    private fun reduce(event: Event): Any? {
        when (event) {
        Event.Init -> {
            _state.update {
                it.copy(
                    autoCheckEnabled = store.autoCheckEnabled,
                    channel = store.channel,
                    betaChannelEnabled = config.betaChannelEnabled,
                    routeHealth = store.routeHealth(),
                )
            }
        }

        Event.ResolveInstallerOutcome -> return reduceResolveInstallerOutcome()
        Event.IsDownloadInProgress -> return isDownloadInProgressPhase(_state.value.phase)

        is Event.StartCheck -> startCheckInternal(event.trigger)
        Event.CheckNow -> checkNowInternal()

        is Event.SetAutoCheckEnabled -> {
            store.autoCheckEnabled = event.enabled
            _state.update { it.copy(autoCheckEnabled = event.enabled) }
        }

        is Event.SetChannel -> {
            val channel = event.channel
            // Beta 通道被配置关闭时忽略切换（配置是最终事实来源）。
            if (channel == UpdateChannel.BETA && !config.betaChannelEnabled) return null
            if (store.channel == channel) return null
            store.channel = channel
            store.clearCache()
            store.lastSuccessAtMillis = 0L
            store.lastAttemptAtMillis = 0L
            store.dismissedVersion = null
            taskId++
            checkJob?.cancel()
            _state.update { it.copy(channel = channel, phase = UpdatePhase.Idle) }
        }

        Event.ResetRouteHealth -> {
            store.updateRouteHealth(emptyMap())
            _state.update { it.copy(routeHealth = emptyMap()) }
        }

        is Event.ShowCached -> {
            if (isDownloadInProgressPhase(_state.value.phase)) return null
            // 冷启动展示缓存时也必须重新计算 forced 与灰度资格（21ba14b / 038699a）：
            // - 否则「暂时退出」后重启的强制弹窗会丢失 forced，变成可取消；
            // - 未命中灰度的设备也不能因为缓存而绕过 rollout。
            val forced = UpdateRollout.isForced(event.info, environment.currentVersionName)
            val eligible = UpdateRollout.isEligible(store.installId, event.info)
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
                        lastCheckAtMillis = store.lastSuccessAtMillis,
                    )
                }
            }
            if (forced) verifyCachedForcedInternal()
        }

        is Event.ShowRolloutPending -> {
            if (isDownloadInProgressPhase(_state.value.phase)) return null
            _state.update { current ->
                if (isDownloadInProgressPhase(current.phase)) {
                    current
                } else {
                    current.copy(
                        phase = UpdatePhase.RolloutPending(
                            event.info,
                            event.info.rolloutPercent,
                        ),
                        lastCheckAtMillis = store.lastSuccessAtMillis,
                    )
                }
            }
        }

        is Event.CheckCompleted -> {
            if (event.id != taskId) return null
            event.result.fold(
                onSuccess = { info ->
                    store.lastSuccessAtMillis = clock()
                    store.lastAttemptAtMillis = clock()
                    store.saveCached(info)
                    // 新检查结果代表新一轮更新：清空上一次强制更新的失败计数。
                    downloadFailureCount = 0
                    val newer = isNewerVersion(info.versionName, environment.currentVersionName)
                    val forced = UpdateRollout.isForced(info, environment.currentVersionName)
                    val eligible = UpdateRollout.isEligible(store.installId, info)
                    val phase = when {
                        !newer -> {
                            store.clearCache()
                            UpdatePhase.UpToDate(event.trigger, environment.currentVersionName)
                        }
                        // 强制更新优先于「用户取消过该版本」与灰度分桶。
                        forced -> UpdatePhase.Available(event.trigger, info, forced = true)
                        event.trigger == UpdateTrigger.AUTO &&
                            !UpdatePolicy.shouldAutoPrompt(
                                info,
                                environment.currentVersionName,
                                store.dismissedVersion,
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
                    store.lastAttemptAtMillis = clock()
                    if (failure == UpdateFailure.NoRelease) store.clearCache()
                    val fallbackCached = if (event.trigger == UpdateTrigger.AUTO) {
                        store.cachedInfo()?.takeIf {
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

                        !UpdateRollout.isEligible(store.installId, fallbackCached) ->
                            UpdatePhase.RolloutPending(fallbackCached, fallbackCached.rolloutPercent)

                        fallbackCached.versionName == store.dismissedVersion ->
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

        is Event.VerifyCachedCompleted -> {
            if (event.id != taskId) return null
            if (_state.value.phase !is UpdatePhase.Available) return null
            event.result.onSuccess { latest ->
                store.lastSuccessAtMillis = clock()
                store.lastAttemptAtMillis = clock()
                val newer = isNewerVersion(latest.versionName, environment.currentVersionName)
                val forced = UpdateRollout.isForced(latest, environment.currentVersionName)
                val eligible = UpdateRollout.isEligible(store.installId, latest)
                val phase = when {
                    !newer -> {
                        store.clearCache()
                        UpdatePhase.UpToDate(UpdateTrigger.AUTO, environment.currentVersionName)
                    }

                    forced -> {
                        store.saveCached(latest)
                        UpdatePhase.Available(UpdateTrigger.AUTO, latest, forced = true)
                    }

                    !eligible -> {
                        store.saveCached(latest)
                        UpdatePhase.RolloutPending(latest, latest.rolloutPercent)
                    }

                    else -> {
                        store.saveCached(latest)
                        UpdatePhase.Available(UpdateTrigger.AUTO, latest)
                    }
                }
                _state.update { it.copy(phase = phase, lastCheckAtMillis = clock()) }
            }.onFailure { error ->
                // 先持久化失败尝试时间（节流；与源 `store.lastAttemptAtMillis = clock()` 一致）。
                store.lastAttemptAtMillis = clock()
                // 深审 P1：NoRelease（Release 已删除/回滚）应撤销缓存强制提示；
                // 但 verify 在途期间用户可能已开始下载/进入待安装/校验，此时清缓存或置 Idle 会
                // 覆盖真实下载态——只有仍停留在 Available（强制提示本身）才允许关闭。
                if ((error as? UpdateException)?.failure == UpdateFailure.NoRelease &&
                    _state.value.phase is UpdatePhase.Available
                ) {
                    store.clearCache()
                    _state.update { it.copy(phase = UpdatePhase.Idle) }
                }
                // 离线/其它网络异常：保留缓存强制，退避窗口内不再重复后台校验（手动检查不受限）。
            }
        }

        Event.StartDownload -> startDownloadInternal()

        is Event.BindWork -> return if (event.generation == downloadGeneration) {
            activeDownloadWorkId = event.workId
            true
        } else {
            false
        }

        is Event.AfterEnqueue -> {
            if (event.generation != downloadGeneration) {
                event.workId?.let { scheduler.cancel(it) }
            } else if (_state.value.phase !is UpdatePhase.Downloading) {
                event.workId?.let { scheduler.cancel(it) }
                activeDownloadWorkId = null
            }
        }

        is Event.IsCurrentGeneration -> return event.generation == downloadGeneration

        is Event.EnqueueFailed -> {
            if (event.generation != downloadGeneration) return null
            environment.log("更新下载入队失败", event.error)
            cancelDownloadWatchdog()
            activeDownloadWorkId = null
            downloadActiveInProcess = false
            if (_state.value.phase is UpdatePhase.Downloading) {
                failDownloadInternal(event.info, UpdateFailure.Network)
            }
        }

        is Event.WorkState -> return reduceWorkState(event.work)

        is Event.WatchdogFired -> {
            if (event.generation != downloadGeneration) return null
            if (_state.value.phase is UpdatePhase.Downloading) {
                // 异步入队失败/后台调度长时间不启动：主动失败并取消任务，
                // 避免不可取消的「0%」界面卡死（4c2a56c）。先使代际失效，迟到的入队结果只能清理自己。
                downloadGeneration++
                val currentId = event.workId ?: activeDownloadWorkId
                scheduler.cancel(currentId)
                activeDownloadWorkId = null
                downloadActiveInProcess = false
                environment.log("更新下载启动看门狗超时：$currentId")
                failDownloadInternal(event.info, UpdateFailure.Timeout)
            }
        }

        is Event.AcceptDownloadSuccess -> return reduceAcceptDownloadSuccess(
            event.info,
            event.apkPath,
            event.workId,
        )

        is Event.DownloadVerificationFailed -> {
            if (event.workId != null) store.consumedWorkId = event.workId
            failDownloadInternal(event.info, event.failure)
        }

        is Event.DownloadStoreFailed -> failDownloadInternal(event.info, UpdateFailure.FileUnavailable)

        is Event.DownloadCompletedInBackground -> {
            notifier.notifyDownloadComplete(event.info)
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }

        is Event.InstallerLaunched -> {
            clearPendingInstall()
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }

        is Event.InstallerPermissionRequired ->
            _state.update { it.copy(phase = UpdatePhase.NeedInstallPermission(event.info)) }

        is Event.InstallerFailed -> failDownloadInternal(event.info, event.failure)

        Event.PrepareInstallPending -> return prepareInstallPending()

        is Event.PendingVerificationFailed -> {
            clearPendingInstall()
            failDownloadInternal(event.info, event.failure)
        }

        is Event.PendingNeedsInstallPermission ->
            _state.update { it.copy(phase = UpdatePhase.NeedInstallPermission(event.info)) }

        Event.Dismiss -> reduceDismiss()

        Event.Retry -> reduceRetry()

            Event.OnAppResumed -> reduceAppResumed()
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
        scope.launch { dispatch(Event.Init) }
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

    private fun checkNowInternal() {
        if (!isDownloadInProgressPhase(_state.value.phase)) {
            startCheckInternal(UpdateTrigger.MANUAL)
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun startCheckInternal(trigger: UpdateTrigger) {
        val id = ++taskId
        checkJob?.cancel()
        _state.update { it.copy(phase = UpdatePhase.Checking(trigger)) }
        checkJob = scope.launch {
            val result = source.fetchLatest(store.channel)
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

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun startDownloadInternal() {
        val available = _state.value.phase as? UpdatePhase.Available ?: return
        val info = available.info
        notifier.prepare()
        clearPendingInstall()
        store.installerLaunchedVersion = null
        store.installerLaunchedVersionCode = null
        store.consumedWorkId = null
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
        val generation = ++downloadGeneration
        // 进入下载态立即武装启动看门狗（不能等 WAITING 回调，异步入队失败时也要能恢复）。
        armDownloadWatchdog(info, workId = null, generation = generation)
        scope.launch {
            var boundWorkId: String? = null
            try {
                scheduler.enqueue(
                    DownloadRequest(
                        info = info,
                        repository = config.repository,
                        filePrefix = config.sanitizedDownloadFilePrefix,
                        userAgent = config.userAgent,
                        mirrors = config.downloadMirrors,
                        requireChecksum = config.requireChecksum,
                        timeoutMs = config.downloadTimeoutMs,
                        segments = config.downloadSegments,
                    ),
                ) { id ->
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
                dispatch(Event.EnqueueFailed(generation, info, e))
            }
        }
    }

    private suspend fun onWorkState(work: DownloadWorkState) {
        val success = dispatch(Event.WorkState(work)) as? SuccessTarget ?: return
        handleDownloadSucceeded(success.apkPath, success.workId, success.info)
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun reduceWorkState(work: DownloadWorkState): SuccessTarget? {
        if (!claimWorkEvent(work)) return null
        val target = work.info ?: currentActionInfo() ?: store.cachedInfo()
        if (target != null) {
            activeForced = UpdateRollout.isForced(target, environment.currentVersionName)
        }
        return when (work.status) {
            DownloadWorkState.Status.IDLE -> null

            DownloadWorkState.Status.WAITING -> {
                val info = target ?: return null
                downloadActiveInProcess = true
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
                _state.update { current ->
                    // 下载任务已在运行：即使冷启动检查尚在 Checking，也以真实下载态为准。
                    current.copy(
                        phase = UpdatePhase.Downloading(info, work.downloadedBytes, work.totalBytes),
                    )
                }
                null
            }

            DownloadWorkState.Status.SUCCEEDED -> {
                cancelDownloadWatchdog()
                downloadGeneration++
                downloadActiveInProcess = false
                activeDownloadWorkId = null
                // 只取消当前任务；不要取消唯一任务队列，否则可能误伤刚重试的新任务。
                scheduler.cancel(work.workId)
                // 安装/校验可能挂起，不能持锁执行；返回给 onWorkState 在锁外继续处理。
                SuccessTarget(work.apkPath, work.workId, target)
            }

            DownloadWorkState.Status.FAILED,
            DownloadWorkState.Status.CANCELLED,
            -> {
                cancelDownloadWatchdog()
                downloadGeneration++
                if (!downloadActiveInProcess) {
                    // 历史会话的 FAILED/CANCELLED（进程重启后回放，4ff01e7）：
                    // 静默清理，不再用缓存信息弹「更新失败」。
                    scheduler.cancel(work.workId)
                    clearPendingInstall()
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
                    refreshRouteHealthFromStore()
                    return null
                }
                downloadActiveInProcess = false
                activeDownloadWorkId = null
                val info = target
                clearPendingInstall()
                // 失败弹窗展示后同样取消该任务；重试会重新入队，不再回放旧 FAILED。
                scheduler.cancel(work.workId)
                if (info != null) {
                    failDownloadInternal(info, work.failure ?: UpdateFailure.Network)
                } else {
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
        val id = work.workId ?: return true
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
        val verify = dispatch(Event.AcceptDownloadSuccess(info, apkPath, workId)) as? VerifyDownload
            ?: return
        val file = verify.file
        // 校验与落库在锁外进行（磁盘 I/O 不持状态锁；此时 phase=Verifying，UI 动作会被状态机忽略）。
        val invalid = validator.validate(file)
        if (invalid != null) {
            file.delete()
            dispatch(Event.DownloadVerificationFailed(verify.info, workId, invalid))
            return
        }
        try {
            store.downloadedVersion = verify.info.versionName
            store.downloadedApkPath = file.absolutePath
            // 校验通过并写入待安装记录后再标记消费；重复成功回调不会清掉这条记录。
            if (workId != null) store.consumedWorkId = workId
        } catch (e: Exception) {
            environment.log("写入待安装记录失败", e)
            dispatch(Event.DownloadStoreFailed(verify.info))
            return
        }
        if (environment.isAppForeground) {
            if (installInProgress.compareAndSet(false, true)) {
                try {
                    launchInstaller(verify.info, file)
                } finally {
                    installInProgress.set(false)
                }
            }
        } else {
            // Android 后台启动 Activity 受限：发通知，用户点通知/下次进入时安装。
            dispatch(Event.DownloadCompletedInBackground(verify.info))
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun reduceAcceptDownloadSuccess(
        info: UpdateInfo?,
        apkPath: String?,
        workId: String?,
    ): VerifyDownload? {
        if (info == null) {
            // 无对应更新信息：旧任务残留，静默清理，不能弹失败。
            cleanupStaleDownload(apkPath, workId)
            return null
        }
        val pendingPath = store.downloadedApkPath
        val pendingMatches = store.downloadedVersion == info.versionName &&
            pendingPath != null && File(pendingPath).isFile
        if (store.installerLaunchedVersion == info.versionName) {
            // 已交给系统安装器但用户取消安装：不自动再次拉起。待安装记录若仍有效则保留。
            if (!pendingMatches) finishConsumedSuccess(workId)
            return null
        }
        if (workId != null && store.consumedWorkId == workId) {
            // 同一个 SUCCEEDED 结果已处理过：若后台完成/待授权记录仍有效，不能清掉安装入口。
            if (pendingMatches) return null
            finishConsumedSuccess(workId)
            return null
        }
        if (!isNewerVersion(info.versionName, environment.currentVersionName)) {
            if (workId != null) store.consumedWorkId = workId
            cleanupStaleDownload(apkPath, workId)
            // 已装更新的迟到成功同样是终态：Worker 写回的线路健康要能反映到 state（#1）。
            refreshRouteHealthFromStore()
            return null
        }
        val candidate = apkPath?.let { File(it) }
        _state.update { it.copy(phase = UpdatePhase.Verifying(info)) }
        // Worker 在返回 SUCCEEDED 前已把成功线路写回 store，这里同步给 state（#1）。
        refreshRouteHealthFromStore()
        if (candidate == null || !candidate.isFile) {
            if (workId != null) store.consumedWorkId = workId
            failDownloadInternal(info, UpdateFailure.FileUnavailable)
            return null
        }
        return VerifyDownload(info, candidate, workId)
    }

    /** 已消费的成功结果：只清待安装记录/取消旧任务，不删除安装器可能仍在读取的 APK。 */
    private fun finishConsumedSuccess(workId: String?) {
        if (workId != null) store.consumedWorkId = workId
        clearPendingInstall()
        scheduler.cancel(workId)
        _state.update { if (it.phase is UpdatePhase.Idle) it else it.copy(phase = UpdatePhase.Idle) }
    }

    /** 清理“目标版本已安装/无更新信息”场景的残留下载与后台任务状态。 */
    private fun cleanupStaleDownload(apkPath: String?, workId: String? = null) {
        runCatching { apkPath?.let { File(it).delete() } }
        runCatching { environment.workDir.listFiles()?.forEach { it.delete() } }
        clearPendingInstall()
        scheduler.cancel(workId)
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
        val plan = dispatch(Event.PrepareInstallPending) as InstallPendingPlan
        return when (plan) {
            InstallPendingPlan.None -> false
            is InstallPendingPlan.Verify -> {
                val invalid = validator.validate(plan.file)
                if (invalid != null) {
                    plan.file.delete()
                    dispatch(Event.PendingVerificationFailed(plan.info, invalid))
                    return true
                }
                if (!installer.canInstallPackages()) {
                    dispatch(Event.PendingNeedsInstallPermission(plan.info))
                    return true
                }
                launchInstaller(plan.info, plan.file)
                true
            }
        }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun prepareInstallPending(): InstallPendingPlan {
        val version = store.downloadedVersion ?: return InstallPendingPlan.None
        val path = store.downloadedApkPath ?: return InstallPendingPlan.None
        if (!isNewerVersion(version, environment.currentVersionName)) {
            File(path).delete()
            clearPendingInstall()
            return InstallPendingPlan.None
        }
        if (store.installerLaunchedVersion == version) {
            // 已经拉起过安装器（用户取消/未完成）：不自动重复拉起。
            clearPendingInstall()
            return InstallPendingPlan.None
        }
        val file = File(path)
        if (!file.isFile) {
            clearPendingInstall()
            return InstallPendingPlan.None
        }
        val info = store.cachedInfo()?.takeIf { it.versionName == version }
            ?: syntheticInfo(version)
        _state.update { it.copy(phase = UpdatePhase.Verifying(info)) }
        return InstallPendingPlan.Verify(info, file)
    }

    private suspend fun launchInstaller(info: UpdateInfo, file: File) {
        // 与源不同：Main 线程切换由 UpdateInstaller 实现负责（契约 §1.9）。
        val result = installer.install(file)
        // install() 是唯一挂起点；结果处理不持锁落盘（标记 commit 在锁外，避免 UI 线程等锁）。
        when (result) {
            InstallResult.Launched -> {
                try {
                    store.markInstallerLaunched(info.versionName, environment.currentVersionCode)
                } catch (e: Exception) {
                    // 落盘失败不能把已发出的安装流程倒回；记录日志并继续清理待安装记录。
                    environment.log("记录安装器拉起标记失败", e)
                }
                dispatch(Event.InstallerLaunched(info))
            }

            InstallResult.PermissionRequired ->
                dispatch(Event.InstallerPermissionRequired(info))

            is InstallResult.Failed ->
                dispatch(Event.InstallerFailed(info, result.failure))
        }
    }

    /**
     * 强制缓存展示后后台校验：Release 被删除/元数据回滚时，服务端结果会清缓存并关闭弹窗
     * （0ea927d）；网络失败则保留缓存的强制提示（离线降级）。
     *
     * 仅允许在 reducer 内调用（已持有 transitionLock）。
     */
    private fun verifyCachedForcedInternal() {
        if (!store.autoCheckEnabled) return
        if (verifyCachedJob?.isActive == true) return
        val now = clock()
        if (now - lastForcedVerifyAtMillis < config.autoRetryIntervalMs) return
        lastForcedVerifyAtMillis = now
        val id = taskId
        verifyCachedJob = scope.launch {
            val result = source.fetchLatest(store.channel)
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

    /** 清理已安装/过期的 APK 缓存（5f598bb：安装后清理）；活跃下载（.part 或更高版本）保留。 */
    private fun cleanupOldDownloadCache() {
        val files = environment.workDir.listFiles() ?: return
        val now = clock()
        val prefix = config.sanitizedDownloadFilePrefix + "-"
        files.forEach { file ->
            val name = file.name
            val version = name
                .removePrefix(prefix)
                .removeSuffix(".segments")
                .removeSuffix(".part")
                .removeSuffix(".apk")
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
    private fun refreshRouteHealthFromStore() {
        _state.update { current -> current.copy(routeHealth = store.routeHealth()) }
    }

    /** 仅允许在 reducer 内调用（已持有 transitionLock）。 */
    private fun failDownloadInternal(info: UpdateInfo, failure: UpdateFailure) {
        if (failure == UpdateFailure.ReleaseUnavailable) {
            // Release/资产已下架（0ea927d + 5f598bb 重置节流）：清缓存与强制状态，弹可关闭的一次性失败提示，
            // 避免用同一缓存 URL 无限重试/重启后再次强制。
            store.clearCache()
            store.lastSuccessAtMillis = 0L
            store.lastAttemptAtMillis = 0L
            clearPendingInstall()
            scheduler.cancel()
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
            refreshRouteHealthFromStore()
            return
        }
        if (!isNewerVersion(info.versionName, environment.currentVersionName)) {
            // 已安装完成后的迟到失败（旧任务/旧回调）不应再打扰用户。
            cleanupStaleDownload(null)
            refreshRouteHealthFromStore()
            return
        }
        val forced = activeForced ||
            (_state.value.phase as? UpdatePhase.DownloadFailed)?.forced == true
        val failures = ++downloadFailureCount
        val escapeAllowed = forced && failures >= config.forcedEscapeFailures
        _state.update {
            it.copy(
                phase = UpdatePhase.DownloadFailed(
                    info = info,
                    failure = failure,
                    forced = forced,
                    escapeAllowed = escapeAllowed,
                ),
                forcedEscapeAllowed = escapeAllowed,
            )
        }
        refreshRouteHealthFromStore()
    }

    private fun clearPendingInstall() {
        store.downloadedVersion = null
        store.downloadedApkPath = null
        notifier.cancelDownloadComplete()
    }

    // ── 弹窗交互 ────────────────────────────────────────────────

    fun dismiss() {
        dispatch(Event.Dismiss)
    }

    private fun reduceDismiss() {
        when (val phase = _state.value.phase) {
            is UpdatePhase.Available -> {
                if (phase.forced) return
                store.dismissedVersion = phase.info.versionName
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.DownloadFailed -> {
                if (phase.forced && !phase.escapeAllowed) return
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            is UpdatePhase.NeedInstallPermission ->
                _state.update { it.copy(phase = UpdatePhase.Idle) }

            is UpdatePhase.InstallNotCompleted -> {
                // 用户已确认提示：清理标记，避免每次回前台重复弹出。
                store.installerLaunchedVersion = null
                store.installerLaunchedVersionCode = null
                _state.update { it.copy(phase = UpdatePhase.Idle) }
            }

            else -> Unit
        }
    }

    fun retry() {
        dispatch(Event.Retry)
    }

    private fun reduceRetry() {
        when (val phase = _state.value.phase) {
            is UpdatePhase.CheckFailed -> checkNowInternal()
            is UpdatePhase.DownloadFailed -> {
                if (phase.failure == UpdateFailure.ReleaseUnavailable) {
                    checkNowInternal()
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
                startDownloadInternal()
            }

            else -> Unit
        }
    }

    /**
     * 比对「拉起安装器时的 versionCode」与当前 versionCode，判定上次安装是否真正完成。
     *
     * Launched 只代表 Intent 已发出，无法区分「安装成功 / 用户取消 / 被 Play Protect 拦截」。
     * versionCode 变化视为安装成功（清理标记并记一次成功）；未变化则进入
     * [UpdatePhase.InstallNotCompleted]，让宿主 UI 能解释「为什么还是旧版本」。
     *
     * @return true 表示已展示 [UpdatePhase.InstallNotCompleted]（调用方不应再覆盖该状态）。
     */
    private fun reduceResolveInstallerOutcome(): Boolean {
        val launchedVersion = store.installerLaunchedVersion ?: return false
        val launchedCode = store.installerLaunchedVersionCode ?: return false
        if (environment.currentVersionCode != launchedCode) {
            store.installerLaunchedVersion = null
            store.installerLaunchedVersionCode = null
            store.lastSuccessAtMillis = clock()
            return false
        }
        val info = store.cachedInfo()?.takeIf { it.versionName == launchedVersion }
            ?: syntheticInfo(launchedVersion)
        _state.update { it.copy(phase = UpdatePhase.InstallNotCompleted(info)) }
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
        dispatch(Event.OnAppResumed)
    }

    private fun reduceAppResumed() {
        val phase = _state.value.phase
        if (phase is UpdatePhase.NeedInstallPermission && installer.canInstallPackages()) {
            scope.launch { installPendingIfAny() }
        }
        if (phase is UpdatePhase.Idle || phase is UpdatePhase.UpToDate) {
            scope.launch {
                if (!(dispatch(Event.ResolveInstallerOutcome) as Boolean)) {
                    installPendingIfAny()
                }
            }
        }
    }

    fun openInstallPermissionSettings() {
        runCatching { installer.openInstallPermissionSettings() }
    }
}
