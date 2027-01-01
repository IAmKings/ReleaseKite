package io.github.releasekite.core

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [UpdateManager] 状态机测试（迁移自 ZhiBox `AppUpdateManagerTest` 的 33 个用例）。
 *
 * **纯 JVM**：Robolectric/Context/`ApplicationProvider` 全部替换为 fake
 * [UpdateEnvironment] / [UpdateStore] / [UpdateDownloadScheduler] / [UpdateInstaller] /
 * [ApkValidator] / [UpdateNotifier]，配合 `kotlinx-coroutines-test` 的虚拟时钟。
 *
 * 覆盖重点（Leads 要求逐条确认）：
 * - 任务代际：`manualCheckCancelsInFlightAutoCheckAndUsesNewestResult`；
 * - 下载代际/迟到入队：`lateOldEnqueueResultCannotOverrideNewDownload`、
 *   `oldSuccessDuringNewEnqueueIsIgnored`、`oldCancelledWorkIdDoesNotCancelRetriedDownload`；
 * - 20s 启动看门狗：`waitingWorkStateTimesOutInsteadOfStickingAtZero`、
 *   `noWaitingCallbackStillTimesOutFromImmediateWatchdog`、`enqueueFailureDoesNotLeaveDialogStuck`、
 *   `earlyRunningAfterIdBindingCancelsWatchdog`；
 * - 历史 FAILED 静默：`historicalFailedWorkInfoAfterRestartDoesNotShowFailure`、
 *   `historicalFailedWorkInfoWithoutUpdateIsSilentlyIgnored`；
 * - 成功去重：`consumedSuccessResultIsNotInstalledTwice`、
 *   `duplicateSuccessKeepsPendingInstallAndPermissionState`、
 *   `staleWorkSuccessAfterAppAlreadyUpdatedDoesNotShowFailure`；
 * - forced 缓存：`cachedForcedUpdateOnLaunchIsNotDismissible`、
 *   `forcedCachedUpdateIsClearedWhenServerNoLongerOffersIt`、
 *   `forcedCachedUpdateStaysWhenVerificationFails`、`releaseUnavailableClearsForcedCacheAndIsNotForced`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testConfig = ReleaseKiteConfig(repository = "IAmKings/ZhiBox")

    // ── Fakes ────────────────────────────────────────────────────

    private class FakeStore(private val persistPause: Boolean = true) : UpdateStore {
        override var lastSuccessAtMillis: Long = 0L
        override var lastAttemptAtMillis: Long = 0L
        override var dismissedVersion: String? = null
        override var autoCheckEnabled: Boolean = true
        override var channel: UpdateChannel = UpdateChannel.STABLE
        override var installId: String = "test-install-id"
        var cached: UpdateInfo? = null
        override var cachedMetaKnown: Boolean = true
        override var cachedAtMillis: Long = 1_700_000_000_000L
        override fun cachedInfo(): UpdateInfo? = cached
        override fun saveCached(info: UpdateInfo) {
            cached = info
        }

        override fun clearCache() {
            cached = null
        }

        private var routes: Map<String, RouteHealth> = emptyMap()
        override fun routeHealth(): Map<String, RouteHealth> = routes
        override fun updateRouteHealth(health: Map<String, RouteHealth>) {
            routes = health
        }

        override var downloadedVersion: String? = null
        override var downloadedApkPath: String? = null
        override var installerLaunchedVersion: String? = null
        override var installerLaunchedVersionCode: Long? = null
        override var consumedWorkId: String? = null
        var paused: PausedDownload? = null
        override fun pausedDownload(): PausedDownload? = if (persistPause) paused else null
        override fun savePausedDownload(paused: PausedDownload?) {
            if (persistPause) this.paused = paused
        }
        var retry: DownloadRetryState? = null
        override fun downloadRetryState(): DownloadRetryState? = retry
        override fun saveDownloadRetryState(retry: DownloadRetryState?) {
            this.retry = retry
        }
        private var outcome: InstallOutcome? = null
        override fun pendingInstallOutcome(): InstallOutcome? = outcome
        override fun savePendingInstallOutcome(outcome: InstallOutcome?) {
            this.outcome = outcome
        }
    }

    private class FakeSource(
        private val results: MutableList<Result<UpdateInfo>> = mutableListOf(),
        private val delayMs: Long = 0L,
    ) : UpdateSource {
        var calls: Int = 0
        val channels: MutableList<UpdateChannel> = mutableListOf()
        override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
            calls++
            channels += channel
            // 先取结果再 delay：模拟“请求已发出、结果已确定但尚未返回”，
            // 这样被取消的旧任务不会吃掉下一次调用的返回值。
            val result = results.removeFirstOrNull()
                ?: Result.failure(UpdateException(UpdateFailure.Network))
            if (delayMs > 0) delay(delayMs)
            return result
        }
    }

    private class FakeScheduler : UpdateDownloadScheduler {
        var request: DownloadRequest? = null
        private val states = MutableSharedFlow<DownloadWorkState>(extraBufferCapacity = 64)
        var throwOnEnqueue: Boolean = false
        var nextWorkId: String = "work-1"
        var lastWorkId: String? = null
        var enqueueGates: MutableList<CompletableDeferred<Unit>> = mutableListOf()
        var runStateAfterId: DownloadWorkState? = null
        var beforeBindingGate: CompletableDeferred<Unit>? = null
        val submittedWorkIds = mutableListOf<String>()
        val delayedRequests = mutableListOf<Pair<DownloadRequest, Long>>()
        var onEnqueueDelayed: ((DownloadRequest, Long) -> Unit)? = null
        var existingWorkState: DownloadWorkState? = null
        var onAfterRequestId: ((String) -> Unit)? = null
        override suspend fun currentWorkState(): DownloadWorkState? = existingWorkState
        override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) {
            val id = nextWorkId
            val gate = beforeBindingGate
            beforeBindingGate = null
            gate?.await()
            if (throwOnEnqueue) throw IllegalStateException("WorkManager unavailable")
            this.request = request
            lastWorkId = id
            onRequestId(id)
            onAfterRequestId?.invoke(id)
            submittedWorkIds.add(id)
            runStateAfterId?.let { states.tryEmit(it) }
            enqueueGates.removeFirstOrNull()?.await()
        }

        override suspend fun enqueueDelayed(
            request: DownloadRequest,
            delayMillis: Long,
            onRequestId: (String) -> Unit,
        ) {
            delayedRequests += request to delayMillis
            onEnqueueDelayed?.invoke(request, delayMillis)
            if (delayMillis > 0L) delay(delayMillis)
            enqueue(request, onRequestId)
        }

        /** 模拟 observe() 前 N 次抛异常（深审 P1 管道恢复用例）。 */
        var observeFailuresRemaining: Int = 0
        var observeCalls: Int = 0

        override fun observe(): Flow<DownloadWorkState> {
            observeCalls++
            if (observeFailuresRemaining > 0) {
                observeFailuresRemaining--
                return flow { throw IllegalStateException("observe unavailable") }
            }
            return states
        }

        var cancelCalls: Int = 0
        var cancelledWorkIds: MutableList<String?> = mutableListOf()
        override fun cancel(workId: String?) {
            cancelCalls++
            cancelledWorkIds.add(workId)
        }

        fun emit(work: DownloadWorkState) {
            check(states.tryEmit(work)) { "work state buffer full" }
        }
    }

    private class FakeValidator(private val failure: UpdateFailure? = null) : ApkValidator {
        override fun validate(apk: File): UpdateFailure? = failure
    }

    private class FakeInstaller(
        var result: InstallResult = InstallResult.Launched,
        var canInstall: Boolean = true,
    ) : UpdateInstaller {
        var installed: File? = null
        var installCalls: Int = 0
        var permissionSettingsOpened: Boolean = false
        var installedVersionName: String? = null
        override fun canInstallPackages(): Boolean = canInstall
        override suspend fun install(apk: File): InstallResult {
            installCalls++
            installed = apk
            return result
        }

        override suspend fun install(apk: File, versionName: String): InstallResult {
            installedVersionName = versionName
            return install(apk)
        }

        override fun openInstallPermissionSettings() {
            permissionSettingsOpened = true
        }
    }

    private class GatedInstaller(
        private val result: InstallResult = InstallResult.Launched,
    ) : UpdateInstaller {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile
        var installCalls: Int = 0
        override fun canInstallPackages(): Boolean = true
        override suspend fun install(apk: File): InstallResult {
            installCalls++
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            return result
        }
        override fun openInstallPermissionSettings() = Unit
    }

    private class FakeNotifier : UpdateNotifier {
        var prepareCalls: Int = 0
        var notifyCompleteCalls: Int = 0
        var cancelCompleteCalls: Int = 0
        var cancelAvailableCalls: Int = 0
        var pausedNotifications: MutableList<Triple<UpdateInfo, Long, Long>> = mutableListOf()
        var cancelPausedCalls: Int = 0
        override fun prepare() {
            prepareCalls++
        }

        override fun notifyDownloadComplete(info: UpdateInfo) {
            notifyCompleteCalls++
        }

        override fun cancelDownloadComplete() {
            cancelCompleteCalls++
        }

        override fun cancelUpdateAvailable() {
            cancelAvailableCalls++
        }

        override fun notifyDownloadPaused(info: UpdateInfo, downloadedBytes: Long, totalBytes: Long) {
            pausedNotifications += Triple(info, downloadedBytes, totalBytes)
        }

        override fun cancelDownloadPaused() {
            cancelPausedCalls++
        }
    }

    private class FakeEnvironment(
        override val workDir: File,
        override var currentVersionName: String = "0.1.6",
        override var currentVersionCode: Long = 1L,
        override var isAppForeground: Boolean = true,
    ) : UpdateEnvironment {
        val logs: MutableList<String> = mutableListOf()
        override fun log(message: String, error: Throwable?) {
            logs += message
        }
    }

    // ── Fixtures ─────────────────────────────────────────────────

    private fun info(
        version: String,
        rolloutPercent: Int = 100,
        minSupportedVersion: String? = null,
    ) = UpdateInfo(
        versionName = version,
        tagName = "v$version",
        title = "ZhiBox v$version",
        notes = "更新内容",
        publishedAt = "2026-10-27T00:00:00Z",
        htmlUrl = "https://github.com/IAmKings/ZhiBox/releases",
        apkUrl = "https://github.com/IAmKings/ZhiBox/releases/download/v$version/x-release-signed.apk",
        apkSizeBytes = 16,
        sha256 = "e".repeat(64),
        sha256Url = null,
        rolloutPercent = rolloutPercent,
        minSupportedVersion = minSupportedVersion,
    )

    private fun writeApk(dir: File, name: String = "releasekite-0.1.7.apk"): File =
        File(dir, name).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(16))
        }

    private fun manager(
        scope: CoroutineScope,
        store: UpdateStore = FakeStore(),
        source: UpdateSource = FakeSource(),
        scheduler: FakeScheduler = FakeScheduler(),
        validator: ApkValidator = FakeValidator(),
        installer: UpdateInstaller = FakeInstaller(),
        notifier: UpdateNotifier = FakeNotifier(),
        now: Long = 1_700_000_000_000L,
        currentVersionName: String = "0.1.6",
        workDir: File = tempFolder.newFolder(),
        foreground: Boolean = true,
        config: ReleaseKiteConfig = testConfig,
        environment: FakeEnvironment? = null,
        clock: (() -> Long)? = null,
        retryJitter: () -> Double = { 0.0 },
    ): UpdateManager = UpdateManager(
        config = config,
        environment = environment ?: FakeEnvironment(
            workDir = workDir,
            currentVersionName = currentVersionName,
            isAppForeground = foreground,
        ),
        source = source,
        scheduler = scheduler,
        installer = installer,
        validator = validator,
        store = store,
        notifier = notifier,
        scope = scope,
        clock = clock ?: { now },
        retryJitter = retryJitter,
    )

    private fun testScope(scope: kotlinx.coroutines.test.TestScope): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler))

    private fun retryState(
        target: UpdateInfo = info("0.1.7"),
        channel: UpdateChannel = UpdateChannel.STABLE,
        retryNumber: Int = 1,
        nextRetryAtMillis: Long = 1_700_000_030_000L,
        updatedAtMillis: Long = 1_700_000_000_000L,
    ) = DownloadRetryState(
        info = target,
        channel = channel,
        autoRetryNumber = retryNumber,
        nextRetryAtMillis = nextRetryAtMillis,
        updatedAtMillis = updatedAtMillis,
    )

    private fun DownloadRetryState.withoutWorkId(): DownloadRetryState = copy(workId = null)

    // ── 检查节流/展示 ────────────────────────────────────────────

    @Test
    fun autoCheckSkippedWithin24h() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore().apply { lastSuccessAtMillis = now - 1_000L }
        val source = FakeSource()
        val manager = manager(scope = testScope(this), store = store, source = source, now = now)
        manager.onAppEntered()
        advanceUntilIdle()
        assertEquals(0, source.calls)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun autoCheckFindsNewVersionAndShowsDialogState() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore()
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(scope = testScope(this), store = store, source = source, now = now)
        manager.onAppEntered()
        advanceUntilIdle()
        assertEquals(1, source.calls)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertEquals(UpdateTrigger.AUTO, phase.trigger)
        assertEquals("0.1.7", phase.info.versionName)
        assertEquals(now, store.lastSuccessAtMillis)
    }

    @Test
    fun manualCheckCancelsInFlightAutoCheckAndUsesNewestResult() = runTest {
        val source = FakeSource(
            results = mutableListOf(
                Result.success(info("0.1.7")),
                Result.success(info("0.1.8")),
            ),
            delayMs = 1_000L,
        )
        val manager = manager(scope = testScope(this), source = source)
        manager.onAppEntered()
        runCurrent() // 自动检查已发起并挂在 delay 上
        assertEquals(1, source.calls)

        manager.checkNow() // 取消旧任务 + 代际 +1
        advanceUntilIdle()

        assertEquals(2, source.calls)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertEquals(UpdateTrigger.MANUAL, phase.trigger)
        assertEquals("0.1.8", phase.info.versionName)
    }

    @Test
    fun manualCheckUpToDateStaysInline() = runTest {
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.6")))),
        )
        manager.checkNow()
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.UpToDate
        assertEquals(UpdateTrigger.MANUAL, phase.trigger)
    }

    @Test
    fun cachedUpdateShowsWithoutNetwork() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore().apply {
            lastSuccessAtMillis = now
            cached = info("0.1.7")
        }
        val source = FakeSource()
        val manager = manager(scope = testScope(this), store = store, source = source, now = now)
        manager.onAppEntered()
        advanceUntilIdle()
        assertEquals(0, source.calls)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertEquals("0.1.7", phase.info.versionName)
    }

    @Test
    fun forcedUpdateBypassesRolloutAndDismiss() = runTest {
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(
                mutableListOf(
                    Result.success(
                        info("0.1.7", rolloutPercent = 0, minSupportedVersion = "0.1.7"),
                    ),
                ),
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertTrue(phase.forced)
        manager.dismiss()
        advanceUntilIdle()
        // 强制更新不可取消
        assertTrue(manager.state.value.phase is UpdatePhase.Available)
    }

    @Test
    fun rolloutNotEligibleShowsPending() = runTest {
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7", rolloutPercent = 0)))),
        )
        manager.checkNow()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.RolloutPending)
    }

    @Test
    fun dismissRecordsVersionAndSuppressesAutoPrompt() = runTest {
        val store = FakeStore()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
        )
        manager.onAppEntered()
        advanceUntilIdle()
        manager.dismiss()
        advanceUntilIdle()
        assertEquals("0.1.7", store.dismissedVersion)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)

        // 新进程再进入：缓存更新但已被取消 → 不再自动弹窗、也不请求网络。
        val source2 = FakeSource()
        val manager2 = manager(scope = testScope(this), store = store, source = source2)
        manager2.onAppEntered()
        advanceUntilIdle()
        assertEquals(0, source2.calls)
        assertTrue(manager2.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun cachedForcedUpdateOnLaunchIsNotDismissible() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val manager = manager(scope = testScope(this), store = store)
        manager.onAppEntered()
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertTrue("冷启动缓存也必须保留 forced", phase.forced)
        manager.dismiss()
        advanceUntilIdle()
        assertTrue("强制更新不可取消", manager.state.value.phase is UpdatePhase.Available)
    }

    @Test
    fun forcedCachedUpdateIsClearedWhenServerNoLongerOffersIt() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        // 服务端最新就是当前版本（force Release 已删除/回滚）
        val source = FakeSource(mutableListOf(Result.success(info("0.1.6"))))
        val manager = manager(scope = testScope(this), source = source, store = store)
        manager.onAppEntered()
        advanceUntilIdle()

        assertTrue(
            "服务端无更新后应回到最新态：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.UpToDate,
        )
        assertNull("失效的强制缓存应被清理", store.cachedInfo())
        assertEquals(1, source.calls)
    }

    @Test
    fun forcedCachedUpdateStaysWhenVerificationFails() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val source = FakeSource(
            mutableListOf(Result.failure(UpdateException(UpdateFailure.Network))),
        )
        val manager = manager(scope = testScope(this), source = source, store = store)
        manager.onAppEntered()
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.Available
        assertTrue("离线时应保留缓存强制", phase.forced)
        assertNotNull(store.cachedInfo())
    }

    @Test
    fun historicalFailedWorkInfoAfterRestartDoesNotShowFailure() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val scheduler = FakeScheduler()
        val manager = manager(scope = testScope(this), store = store, scheduler = scheduler)
        manager.onAppEntered()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Available)

        // 模拟重启后后台调度回放上一会话的 FAILED：不能覆盖成「更新失败」。
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
            ),
        )
        advanceUntilIdle()

        val phase = manager.state.value.phase
        assertTrue("历史 FAILED 不应弹更新失败：$phase", phase is UpdatePhase.Available)
        assertTrue((phase as UpdatePhase.Available).forced)
        assertTrue(scheduler.cancelCalls >= 1)
    }

    @Test
    fun historicalFailedWorkInfoWithoutUpdateIsSilentlyIgnored() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(scope = testScope(this), scheduler = scheduler)
        advanceUntilIdle()
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
            ),
        )
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertTrue(scheduler.cancelCalls >= 1)
    }

    // ── 下载/校验/安装编排 ──────────────────────────────────────

    @Test
    fun downloadWorkSuccessVerifiesAndLaunchesInstaller() = runTest {
        val installer = FakeInstaller()
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val workDir = tempFolder.newFolder()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            installer = installer,
            notifier = notifier,
            workDir = workDir,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertEquals("0.1.7", scheduler.request?.info?.versionName)
        // 下载请求必须自带仓库/前缀等配置（Worker 进程内无法读宿主配置）。
        assertEquals("IAmKings/ZhiBox", scheduler.request?.repository)
        assertEquals("releasekite", scheduler.request?.filePrefix)
        assertEquals("ReleaseKite", scheduler.request?.userAgent)
        assertEquals(1, notifier.prepareCalls)

        val apk = writeApk(workDir, "zhibox-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()

        assertTrue(installer.installed != null)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun downloadWorkFailureBecomesDownloadFailed() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.ChecksumMismatch,
            ),
        )
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.ChecksumMismatch, phase.failure)
    }

    @Test
    fun downloadRequestCarriesNetworkPolicyAndCustomHostAllowlist() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            config = ReleaseKiteConfig(
                repository = "IAmKings/ZhiBox",
                downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY,
                downloadHostAllowlist = setOf("Files.Example.COM"),
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        assertEquals(DownloadNetworkPolicy.UNMETERED_ONLY, scheduler.request?.networkPolicy)
        assertEquals(setOf("files.example.com"), scheduler.request?.downloadHostAllowlist)
    }

    @Test
    fun networkPolicyBlockedFailureIsMarkedAndDoesNotCountTowardForcedEscape() = runTest {
        val scheduler = FakeScheduler()
        val store = FakeStore().apply { cached = info("0.1.7", minSupportedVersion = "0.1.7") }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7", minSupportedVersion = "0.1.7")))),
            scheduler = scheduler,
            config = testConfig.copy(forcedEscapeFailures = 1),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                networkPolicyBlocked = true,
            ),
        )
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue("应透传网络策略拦截标记", phase.networkPolicyBlocked)
        assertTrue("强制更新仍应保持 forced", phase.forced)
        assertFalse("策略拦截不是下载失败，不应计入逃生失败次数", phase.escapeAllowed)
    }

    @Test
    fun downloadTerminalStateRefreshesRouteHealthFromStore() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val now = 1_700_000_000_000L
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
            now = now,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        // 冷启动快照为空：后台 Worker 还没写回任何线路健康。
        assertEquals(emptyMap<String, RouteHealth>(), manager.state.value.routeHealth)

        manager.startDownload()
        runCurrent()
        // Worker 在别的进程写 store，state 不会自动跟随；下载终态必须重新同步（#1）。
        val recorded = RouteHealth(
            id = UpdateRouteSelector.DIRECT_ID,
            lastFailureAt = now,
            consecutiveFailures = 2,
            cooldownUntil = now + UpdateRouteSelector.COOLDOWN_MS,
        )
        store.updateRouteHealth(mapOf(UpdateRouteSelector.DIRECT_ID to recorded))
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
            ),
        )
        advanceUntilIdle()

        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertEquals(recorded, manager.state.value.routeHealth[UpdateRouteSelector.DIRECT_ID])
    }

    @Test
    fun apkValidatorFailureBlocksInstaller() = runTest {
        val installer = FakeInstaller()
        val scheduler = FakeScheduler()
        val workDir = tempFolder.newFolder()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            validator = FakeValidator(UpdateFailure.ApkInvalid),
            installer = installer,
            workDir = workDir,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        val apk = writeApk(workDir, "zhibox-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()

        assertNull(installer.installed)
        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.ApkInvalid, phase.failure)
    }

    @Test
    fun pendingInstallResumesWhenAppReturnsToForeground() = runTest {
        val installer = FakeInstaller()
        val store = FakeStore()
        val apk = writeApk(tempFolder.newFolder(), "pending-0.1.7.apk")
        store.downloadedVersion = "0.1.7"
        store.downloadedApkPath = apk.absolutePath
        val manager = manager(scope = testScope(this), store = store, installer = installer)
        manager.onAppResumed()
        advanceUntilIdle()
        assertTrue(installer.installed != null)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun concurrentVerifyCheckResultCannotOverwriteStartedDownload() = runBlocking {
        val store = FakeStore().apply { cached = info("0.1.7", minSupportedVersion = "0.1.7") }
        val verifyStarted = CompletableDeferred<Unit>()
        val releaseVerify = CompletableDeferred<Unit>()
        val source = object : UpdateSource {
            var calls = 0
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
                calls++
                verifyStarted.complete(Unit)
                releaseVerify.await()
                return Result.success(info("0.1.6"))
            }
        }
        val scheduler = FakeScheduler()
        val installer = FakeInstaller()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = source,
                scheduler = scheduler,
                installer = installer,
            )
            manager.onAppEntered()
            withTimeout(5_000L) { verifyStarted.await() }
            assertTrue(manager.state.value.phase is UpdatePhase.Available)

            manager.startDownload()
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            // 强制缓存后台校验在途时并发回到前台、并再次尝试入队：都不得覆盖下载态或重复入队。
            val threads = (1..8).map {
                Thread {
                    manager.onAppResumed()
                    manager.startDownload()
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            releaseVerify.complete(Unit)
            delay(100)

            val phase = manager.state.value.phase
            assertTrue("校验结果不得覆盖下载态：$phase", phase is UpdatePhase.Downloading)
            assertEquals("并发 startDownload 只能入队一次", 1, scheduler.submittedWorkIds.size)
            assertEquals("下载中 onAppResumed 不得拉起安装器", 0, installer.installCalls)
        } finally {
            releaseVerify.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun concurrentResumeDuringVerificationDoesNotDuplicateInstall() = runBlocking {
        val store = FakeStore()
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val scheduler = FakeScheduler()
        val validateStarted = CountDownLatch(1)
        val releaseValidate = CountDownLatch(1)
        val validator = object : ApkValidator {
            override fun validate(apk: File): UpdateFailure? {
                validateStarted.countDown()
                releaseValidate.await(5, TimeUnit.SECONDS)
                return null
            }
        }
        val installer = FakeInstaller()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = source,
                scheduler = scheduler,
                validator = validator,
                installer = installer,
            )
            manager.checkNow()
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(5)
            }
            manager.startDownload()
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
            scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING))
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Downloading) delay(5)
            }
            scheduler.emit(
                DownloadWorkState(
                    workId = "work-1",
                    status = DownloadWorkState.Status.SUCCEEDED,
                    apkPath = apk.absolutePath,
                    info = info("0.1.7"),
                ),
            )
            assertTrue("校验应开始", validateStarted.await(5, TimeUnit.SECONDS))

            // 校验在途（phase=Verifying）时并发 onAppResumed：不得重复拉起安装器。
            val threads = (1..8).map { Thread { manager.onAppResumed() } }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            releaseValidate.countDown()
            withTimeout(5_000L) {
                while (installer.installCalls == 0 || manager.state.value.phase !is UpdatePhase.Idle) delay(5)
            }
            delay(50)
            assertEquals("并发 onAppResumed 只能拉起一次安装器", 1, installer.installCalls)
            assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        } finally {
            releaseValidate.countDown()
            scope.cancel()
        }
    }

    @Test
    fun immediateCheckNowUsesPersistedBetaChannelBeforeInitEventRuns() = runTest {
        val store = FakeStore().apply { channel = UpdateChannel.BETA }
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(scope = testScope(this), store = store, source = source)

        // 构造器中的 Init 事件尚未在 StandardTestDispatcher 上运行，立即检查仍应使用持久化 BETA 通道。
        manager.checkNow()
        advanceUntilIdle()

        assertEquals(listOf(UpdateChannel.BETA), source.channels)
    }

    @Test
    fun lateSuccessFromRetiredFailedWorkIsIgnored() = runTest {
        val store = FakeStore()
        val installer = FakeInstaller()
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            installer = installer,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = info("0.1.7"),
            ),
        )
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)

        // 0.5.1：失败过的 workId 已退休，之后迟到的 SUCCEEDED 不得重新进入校验/安装。
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
                info = info("0.1.7"),
            ),
        )
        advanceUntilIdle()
        assertEquals("迟到成功不得触发安装", 0, installer.installCalls)
        assertTrue("状态应保持 DownloadFailed", manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull(store.downloadedVersion)
        assertNull(store.downloadedApkPath)
        assertNull(store.consumedWorkId)
    }

    @Test
    fun channelSwitchDuringVerificationDropsLateSuccess() = runBlocking {
        val store = FakeStore()
        val installer = FakeInstaller()
        val scheduler = FakeScheduler()
        val validationStarted = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)
        val validator = object : ApkValidator {
            override fun validate(apk: File): UpdateFailure? {
                validationStarted.countDown()
                releaseValidation.await(5, TimeUnit.SECONDS)
                return null
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
                scheduler = scheduler,
                validator = validator,
                installer = installer,
            )
            manager.checkNow()
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(5)
            }
            manager.startDownload()
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
            scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING))
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Downloading) delay(5)
            }
            scheduler.emit(
                DownloadWorkState(
                    workId = "work-1",
                    status = DownloadWorkState.Status.SUCCEEDED,
                    apkPath = apk.absolutePath,
                    info = info("0.1.7"),
                ),
            )
            assertTrue("校验应开始", validationStarted.await(5, TimeUnit.SECONDS))
            assertTrue(manager.state.value.phase is UpdatePhase.Verifying)

            // 校验在途时切换通道：旧交付窗口失效，迟到的校验成功不得落库/安装。
            manager.setChannel(UpdateChannel.BETA)
            assertTrue(manager.state.value.phase is UpdatePhase.Idle)
            releaseValidation.countDown()
            delay(200)

            assertEquals("旧通道校验结果不得启动安装器", 0, installer.installCalls)
            assertNull("旧通道校验结果不得写入 pending", store.downloadedVersion)
            assertNull(store.downloadedApkPath)
            assertNull(store.consumedWorkId)
            assertTrue("状态应保持切换后的 Idle", manager.state.value.phase is UpdatePhase.Idle)
        } finally {
            releaseValidation.countDown()
            scope.cancel()
        }
    }

    @Test
    fun channelSwitchDuringPendingInstallValidationDropsStaleInstall() = runBlocking {
        val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
        val store = FakeStore().apply {
            cached = info("0.1.7")
            downloadedVersion = "0.1.7"
            downloadedApkPath = apk.absolutePath
        }
        val installer = FakeInstaller()
        val validationStarted = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)
        val validator = object : ApkValidator {
            override fun validate(apk: File): UpdateFailure? {
                validationStarted.countDown()
                releaseValidation.await(5, TimeUnit.SECONDS)
                return null
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = FakeSource(),
                validator = validator,
                installer = installer,
            )
            manager.onAppResumed()
            assertTrue("待安装恢复校验应开始", validationStarted.await(5, TimeUnit.SECONDS))
            assertTrue(manager.state.value.phase is UpdatePhase.Verifying)

            manager.setChannel(UpdateChannel.BETA)
            assertTrue(manager.state.value.phase is UpdatePhase.Idle)
            releaseValidation.countDown()
            delay(200)

            assertEquals("旧通道待安装恢复不得启动安装器", 0, installer.installCalls)
            assertNull(store.installerLaunchedVersion)
            assertNull(store.installerLaunchedVersionCode)
        } finally {
            releaseValidation.countDown()
            scope.cancel()
        }
    }

    @Test
    fun channelSwitchDuringInstallerLaunchDropsLateLaunchedMarkerAndState() = runBlocking {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val installer = GatedInstaller(InstallResult.Launched)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
                scheduler = scheduler,
                installer = installer,
            )
            manager.checkNow()
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(5)
            }
            manager.startDownload()
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
            scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING))
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Downloading) delay(5)
            }
            scheduler.emit(
                DownloadWorkState(
                    workId = "work-1",
                    status = DownloadWorkState.Status.SUCCEEDED,
                    apkPath = apk.absolutePath,
                    info = info("0.1.7"),
                ),
            )
            assertTrue("安装器应被拉起", installer.started.await(5, TimeUnit.SECONDS))
            manager.setChannel(UpdateChannel.BETA)
            assertTrue(manager.state.value.phase is UpdatePhase.Idle)
            installer.release.countDown()
            delay(200)

            assertEquals("安装器在切通道前已启动", 1, installer.installCalls)
            assertNull("迟到 Launched 不得持久化安装器标记", store.installerLaunchedVersion)
            assertNull(store.installerLaunchedVersionCode)
            assertTrue("迟到 Launched 不得覆盖切换后的 Idle", manager.state.value.phase is UpdatePhase.Idle)
        } finally {
            installer.release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun channelSwitchDuringInstallerFailureDoesNotOverwriteNewState() = runBlocking {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val installer = GatedInstaller(InstallResult.Failed(UpdateFailure.InstallFailed))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                store = store,
                source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
                scheduler = scheduler,
                installer = installer,
            )
            manager.checkNow()
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(5)
            }
            manager.startDownload()
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
            scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING))
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Downloading) delay(5)
            }
            scheduler.emit(
                DownloadWorkState(
                    workId = "work-1",
                    status = DownloadWorkState.Status.SUCCEEDED,
                    apkPath = apk.absolutePath,
                    info = info("0.1.7"),
                ),
            )
            assertTrue("安装器应被拉起", installer.started.await(5, TimeUnit.SECONDS))
            manager.setChannel(UpdateChannel.BETA)
            installer.release.countDown()
            delay(200)

            assertTrue(
                "迟到 InstallerFailed 不得覆盖切换后的 Idle：${manager.state.value.phase}",
                manager.state.value.phase is UpdatePhase.Idle,
            )
        } finally {
            installer.release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun runningWorkStateCarriesDownloadSpeedAndEta() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 1_024L,
                totalBytes = 4_096L,
                bytesPerSecond = 2_048L,
                etaSeconds = 2L,
            ),
        )
        runCurrent()
        val phase = manager.state.value.phase as UpdatePhase.Downloading
        assertEquals(1_024L, phase.downloadedBytes)
        assertEquals(4_096L, phase.totalBytes)
        assertEquals(2_048L, phase.bytesPerSecond)
        assertEquals(2L, phase.etaSeconds)
    }

    @Test
    fun concurrentStartDownloadCallsOnlyEnqueueOnce() = runBlocking {
        val scheduler = FakeScheduler()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val manager = manager(
                scope = scope,
                source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
                scheduler = scheduler,
            )
            manager.onAppEntered()
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(5)
            }
            val threads = (1..8).map { Thread { manager.startDownload() } }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            withTimeout(5_000L) {
                while (scheduler.submittedWorkIds.isEmpty()) delay(5)
            }
            delay(50)
            assertEquals("并发 startDownload 只能入队一次", 1, scheduler.submittedWorkIds.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startDownloadClearsInstallerLaunchedMarkers() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        store.installerLaunchedVersion = "0.1.7"
        store.installerLaunchedVersionCode = 1L
        manager.startDownload()
        runCurrent()

        assertNull(store.installerLaunchedVersion)
        assertNull(store.installerLaunchedVersionCode)
    }

    @Test
    fun installerLaunchRecordsVersionCodeAndResumeShowsNotCompleted() = runTest {
        val installer = FakeInstaller()
        val store = FakeStore().apply { cached = info("0.1.7") }
        val apk = writeApk(tempFolder.newFolder(), "pending-0.1.7.apk")
        store.downloadedVersion = "0.1.7"
        store.downloadedApkPath = apk.absolutePath
        val manager = manager(scope = testScope(this), store = store, installer = installer)

        manager.onAppResumed()
        advanceUntilIdle()
        assertEquals("0.1.7", installer.installedVersionName)
        assertEquals("0.1.7", store.installerLaunchedVersion)
        assertEquals(1L, store.installerLaunchedVersionCode)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)

        // 用户取消安装或被 Play Protect 拦截：versionCode 未变化，再次回前台必须提示。
        manager.onAppResumed()
        advanceUntilIdle()
        val phase = manager.state.value.phase
        assertTrue("应为 InstallNotCompleted，实际 $phase", phase is UpdatePhase.InstallNotCompleted)
        assertEquals("0.1.7", (phase as UpdatePhase.InstallNotCompleted).info.versionName)

        manager.dismiss()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull(store.installerLaunchedVersion)
        assertNull(store.installerLaunchedVersionCode)
    }

    @Test
    fun resumeAfterVersionCodeBumpClearsInstallerMarkers() = runTest {
        val store = FakeStore().apply {
            installerLaunchedVersion = "0.1.7"
            installerLaunchedVersionCode = 1L
        }
        val environment = FakeEnvironment(
            workDir = tempFolder.newFolder(),
            currentVersionCode = 2L,
        )
        val manager = manager(
            scope = testScope(this),
            store = store,
            environment = environment,
        )

        manager.onAppResumed()
        advanceUntilIdle()

        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull(store.installerLaunchedVersion)
        assertNull(store.installerLaunchedVersionCode)
        assertEquals(1_700_000_000_000L, store.lastSuccessAtMillis)
    }

    @Test
    fun coldStartShowsInstallNotCompletedWhenVersionCodeUnchanged() = runTest {
        val store = FakeStore().apply {
            cached = info("0.1.7")
            installerLaunchedVersion = "0.1.7"
            installerLaunchedVersionCode = 1L
        }
        val manager = manager(scope = testScope(this), store = store)

        manager.onAppEntered()
        advanceUntilIdle()

        val phase = manager.state.value.phase
        assertTrue("应为 InstallNotCompleted，实际 $phase", phase is UpdatePhase.InstallNotCompleted)
        assertEquals("0.1.7", (phase as UpdatePhase.InstallNotCompleted).info.versionName)
    }

    @Test
    fun backgroundDownloadSendsNotificationAndSkipsInstaller() = runTest {
        // 额外用例：后台完成（isAppForeground=false）必须发通知、不拉起安装器。
        val installer = FakeInstaller()
        val notifier = FakeNotifier()
        val scheduler = FakeScheduler()
        val workDir = tempFolder.newFolder()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            installer = installer,
            notifier = notifier,
            workDir = workDir,
            foreground = false,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        val apk = writeApk(workDir, "zhibox-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()

        assertNull(installer.installed)
        assertEquals(1, notifier.notifyCompleteCalls)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun staleWorkSuccessAfterAppAlreadyUpdatedDoesNotShowFailure() = runTest {
        val store = FakeStore().apply { saveCached(info("0.1.7")) }
        val installer = FakeInstaller()
        val scheduler = FakeScheduler()
        val workDir = tempFolder.newFolder()
        val apk = writeApk(workDir, "stale-0.1.7.apk")
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            installer = installer,
            // 模拟自更新已完成：当前进程已经是 0.1.7，而后台调度里还有旧的 SUCCEEDED。
            currentVersionName = "0.1.7",
            workDir = workDir,
        )
        advanceUntilIdle()
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()

        assertNull("已安装完成不应再拉起安装器", installer.installed)
        assertTrue(
            "已安装完成不应弹更新失败：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Idle,
        )
        assertFalse("残留下载文件应被清理", apk.exists())
        assertTrue("应取消旧后台任务", scheduler.cancelCalls >= 1)
    }

    @Test
    fun staleWorkSuccessEvenIfInstallersWereIdleIsSilent() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            currentVersionName = "0.1.7",
        )
        advanceUntilIdle()
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = null,
            ),
        )
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertTrue(scheduler.cancelCalls >= 1)
    }

    @Test
    fun releaseUnavailableClearsForcedCacheAndIsNotForced() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val scheduler = FakeScheduler()
        // verify 返回同一强制目标，让弹窗保持在 Available(forced)
        val source = FakeSource(
            mutableListOf(Result.success(info("0.1.7", minSupportedVersion = "0.1.7"))),
        )
        val manager = manager(
            scope = testScope(this),
            source = source,
            store = store,
            scheduler = scheduler,
        )
        manager.onAppEntered()
        advanceUntilIdle()
        assertTrue((manager.state.value.phase as UpdatePhase.Available).forced)

        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.ReleaseUnavailable,
            ),
        )
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.ReleaseUnavailable, phase.failure)
        assertFalse("版本已下架后不应继续强制", phase.forced)
        assertNull("版本已下架应清缓存", store.cachedInfo())
    }

    @Test
    fun startupCleanupRemovesOldApksButKeepsNewerAndPartial() = runTest {
        val dir = tempFolder.newFolder("updates")
        val old = File(dir, "releasekite-0.1.5.apk").apply { writeBytes(ByteArray(4)) }
        val newer = File(dir, "releasekite-0.1.7.apk").apply { writeBytes(ByteArray(4)) }
        val part = File(dir, "releasekite-0.1.7.apk.part").apply { writeBytes(ByteArray(4)) }

        val manager = manager(
            scope = testScope(this),
            currentVersionName = "0.1.6",
            workDir = dir,
        )
        manager.onAppEntered()
        advanceUntilIdle()

        assertFalse("已安装旧版本 APK 应清理：${old.name}", old.exists())
        assertTrue("更高版本应保留", newer.exists())
        assertTrue("下载中的 .part 应保留", part.exists())
    }

    // ── 看门狗 / 代际 / 任务归属 ────────────────────────────────

    @Test
    fun waitingWorkStateTimesOutInsteadOfStickingAtZero() = runTest {
        val scheduler = FakeScheduler()
        val source = FakeSource(
            mutableListOf(Result.success(info("0.1.7", minSupportedVersion = "0.1.7"))),
        )
        val manager = manager(
            scope = testScope(this),
            source = source,
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.emit(DownloadWorkState(status = DownloadWorkState.Status.WAITING))
        runCurrent()
        advanceTimeBy(20_001)
        runCurrent()

        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.Timeout, phase.failure)
        assertTrue("卡在 WAITING 应取消任务", scheduler.cancelCalls >= 1)
    }

    @Test
    fun enqueueFailureDoesNotLeaveDialogStuck() = runTest {
        val scheduler = FakeScheduler().apply { throwOnEnqueue = true }
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
    }

    @Test
    fun noWaitingCallbackStillTimesOutFromImmediateWatchdog() = runTest {
        val scheduler = FakeScheduler()
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        // 不发送 WAITING，只让启动看门狗到期
        advanceTimeBy(20_001)
        runCurrent()

        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.Timeout, phase.failure)
        assertTrue("应取消当前任务", scheduler.cancelCalls >= 1)
    }

    @Test
    fun oldCancelledWorkIdDoesNotCancelRetriedDownload() = runTest {
        val scheduler = FakeScheduler().apply { nextWorkId = "work-new" }
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertEquals("work-new", scheduler.lastWorkId)

        scheduler.emit(
            DownloadWorkState(
                workId = "work-old",
                status = DownloadWorkState.Status.CANCELLED,
                failure = UpdateFailure.Cancelled,
            ),
        )
        runCurrent()
        assertTrue(
            "旧任务取消回调不能终止新下载：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Downloading,
        )

        scheduler.emit(
            DownloadWorkState(
                workId = "work-new",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
            ),
        )
        runCurrent()
        assertEquals(
            UpdateFailure.Timeout,
            (manager.state.value.phase as UpdatePhase.DownloadFailed).failure,
        )
    }

    @Test
    fun coldStartDoesNotOverwriteRestoredDownloadingState() = runTest {
        val store = FakeStore().apply { cached = info("0.1.7") }
        val scheduler = FakeScheduler()
        val manager = manager(scope = testScope(this), store = store, scheduler = scheduler)
        advanceUntilIdle()
        scheduler.emit(
            DownloadWorkState(
                workId = "resumed-work",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 1024,
                totalBytes = 2048,
            ),
        )
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)

        manager.onAppEntered()
        advanceUntilIdle()
        assertTrue(
            "冷启动检查不能覆盖恢复中的下载：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Downloading,
        )
    }

    @Test
    fun consumedSuccessResultIsNotInstalledTwice() = runTest {
        val installer = FakeInstaller()
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "work-success" }
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            store = store,
            scheduler = scheduler,
            installer = installer,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                workId = "work-success",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()
        assertEquals(1, installer.installCalls)
        assertEquals("work-success", store.consumedWorkId)

        // 模拟重启后后台调度再次回放同一 SUCCEEDED
        scheduler.emit(
            DownloadWorkState(
                workId = "work-success",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()
        assertEquals("同一任务只能安装一次", 1, installer.installCalls)
    }

    @Test
    fun coldStartDoesNotOverwriteRestoredInstallPermissionState() = runTest {
        val dir = tempFolder.newFolder()
        val apk = writeApk(dir, "zhibox-0.1.7.apk")
        val store = FakeStore().apply {
            cached = info("0.1.7")
            downloadedVersion = "0.1.7"
            downloadedApkPath = apk.absolutePath
        }
        val installer = FakeInstaller(canInstall = false)
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(),
            store = store,
            installer = installer,
        )
        manager.onAppEntered()
        advanceUntilIdle()

        assertTrue(
            "冷启动检查不能覆盖待授权状态：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.NeedInstallPermission,
        )
        assertEquals(0, installer.installCalls)
    }

    @Test
    fun lateOldEnqueueResultCannotOverrideNewDownload() = runTest {
        val installer = FakeInstaller()
        // 显式持有旧入队的 gate；FakeScheduler 取走队列后仍能由测试释放，
        // 避免测试因 gate 丢失而“未真正覆盖迟到结果”却仍通过。
        val oldGate = CompletableDeferred<Unit>()
        val scheduler = FakeScheduler().apply {
            nextWorkId = "work-old"
            enqueueGates.add(oldGate)
        }
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            scheduler = scheduler,
            installer = installer,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        // 第一轮入队卡在 await；看门狗超时后进入失败
        advanceTimeBy(20_001)
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)

        scheduler.nextWorkId = "work-new"
        manager.retry()
        runCurrent()
        // 新任务已绑定 id；此时显式放行旧 await，它不能覆盖 activeWorkId。
        oldGate.complete(Unit)
        assertTrue(oldGate.isCompleted)
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        assertTrue(
            "迟到旧任务应被取消：${scheduler.cancelledWorkIds}",
            scheduler.cancelledWorkIds.contains("work-old"),
        )

        scheduler.emit(
            DownloadWorkState(
                workId = "work-old",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = "/tmp/old.apk",
            ),
        )
        runCurrent()
        assertEquals("旧入队结果不能触发安装", 0, installer.installCalls)
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)

        // 新任务终态必须仍能被接收：证明 activeWorkId 未被旧结果覆盖。
        scheduler.emit(
            DownloadWorkState(
                workId = "work-new",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
            ),
        )
        runCurrent()
        assertEquals(
            UpdateFailure.Timeout,
            (manager.state.value.phase as UpdatePhase.DownloadFailed).failure,
        )
    }

    @Test
    fun earlyRunningAfterIdBindingCancelsWatchdog() = runTest {
        val scheduler = FakeScheduler().apply {
            nextWorkId = "work-fast"
            runStateAfterId = DownloadWorkState(
                workId = "work-fast",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 10,
                totalBytes = 100,
            )
        }
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        // RUNNING 已到达并绑定，20s 后不应被看门狗误杀
        advanceTimeBy(20_001)
        runCurrent()
        assertTrue(
            "真实 RUNNING 应关闭启动看门狗：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Downloading,
        )
    }

    @Test
    fun oldSuccessDuringNewEnqueueIsIgnored() = runTest {
        val installer = FakeInstaller()
        val scheduler = FakeScheduler().apply {
            nextWorkId = "work-new"
            enqueueGates.add(CompletableDeferred())
        }
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            installer = installer,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        // 入队协程尚未运行、activeWorkId 为空时，旧成功结果必须忽略
        scheduler.emit(
            DownloadWorkState(
                workId = "work-old",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = "/tmp/old.apk",
            ),
        )
        runCurrent()
        assertEquals(0, installer.installCalls)
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
    }

    @Test
    fun duplicateSuccessKeepsPendingInstallAndPermissionState() = runTest {
        val installer = FakeInstaller(
            result = InstallResult.PermissionRequired,
            canInstall = false,
        )
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "work-perm" }
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            store = store,
            scheduler = scheduler,
            installer = installer,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
        scheduler.emit(
            DownloadWorkState(
                workId = "work-perm",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.NeedInstallPermission)
        assertEquals("0.1.7", store.downloadedVersion)

        // 同一 SUCCEEDED 回放（模拟重启）：不得清待安装记录或覆盖授权提示
        scheduler.emit(
            DownloadWorkState(
                workId = "work-perm",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
            ),
        )
        advanceUntilIdle()
        assertTrue(
            "重复成功回调不应覆盖授权提示：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.NeedInstallPermission,
        )
        assertEquals("0.1.7", store.downloadedVersion)
        assertNotNull(store.downloadedApkPath)
    }

    @Test
    fun forcedUpdateAllowsEscapeAfterThreeDownloadFailures() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(
                mutableListOf(
                    Result.success(info("0.1.7", minSupportedVersion = "0.1.7")),
                ),
            ),
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        advanceUntilIdle()
        repeat(3) { attempt ->
            manager.startDownload()
            advanceUntilIdle()
            scheduler.emit(
                DownloadWorkState(
                    status = DownloadWorkState.Status.FAILED,
                    failure = UpdateFailure.Network,
                ),
            )
            advanceUntilIdle()
            val failed = manager.state.value.phase as UpdatePhase.DownloadFailed
            assertTrue(failed.forced)
            if (attempt < 2) {
                manager.retry()
                advanceUntilIdle()
            }
        }
        val failed = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue("第三次失败应允许退出", failed.escapeAllowed)
        manager.dismiss()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }
    @Test
    fun withdrawnForcedReleaseMustClearCachedPrompt() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val source = FakeSource(mutableListOf(Result.failure(UpdateException(UpdateFailure.NoRelease))))
        val manager = manager(scope = testScope(this), source = source, store = store)
        manager.onAppEntered()
        advanceUntilIdle()
        assertNull("404/NoRelease must revoke cached forced release; actual=${manager.state.value.phase}", store.cachedInfo())
    }

    @Test
    fun restoredForcedDownloadMustRemainForcedOnFailure() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        runCurrent()
        scheduler.emit(DownloadWorkState(workId = "restored", status = DownloadWorkState.Status.RUNNING))
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        scheduler.emit(DownloadWorkState(workId = "restored", status = DownloadWorkState.Status.FAILED, failure = UpdateFailure.Network))
        runCurrent()
        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue("restored forced download was downgraded to optional: $phase", phase.forced)
    }

    @Test
    fun disablingBetaMustNotShowCachedBeta() = runTest {
        val store = FakeStore().apply {
            channel = UpdateChannel.BETA
            saveCached(info("0.1.7-beta.1").copy(channel = UpdateChannel.BETA))
        }
        val manager = manager(scope = testScope(this), store = store,
            config = testConfig.copy(betaChannelEnabled = false))
        manager.onAppEntered()
        advanceUntilIdle()
        assertEquals(UpdateChannel.STABLE, store.channel)
        val offered = (manager.state.value.phase as? UpdatePhase.Available)?.info
        assertTrue("beta disabled yet beta offered: $offered", offered?.channel != UpdateChannel.BETA)
    }

    @Test
    fun coldStartCheckMustNotRaceWithResumedDownloadIdentity() = runTest {
        val old = info("0.1.7")
        val newer = info("0.1.8")
        val store = FakeStore().apply { saveCached(old); cachedAtMillis = 1L }
        val scheduler = FakeScheduler()
        val source = FakeSource(mutableListOf(Result.success(newer)), delayMs = 100L)
        val originalScope = testScope(this)
        val manager = manager(scope = originalScope, store = store, scheduler = scheduler, source = source)
        manager.onAppEntered()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Checking)
        scheduler.emit(DownloadWorkState(workId = "restored", status = DownloadWorkState.Status.RUNNING))
        runCurrent()
        advanceTimeBy(101L)
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        assertEquals("0.1.8", store.cachedInfo()?.versionName)
        originalScope.cancel()
        val restoredScheduler = FakeScheduler()
        val restored = manager(scope = testScope(this), store = store, scheduler = restoredScheduler,
            installer = FakeInstaller(result = InstallResult.PermissionRequired))
        runCurrent()
        restoredScheduler.emit(DownloadWorkState(workId = "restored", status = DownloadWorkState.Status.RUNNING, info = old))
        runCurrent()
        val oldApk = writeApk(tempFolder.newFolder())
        restoredScheduler.emit(DownloadWorkState(workId = "restored", status = DownloadWorkState.Status.SUCCEEDED,
            apkPath = oldApk.absolutePath, info = old))
        runCurrent()
        val phase = restored.state.value.phase as UpdatePhase.NeedInstallPermission
        assertEquals("running 0.1.7 APK must not be labeled/stored as 0.1.8", "0.1.7", phase.info.versionName)
    }

    // ── 2026-10-30 发布前深审回归（P1/P2） ─────────────────────

    /**
     * 深审 P1：forced 缓存的 verify 在途时用户已进入 Downloading，随后 verify 返回 NoRelease。
     * 该失败不得清缓存、不得把 phase 覆盖成 Idle（否则正在下载的 UI 被静默打断）。
     */
    @Test
    fun noReleaseDuringInFlightVerifyMustNotClobberDownloadingPhase() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
        }
        var armClockHook = false
        var managerRef: UpdateManager? = null
        val clock: () -> Long = {
            if (armClockHook) {
                armClockHook = false
                // 在 verify 处理失败前把 phase 推进到 Downloading（真实线程竞态的可控复现）。
                managerRef?.startDownload()
            }
            now
        }
        val source = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
                // 失败结果已确定、即将交给 manager 处理：武装 hook，等 onFailure 内首次 clock()
                // 时切到 Downloading —— 这正是 phase 守卫要覆盖的窗口。
                armClockHook = true
                return Result.failure(UpdateException(UpdateFailure.NoRelease))
            }
        }
        lateinit var manager: UpdateManager
        manager = manager(scope = testScope(this), store = store, source = source, clock = clock)
        managerRef = manager
        manager.onAppEntered()
        runCurrent()

        assertNotNull("下载中不得因 verify 的 NoRelease 清缓存", store.cachedInfo())
        assertTrue(
            "下载中 phase 不得被 verify 覆盖：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Downloading,
        )
    }

    /**
     * 深审 P1：下载状态管道是 UI 感知下载的唯一来源；observe() 首次抛异常后必须自动重连，
     * 恢复后仍能接收 RUNNING 并进入 Downloading。
     */
    @Test
    fun downloadStateCollectorRecoversAfterObserveFailure() = runTest {
        val scheduler = FakeScheduler().apply { observeFailuresRemaining = 1 }
        val environment = FakeEnvironment(workDir = tempFolder.newFolder())
        val manager = manager(
            scope = testScope(this),
            scheduler = scheduler,
            environment = environment,
        )
        advanceUntilIdle() // 首次 observe 抛错 → 记录日志 → 退避后重连
        assertEquals("必须自动重连 observe 管道", 2, scheduler.observeCalls)
        assertTrue(
            "管道异常必须写 environment.log：${environment.logs}",
            environment.logs.any { it.contains("下载状态管道异常") },
        )

        scheduler.emit(
            DownloadWorkState(
                workId = "recovered-work",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 512,
                totalBytes = 1024,
                info = info("0.1.7"),
            ),
        )
        runCurrent()
        assertTrue(
            "重连后仍必须处理下载状态：${manager.state.value.phase}",
            manager.state.value.phase is UpdatePhase.Downloading,
        )
    }

    @Test
    fun expiredWithdrawnForcedReleaseMustNotFallBackToCache() = runTest {
        val store = FakeStore().apply {
            saveCached(info("0.1.7", minSupportedVersion = "0.1.7"))
            cachedAtMillis = 1L
        }
        val source = FakeSource(mutableListOf(Result.failure(UpdateException(UpdateFailure.NoRelease))))
        val manager = manager(scope = testScope(this), source = source, store = store)
        manager.onAppEntered()
        advanceUntilIdle()
        assertNull("404/NoRelease must revoke cached forced release; actual=${manager.state.value.phase}", store.cachedInfo())
    }

    @Test
    fun staleBindingAfterRetryIsRejectedBeforeSubmission() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scheduler = FakeScheduler().apply {
            nextWorkId = "old"
            beforeBindingGate = gate
        }
        val manager = manager(
            scope = testScope(this),
            scheduler = scheduler,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        manager.checkNow()
        runCurrent()
        manager.startDownload()
        runCurrent()
        advanceTimeBy(20_001)
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
        scheduler.nextWorkId = "new"
        manager.retry()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("new"), scheduler.submittedWorkIds)
        scheduler.emit(DownloadWorkState(workId = "new", status = DownloadWorkState.Status.RUNNING))
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
    }

    @Test
    fun consumeInstallOutcomeCancelledShowsReasonAndEmitsEvent() = runTest {
        val store = FakeStore().apply {
            cached = info("0.1.7")
            installerLaunchedVersion = "0.1.7"
            installerLaunchedVersionCode = 1L
            downloadedVersion = "0.1.7"
            downloadedApkPath = "/tmp/pending-0.1.7.apk"
            savePendingInstallOutcome(InstallOutcome("0.1.7", InstallOutcomeKind.CANCELLED, "user aborted"))
        }
        val manager = manager(scope = testScope(this), store = store)
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        runCurrent()

        manager.onAppResumed()
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.InstallNotCompleted
        assertEquals("0.1.7", phase.info.versionName)
        assertEquals(InstallOutcomeKind.CANCELLED, phase.reason)
        assertEquals("user aborted", phase.detail)
        assertTrue(
            "应发出 InstallFinished(CANCELLED)：$events",
            events.any {
                it is UpdateEvent.InstallFinished &&
                    it.versionName == "0.1.7" &&
                    it.outcome.kind == InstallOutcomeKind.CANCELLED
            },
        )
        // 未确认前保留结果，进程重启后仍可解释原因。
        assertEquals(InstallOutcomeKind.CANCELLED, store.pendingInstallOutcome()?.kind)

        manager.dismiss()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull(store.pendingInstallOutcome())
        assertNull(store.installerLaunchedVersion)
        assertNull(store.downloadedVersion)
        assertNull(store.downloadedApkPath)
    }

    @Test
    fun consumeInstallOutcomeIsIdempotentAcrossEnteredAndResumed() = runTest {
        val store = FakeStore().apply {
            cached = info("0.1.7")
            installerLaunchedVersion = "0.1.7"
            installerLaunchedVersionCode = 1L
            savePendingInstallOutcome(InstallOutcome("0.1.7", InstallOutcomeKind.CANCELLED, "user aborted"))
        }
        val manager = manager(scope = testScope(this), store = store)
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        runCurrent()

        manager.onAppEntered()
        advanceUntilIdle()
        manager.onAppResumed()
        advanceUntilIdle()

        val finished = events.filterIsInstance<UpdateEvent.InstallFinished>()
        assertEquals("同一取消结果只应发出一次 InstallFinished：$events", 1, finished.size)
        assertEquals(InstallOutcomeKind.CANCELLED, finished.single().outcome.kind)
        val phase = manager.state.value.phase as UpdatePhase.InstallNotCompleted
        assertEquals(InstallOutcomeKind.CANCELLED, phase.reason)
    }

    @Test
    fun consumeInstallOutcomeBlockedSurvivesOnAppEntered() = runTest {
        val store = FakeStore().apply {
            cached = info("0.1.7")
            installerLaunchedVersion = "0.1.7"
            savePendingInstallOutcome(InstallOutcome("0.1.7", InstallOutcomeKind.BLOCKED, "play protect"))
        }
        val manager = manager(scope = testScope(this), store = store)

        manager.onAppEntered()
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.InstallNotCompleted
        assertEquals(InstallOutcomeKind.BLOCKED, phase.reason)
        assertEquals("play protect", phase.detail)
    }

    @Test
    fun consumeInstallSuccessClearsMarkersAndEmitsFinished() = runTest {
        val store = FakeStore().apply {
            cached = info("0.1.7")
            installerLaunchedVersion = "0.1.7"
            installerLaunchedVersionCode = 1L
            savePendingInstallOutcome(InstallOutcome("0.1.7", InstallOutcomeKind.SUCCESS))
        }
        val manager = manager(scope = testScope(this), store = store, currentVersionName = "0.1.7")
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        runCurrent()

        manager.onAppResumed()
        advanceUntilIdle()

        assertNull(store.installerLaunchedVersion)
        assertNull(store.installerLaunchedVersionCode)
        assertNull(store.pendingInstallOutcome())
        assertEquals(1_700_000_000_000L, store.lastSuccessAtMillis)
        assertTrue(
            "应发出 InstallFinished(SUCCESS)：$events",
            events.any {
                it is UpdateEvent.InstallFinished && it.outcome.kind == InstallOutcomeKind.SUCCESS
            },
        )
    }

    @Test
    fun checkAndDownloadEmitHostObservableEvents() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        runCurrent()

        manager.onAppEntered()
        advanceUntilIdle()
        assertTrue(
            "检查完成应发出 CheckCompleted：$events",
            events.any { it is UpdateEvent.CheckCompleted && it.info?.versionName == "0.1.7" },
        )
        manager.startDownload()
        runCurrent()
        assertTrue(
            "开始下载应发出 DownloadStarted：$events",
            events.any { it is UpdateEvent.DownloadStarted && it.info.versionName == "0.1.7" },
        )
        val apk = writeApk(tempFolder.newFolder(), "events-0.1.7.apk")
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING, info = info("0.1.7")))
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
                info = info("0.1.7"),
            ),
        )
        advanceUntilIdle()
        assertTrue(
            "下载完成应经 Effects 发出 DownloadCompleted：$events",
            events.any { it is UpdateEvent.DownloadCompleted && it.info.versionName == "0.1.7" },
        )
    }

    @Test
    fun synchronousInstallerFailureEmitsInstallFinishedFailed() = runTest {
        val installer = FakeInstaller(result = InstallResult.Failed(UpdateFailure.InstallFailed))
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            installer = installer,
        )
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        runCurrent()
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        val apk = writeApk(tempFolder.newFolder(), "releasekite-0.1.7.apk")
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING, info = info("0.1.7")))
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = apk.absolutePath,
                info = info("0.1.7"),
            ),
        )
        advanceUntilIdle()

        assertTrue("状态应回到下载失败：${manager.state.value.phase}", manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertTrue(
            "同步安装失败也必须发出 InstallFinished(FAILED)：$events",
            events.any {
                it is UpdateEvent.InstallFinished &&
                    it.versionName == "0.1.7" &&
                    it.outcome.kind == InstallOutcomeKind.FAILED
            },
        )
    }

    // ── 0.8.0 M1 暂停/恢复 ─────────────────────────────────────

    private suspend fun waitForDownloading(manager: UpdateManager) {
        if (manager.state.value.phase !is UpdatePhase.Downloading) {
            error("expected Downloading, actual ${manager.state.value.phase}")
        }
    }

    @Test
    fun downloadRequestCarriesConfiguredRateLimit() = runTest {
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            config = ReleaseKiteConfig(
                repository = "IAmKings/ZhiBox",
                downloadMaxBytesPerSecond = 65_536L,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertEquals(65_536L, scheduler.request?.maxBytesPerSecond)
    }

    @Test
    fun pauseDownloadPreservesProgressAndCancelsWork() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            notifier = notifier,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 100L,
                totalBytes = 1_000L,
                bytesPerSecond = 50L,
                etaSeconds = 18L,
            ),
        )
        runCurrent()
        waitForDownloading(manager)
        manager.pauseDownload()
        advanceUntilIdle()

        val phase = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue("暂停态应保留 paused=true", phase.paused)
        assertEquals(100L, phase.downloadedBytes)
        assertEquals(1_000L, phase.totalBytes)
        assertEquals(0L, phase.bytesPerSecond)
        assertEquals(-1L, phase.etaSeconds)
        assertEquals(listOf("work-1"), scheduler.cancelledWorkIds)
        val snapshot = store.paused
        assertNotNull("暂停应写入快照", snapshot)
        assertEquals("0.1.7", snapshot?.info?.versionName)
        assertEquals(100L, snapshot?.downloadedBytes)
        assertEquals(1_000L, snapshot?.totalBytes)
        assertEquals(1, notifier.pausedNotifications.size)
        assertEquals("0.1.7", notifier.pausedNotifications.single().first.versionName)
        assertEquals(100L, notifier.pausedNotifications.single().second)
        assertEquals(1_000L, notifier.pausedNotifications.single().third)

        // 迟到旧 Work 的 RUNNING/FAILED/CANCELLED/SUCCEEDED 都不得覆盖暂停态或触发失败。
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.RUNNING, downloadedBytes = 500, totalBytes = 1_000))
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.FAILED, failure = UpdateFailure.Network))
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.CANCELLED))
        scheduler.emit(DownloadWorkState(workId = "work-1", status = DownloadWorkState.Status.SUCCEEDED, apkPath = "/tmp/ignored.apk"))
        advanceUntilIdle()
        val still = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue(still.paused)
        assertEquals(100L, still.downloadedBytes)
    }

    @Test
    fun resumeDownloadReenqueuesAndClearsSnapshotWhenRunning() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            notifier = notifier,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 100L,
                totalBytes = 1_000L,
            ),
        )
        runCurrent()
        manager.pauseDownload()
        advanceUntilIdle()
        scheduler.nextWorkId = "work-2"
        manager.resumeDownload()
        runCurrent()

        val resumed = manager.state.value.phase as UpdatePhase.Downloading
        assertFalse("恢复后应回到非暂停下载态", resumed.paused)
        assertEquals(100L, resumed.downloadedBytes)
        assertEquals(1_000L, resumed.totalBytes)
        assertEquals("0.1.7", scheduler.request?.info?.versionName)
        assertEquals(listOf("work-1", "work-2"), scheduler.submittedWorkIds)
        assertNotNull("新任务运行前仍保留暂停快照", store.paused)
        assertEquals(1, notifier.pausedNotifications.size)
        assertTrue("继续时应清除暂停通知", notifier.cancelPausedCalls >= 1)

        // 重复恢复不重复入队。
        manager.resumeDownload()
        runCurrent()
        assertEquals(2, scheduler.submittedWorkIds.size)

        scheduler.emit(
            DownloadWorkState(
                workId = "work-2",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 250L,
                totalBytes = 1_000L,
                bytesPerSecond = 75L,
                etaSeconds = 10L,
            ),
        )
        runCurrent()
        val running = manager.state.value.phase as UpdatePhase.Downloading
        assertFalse(running.paused)
        assertEquals(250L, running.downloadedBytes)
        assertNull("首个 RUNNING 后清除暂停快照", store.paused)
    }

    @Test
    fun repeatedPauseIsIdempotentAndDismissClearsPausedDownload() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
            notifier = notifier,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 100L,
                totalBytes = 1_000L,
            ),
        )
        runCurrent()
        manager.pauseDownload()
        advanceUntilIdle()
        assertEquals(1, scheduler.cancelledWorkIds.size)
        manager.pauseDownload()
        advanceUntilIdle()
        assertEquals("重复暂停不应重复取消任务", 1, scheduler.cancelledWorkIds.size)
        assertEquals("重复暂停不应改变暂停快照", 100L, store.paused?.downloadedBytes)
        assertEquals("重复暂停不应重复发送暂停通知", 1, notifier.pausedNotifications.size)

        manager.dismiss()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull("dismiss 暂停态应清除暂停快照", store.paused)
        assertTrue("dismiss 暂停态应清除暂停通知", notifier.cancelPausedCalls >= 1)
    }

    @Test
    fun pausedSnapshotRestoresOnInitWithoutAutoResumeOrAutoCheck() = runTest {
        val store = FakeStore().apply {
            paused = PausedDownload(info("0.1.7"), downloadedBytes = 100L, totalBytes = 1_000L)
        }
        val source = FakeSource(mutableListOf(Result.success(info("0.1.8"))))
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            scheduler = scheduler,
            notifier = notifier,
        )
        runCurrent()

        val restored = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue(restored.paused)
        assertEquals("0.1.7", restored.info.versionName)
        assertEquals(100L, restored.downloadedBytes)
        assertEquals(1_000L, restored.totalBytes)
        assertEquals(1, notifier.pausedNotifications.size)
        assertEquals(100L, notifier.pausedNotifications.single().second)
        assertEquals(1_000L, notifier.pausedNotifications.single().third)

        manager.onAppEntered()
        advanceUntilIdle()
        val still = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue("冷启动只恢复暂停态，不自动恢复下载", still.paused)
        assertEquals(0, source.calls)
        assertTrue(scheduler.submittedWorkIds.isEmpty())
        assertNotNull(store.paused)
    }

    @Test
    fun immediateResumeBeforeAsyncInitWaitsForPausedSnapshotRestore() = runTest {
        val store = FakeStore().apply {
            paused = PausedDownload(info("0.1.7"), downloadedBytes = 100L, totalBytes = 1_000L)
        }
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            notifier = notifier,
        )

        // Init 仍在协程队列中；冷启动通知动作「继续」可能在此刻到达。
        manager.resumeDownload()
        runCurrent()

        val state = manager.state.value.phase as UpdatePhase.Downloading
        assertFalse(state.paused)
        assertEquals("0.1.7", scheduler.request?.info?.versionName)
        assertEquals(1, scheduler.submittedWorkIds.size)
        assertEquals(1, notifier.pausedNotifications.size)
        assertTrue(notifier.cancelPausedCalls >= 1)
    }

    @Test
    fun initDropsPausedSnapshotWhenTargetAlreadyInstalled() = runTest {
        val store = FakeStore().apply {
            paused = PausedDownload(info("0.1.7"), downloadedBytes = 100L, totalBytes = 1_000L)
        }
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            currentVersionName = "0.1.7",
            notifier = notifier,
        )
        runCurrent()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull(store.paused)
        assertTrue("清理失效暂停快照应清除暂停通知", notifier.cancelPausedCalls >= 1)
    }

    @Test
    fun pauseBeforeEnqueueBindingRejectsLateSubmission() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { beforeBindingGate = gate }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        manager.pauseDownload()
        runCurrent()
        assertTrue((manager.state.value.phase as UpdatePhase.Downloading).paused)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue("暂停后尚未提交的旧入队不得落库", scheduler.submittedWorkIds.isEmpty())
        assertTrue((manager.state.value.phase as UpdatePhase.Downloading).paused)
        assertNotNull(store.paused)
    }

    @Test
    fun legacyStoreWithoutPausePersistenceStillSupportsInProcessPauseResume() = runTest {
        val store = FakeStore(persistPause = false)
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 50L,
                totalBytes = 1_000L,
            ),
        )
        runCurrent()
        manager.pauseDownload()
        advanceUntilIdle()
        assertTrue((manager.state.value.phase as UpdatePhase.Downloading).paused)
        assertNull(store.paused)
        scheduler.nextWorkId = "work-2"
        manager.resumeDownload()
        runCurrent()
        assertFalse((manager.state.value.phase as UpdatePhase.Downloading).paused)
        assertEquals(listOf("work-1", "work-2"), scheduler.submittedWorkIds)
    }

    @Test
    fun setChannelClearsPausedSnapshotAndCancelsDownload() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            scheduler = scheduler,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "work-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 100L,
                totalBytes = 1_000L,
            ),
        )
        runCurrent()
        manager.pauseDownload()
        advanceUntilIdle()
        manager.setChannel(UpdateChannel.BETA)
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertEquals(UpdateChannel.BETA, manager.state.value.channel)
        assertNull(store.paused)
    }

    @Test
    fun cleanupOldDownloadCacheKeepsPausedVersionEvenWhenOlderThanSevenDays() = runTest {
        val now = 1_700_000_000_000L
        val old = now - 8L * 24 * 60 * 60 * 1_000L
        val workDir = tempFolder.newFolder()
        val pausedPart = File(workDir, "releasekite-0.1.7.apk.part").apply {
            writeBytes(ByteArray(16))
            setLastModified(old)
        }
        val pausedSegDir = File(workDir, "releasekite-0.1.7.apk.part.segments").apply {
            mkdirs()
            File(this, "segment-0").apply {
                writeBytes(ByteArray(8))
                setLastModified(old)
            }
            setLastModified(old)
        }
        val staleOther = File(workDir, "releasekite-0.1.5.apk.part").apply {
            writeBytes(ByteArray(16))
            setLastModified(old)
        }
        val store = FakeStore().apply {
            paused = PausedDownload(info("0.1.7"), downloadedBytes = 16L, totalBytes = 16L)
        }
        val manager = manager(
            scope = testScope(this),
            store = store,
            workDir = workDir,
            currentVersionName = "0.1.6",
            now = now,
        )
        manager.onAppEntered()
        advanceUntilIdle()

        assertTrue("暂停快照对应版本的 .part 即使超过 7 天也不能清理", pausedPart.isFile)
        assertTrue("暂停快照对应版本的分片目录即使超过 7 天也不能清理", pausedSegDir.isDirectory)
        assertTrue(File(pausedSegDir, "segment-0").isFile)
        assertFalse("其它过期版本残留仍应清理", staleOther.exists())
    }

    // ── 0.11.0 后台周期检查 ─────────────────────────────────────

    @Test
    fun backgroundCheckSkipsWhenAutoCheckDisabled() = runTest {
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val store = FakeStore().apply { autoCheckEnabled = false }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            foreground = false,
        )

        assertEquals(BackgroundCheckResult.Skipped, manager.checkForUpdateInBackground())
        assertEquals(0, source.calls)
    }

    @Test
    fun backgroundCheckSkipsWhenForegroundOrPendingInstall() = runTest {
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val foregroundManager = manager(scope = testScope(this), source = source, foreground = true)
        assertEquals(BackgroundCheckResult.Skipped, foregroundManager.checkForUpdateInBackground())
        assertEquals(0, source.calls)

        val pendingStore = FakeStore().apply {
            downloadedVersion = "0.1.7"
            downloadedApkPath = "/tmp/releasekite-0.1.7.apk"
        }
        val pendingManager = manager(
            scope = testScope(this),
            store = pendingStore,
            source = source,
            foreground = false,
        )
        assertEquals(BackgroundCheckResult.Skipped, pendingManager.checkForUpdateInBackground())
        assertEquals(0, source.calls)

        val pausedStore = FakeStore().apply {
            paused = PausedDownload(info("0.1.7"), downloadedBytes = 8L, totalBytes = 16L)
        }
        val pausedManager = manager(
            scope = testScope(this),
            store = pausedStore,
            source = source,
            foreground = false,
        )
        assertEquals(BackgroundCheckResult.Skipped, pausedManager.checkForUpdateInBackground())
        assertEquals(0, source.calls)
    }

    @Test
    fun backgroundCheckSkipsWhileDownloadInProgress() = runTest {
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            foreground = false,
        )
        manager.checkNow()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.Available)
        manager.startDownload()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)

        val result = manager.checkForUpdateInBackground()

        assertEquals(BackgroundCheckResult.Skipped, result)
        assertEquals("下载进行中不得再次发起后台检查", 1, source.calls)
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
    }

    @Test
    fun backgroundCheckAvailableSavesCacheAndPublishesAvailableState() = runTest {
        val now = 1_700_000_000_000L
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val store = FakeStore()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            now = now,
            foreground = false,
        )
        val emitted = mutableListOf<UpdateEvent>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.events.collect { emitted += it }
        }

        val result = manager.checkForUpdateInBackground()

        assertTrue(result is BackgroundCheckResult.UpdateAvailable)
        val available = result as BackgroundCheckResult.UpdateAvailable
        assertEquals("0.1.7", available.info.versionName)
        assertFalse(available.forced)
        assertEquals("后台检查应写入缓存供下次打开复用", "0.1.7", store.cachedInfo()?.versionName)
        assertEquals(now, store.lastSuccessAtMillis)
        assertEquals(now, store.lastAttemptAtMillis)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertEquals(UpdateTrigger.AUTO, phase.trigger)
        assertEquals("0.1.7", phase.info.versionName)
        assertFalse(phase.forced)
        assertEquals(now, manager.state.value.lastCheckAtMillis)
        assertTrue("后台检查不得发 UpdateEvent", emitted.isEmpty())
        collector.cancel()
    }

    @Test
    fun backgroundCheckUsesPersistedBetaChannel() = runTest {
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val store = FakeStore().apply { channel = UpdateChannel.BETA }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground()

        assertTrue(result is BackgroundCheckResult.UpdateAvailable)
        assertEquals(listOf(UpdateChannel.BETA), source.channels)
    }

    @Test
    fun backgroundCheckRespectsDismissedAndRollout() = runTest {
        val dismissedStore = FakeStore().apply { dismissedVersion = "0.1.7" }
        val dismissedManager = manager(
            scope = testScope(this),
            store = dismissedStore,
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            foreground = false,
        )
        val dismissedResult = dismissedManager.checkForUpdateInBackground()
        assertTrue(dismissedResult is BackgroundCheckResult.Dismissed)
        assertEquals("0.1.7", dismissedStore.cachedInfo()?.versionName)
        assertTrue(
            "dismissed 版本回到 UpToDate，不保留旧弹窗",
            dismissedManager.state.value.phase is UpdatePhase.UpToDate,
        )

        val rolloutManager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7", rolloutPercent = 0)))),
            foreground = false,
        )
        val rolloutResult = rolloutManager.checkForUpdateInBackground()
        assertTrue(rolloutResult is BackgroundCheckResult.RolloutPending)
        assertTrue(rolloutManager.state.value.phase is UpdatePhase.RolloutPending)
    }

    @Test
    fun backgroundCheckForcedUpdateBypassesDismissed() = runTest {
        val store = FakeStore().apply { dismissedVersion = "0.1.7" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(
                mutableListOf(
                    Result.success(info("0.1.7", rolloutPercent = 0, minSupportedVersion = "0.1.7")),
                ),
            ),
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground() as BackgroundCheckResult.UpdateAvailable

        assertTrue("强制更新优先于 dismissed/灰度", result.forced)
        assertEquals("0.1.7", result.info.versionName)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertTrue("强制更新同步到 UI 状态", phase.forced)
    }

    @Test
    fun backgroundCheckUpToDateClearsCache() = runTest {
        val store = FakeStore().apply { saveCached(info("0.1.7")) }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(info("0.1.6")))),
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground()

        assertTrue(result is BackgroundCheckResult.UpToDate)
        assertNull("不高于当前版本时应清理旧缓存", store.cachedInfo())
        assertTrue(manager.state.value.phase is UpdatePhase.UpToDate)
    }

    @Test
    fun backgroundCheckReplacesStaleUiPhaseWithFoundUpdate() = runTest {
        val source = FakeSource(
            mutableListOf(
                Result.failure(UpdateException(UpdateFailure.Network)),
                Result.success(info("0.1.7")),
            ),
        )
        val manager = manager(
            scope = testScope(this),
            source = source,
            foreground = false,
        )
        manager.checkNow()
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.CheckFailed)

        val result = manager.checkForUpdateInBackground()

        assertTrue(result is BackgroundCheckResult.UpdateAvailable)
        val phase = manager.state.value.phase as UpdatePhase.Available
        assertEquals("0.1.7", phase.info.versionName)
    }

    @Test
    fun backgroundCheckFailureMapsFailureAndNoReleaseClearsCache() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore().apply {
            saveCached(info("0.1.7"))
            lastSuccessAtMillis = 123L
        }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.failure(UpdateException(UpdateFailure.NoRelease)))),
            now = now,
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground()

        assertEquals(BackgroundCheckResult.Failed(UpdateFailure.NoRelease), result)
        assertNull("NoRelease 应撤销缓存", store.cachedInfo())
        assertEquals(now, store.lastAttemptAtMillis)
        assertEquals("失败不应刷新成功时间", 123L, store.lastSuccessAtMillis)
    }

    @Test
    fun backgroundCheckOrdinaryFailureKeepsCacheAndPhase() = runTest {
        val now = 1_700_000_000_000L
        val store = FakeStore().apply {
            saveCached(info("0.1.7"))
            lastSuccessAtMillis = 123L
        }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.failure(UpdateException(UpdateFailure.Network)))),
            now = now,
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground()

        assertEquals(BackgroundCheckResult.Failed(UpdateFailure.Network), result)
        assertEquals("普通网络失败应保留缓存与当前 UI 状态", "0.1.7", store.cachedInfo()?.versionName)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertEquals(now, store.lastAttemptAtMillis)
        assertEquals(123L, store.lastSuccessAtMillis)
    }

    @Test
    fun backgroundCheckSourceExceptionMapsToNetworkFailure() = runTest {
        val source = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> =
                throw IllegalStateException("custom source crashed")
        }
        val manager = manager(
            scope = testScope(this),
            source = source,
            foreground = false,
        )

        val result = manager.checkForUpdateInBackground()

        assertEquals(BackgroundCheckResult.Failed(UpdateFailure.Network), result)
    }

    @Test
    fun backgroundCheckDropsStaleResultAfterChannelChange() = runTest {
        val gate = CompletableDeferred<Result<UpdateInfo>>()
        val source = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> = gate.await()
        }
        val store = FakeStore()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            foreground = false,
        )
        val job = async { manager.checkForUpdateInBackground() }
        runCurrent()

        manager.setChannel(UpdateChannel.BETA)
        gate.complete(Result.success(info("0.1.7")))

        assertEquals(BackgroundCheckResult.Skipped, job.await())
        assertNull("通道切换后旧结果不得写入缓存", store.cachedInfo())
        assertEquals(0L, store.lastSuccessAtMillis)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun backgroundCheckDropsResultWhenAppReturnsForegroundDuringFetch() = runTest {
        val gate = CompletableDeferred<Result<UpdateInfo>>()
        val source = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> = gate.await()
        }
        val environment = FakeEnvironment(
            workDir = tempFolder.newFolder(),
            currentVersionName = "0.1.6",
            isAppForeground = false,
        )
        val store = FakeStore()
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = source,
            environment = environment,
        )
        val job = async { manager.checkForUpdateInBackground() }
        runCurrent()

        environment.isAppForeground = true
        gate.complete(Result.success(info("0.1.7")))

        assertEquals(BackgroundCheckResult.Skipped, job.await())
        assertNull("回到前台后旧后台结果不得写缓存", store.cachedInfo())
        assertEquals(0L, store.lastSuccessAtMillis)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun managerCancelsUpdateAvailableNotificationOnCheckDismissAndDisable() = runTest {
        val notifier = FakeNotifier()
        val source = FakeSource(mutableListOf(Result.success(info("0.1.7"))))
        val manager = manager(
            scope = testScope(this),
            source = source,
            notifier = notifier,
        )
        manager.checkNow()
        advanceUntilIdle()
        assertTrue("前台检查结果应清理后台提醒", notifier.cancelAvailableCalls >= 1)

        notifier.cancelAvailableCalls = 0
        manager.dismiss()
        advanceUntilIdle()
        assertEquals("dismiss 后应清理更新可用通知", 1, notifier.cancelAvailableCalls)

        notifier.cancelAvailableCalls = 0
        manager.setAutoCheckEnabled(false)
        advanceUntilIdle()
        assertEquals("关闭自动检查后应清理更新可用通知", 1, notifier.cancelAvailableCalls)

        notifier.cancelAvailableCalls = 0
        manager.setChannel(UpdateChannel.BETA)
        advanceUntilIdle()
        assertEquals("切换通道后应清理更新可用通知", 1, notifier.cancelAvailableCalls)
    }

    @Test
    fun startDownloadCancelsUpdateAvailableNotification() = runTest {
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            source = FakeSource(mutableListOf(Result.success(info("0.1.7")))),
            notifier = notifier,
        )
        manager.checkNow()
        advanceUntilIdle()
        notifier.cancelAvailableCalls = 0

        manager.startDownload()
        runCurrent()

        assertTrue("进入下载后应清理更新可用通知", notifier.cancelAvailableCalls >= 1)
    }

    // ── 0.14.0 download_retry 清理规则（R-CLEAN / TC-CLEAN） ─────────

    @Test
    fun expiredDownloadRetryIsClearedOnInitWithoutFailure() = runTest {
        val now = 1_700_000_000_000L
        val ttl = 24L * 60 * 60 * 1_000L
        val maxFuture = 5L * 60 * 1_000L + 5L * 60 * 1_000L
        val invalidStates = mapOf(
            "updatedAt=0" to retryState(updatedAtMillis = 0L, nextRetryAtMillis = now + 30_000L),
            "updatedAt<0" to retryState(updatedAtMillis = -1L, nextRetryAtMillis = now + 30_000L),
            "updatedAt 超过 TTL" to retryState(updatedAtMillis = now - ttl - 1L),
            "nextRetryAt<0" to retryState(nextRetryAtMillis = -1L, updatedAtMillis = now),
            "nextRetryAt 超过时钟容差" to retryState(
                nextRetryAtMillis = now + maxFuture + 1L,
                updatedAtMillis = now,
            ),
        )
        invalidStates.forEach { (label, state) ->
            val store = FakeStore().apply { retry = state }
            val scheduler = FakeScheduler()
            val manager = manager(
                scope = testScope(this),
                store = store,
                scheduler = scheduler,
                now = now,
            )
            advanceUntilIdle()
            assertNull("$label 应在 Init 清理", store.retry)
            assertTrue("$label 清理不得进入失败态", manager.state.value.phase is UpdatePhase.Idle)
            assertTrue(
                "$label 清理应取消冷启动时无 id 的唯一重试 Work",
                scheduler.cancelledWorkIds.contains(null),
            )
        }

        val validPast = retryState(nextRetryAtMillis = now - 1L, updatedAtMillis = now)
        val validStore = FakeStore().apply { retry = validPast }
        val validScheduler = FakeScheduler()
        val validManager = manager(
            scope = testScope(this),
            store = validStore,
            scheduler = validScheduler,
            now = now,
        )
        advanceUntilIdle()
        assertEquals("TTL 内已到期的重试计划应保留等待后续调度", validPast, validStore.retry?.withoutWorkId())
        assertTrue(validManager.state.value.phase is UpdatePhase.Idle)
        assertTrue("有效计划不得在 Init 被取消", validScheduler.cancelledWorkIds.isEmpty())
    }

    @Test
    fun downloadRetryWithMismatchedChannelVersionOrConfigIsCleared() = runTest {
        val now = 1_700_000_000_000L

        val channelStore = FakeStore().apply {
            retry = retryState(channel = UpdateChannel.BETA, updatedAtMillis = now)
        }
        val channelManager = manager(scope = testScope(this), store = channelStore, now = now)
        advanceUntilIdle()
        assertNull("通道不一致的 download_retry 应在 Init 清理", channelStore.retry)
        assertTrue(channelManager.state.value.phase is UpdatePhase.Idle)

        val versionStore = FakeStore().apply {
            retry = retryState(target = info("0.1.6"), updatedAtMillis = now)
        }
        val versionManager = manager(scope = testScope(this), store = versionStore, now = now)
        advanceUntilIdle()
        assertNull("目标版本不再更新的 download_retry 应在 Init 清理", versionStore.retry)
        assertTrue(versionManager.state.value.phase is UpdatePhase.Idle)

        val disabledStore = FakeStore().apply {
            retry = retryState(updatedAtMillis = now)
        }
        val disabledManager = manager(
            scope = testScope(this),
            store = disabledStore,
            now = now,
            config = testConfig.copy(downloadAutoRetryMaxRetries = 0),
        )
        advanceUntilIdle()
        assertNull("maxRetries=0 时应清理旧 download_retry", disabledStore.retry)
        assertTrue(disabledManager.state.value.phase is UpdatePhase.Idle)

        listOf(0, 3, -1).forEach { retryNumber ->
            val store = FakeStore().apply {
                retry = retryState(retryNumber = retryNumber, updatedAtMillis = now)
            }
            val manager = manager(scope = testScope(this), store = store, now = now)
            advanceUntilIdle()
            assertNull("autoRetryNumber=$retryNumber 越界时应在 Init 清理", store.retry)
            assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        }
    }

    @Test
    fun pausedDownloadWinsOverStaleRetryStateOnInit() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val paused = PausedDownload(
            info = target,
            downloadedBytes = 4L,
            totalBytes = 16L,
            pausedAtMillis = now - 1_000L,
        )
        val store = FakeStore().apply {
            this.paused = paused
            retry = retryState(target = target, updatedAtMillis = now)
        }
        val source = FakeSource()
        val manager = manager(scope = testScope(this), store = store, source = source, now = now)
        advanceUntilIdle()

        assertNull("暂停快照优先，冲突的 download_retry 应被清理", store.retry)
        assertEquals("暂停快照必须保留", paused, store.paused)
        val phase = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue(phase.paused)
        assertEquals("0.1.7", phase.info.versionName)
        assertEquals("Init 不得自动重新下载", 0, source.calls)
    }

    @Test
    fun downloadRetryIsClearedWhenTargetAlreadyDownloadedOrInstalled() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val workDir = tempFolder.newFolder()
        val apk = writeApk(workDir, "pending-retry-0.1.7.apk")
        val source = FakeSource()
        val installer = FakeInstaller()
        val pendingStore = FakeStore().apply {
            downloadedVersion = target.versionName
            downloadedApkPath = apk.absolutePath
            retry = retryState(target = target, updatedAtMillis = now)
        }
        val pendingManager = manager(
            scope = testScope(this),
            store = pendingStore,
            source = source,
            installer = installer,
            workDir = workDir,
            now = now,
        )
        advanceUntilIdle()
        assertNull("已有待安装 APK 时应清理 download_retry", pendingStore.retry)
        assertEquals("0.1.7", pendingStore.downloadedVersion)
        assertEquals(apk.absolutePath, pendingStore.downloadedApkPath)

        pendingManager.onAppEntered()
        advanceUntilIdle()
        assertTrue("待安装 APK 应走原续装路径", installer.installed != null)
        assertEquals("续装不得重新发起更新检查", 0, source.calls)

        val installedStore = FakeStore().apply {
            retry = retryState(target = target, updatedAtMillis = now)
        }
        val installedManager = manager(
            scope = testScope(this),
            store = installedStore,
            now = now,
            currentVersionName = "0.1.7",
        )
        advanceUntilIdle()
        assertNull("目标版本已安装时应清理 download_retry", installedStore.retry)
        assertTrue(installedManager.state.value.phase is UpdatePhase.Idle)

        val launchedStore = FakeStore().apply {
            installerLaunchedVersion = "0.1.7"
            retry = retryState(target = target, updatedAtMillis = now)
        }
        val launchedManager = manager(scope = testScope(this), store = launchedStore, now = now)
        advanceUntilIdle()
        assertNull("安装器已对目标拉起时应清理 download_retry", launchedStore.retry)
        assertTrue(launchedManager.state.value.phase is UpdatePhase.Idle)
    }

    @Test
    fun successfulCheckPreservesSameTargetRetryButClearsChangedTarget() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val retry = retryState(target = target, updatedAtMillis = now)

        val sameStore = FakeStore().apply { this.retry = retry }
        val sameManager = manager(
            scope = testScope(this),
            store = sameStore,
            source = FakeSource(mutableListOf(Result.success(target))),
            now = now,
        )
        sameManager.checkNow()
        advanceUntilIdle()
        assertEquals("同目标检查成功应保留 download_retry", retry, sameStore.retry?.withoutWorkId())
        assertTrue(sameManager.state.value.phase is UpdatePhase.Available)

        val changedStore = FakeStore().apply { this.retry = retry }
        val changedManager = manager(
            scope = testScope(this),
            store = changedStore,
            source = FakeSource(mutableListOf(Result.success(info("0.1.8")))),
            now = now,
        )
        changedManager.checkNow()
        advanceUntilIdle()
        assertNull("目标版本变化后应清理旧 download_retry", changedStore.retry)

        val noUpdateStore = FakeStore().apply { this.retry = retry }
        val noUpdateManager = manager(
            scope = testScope(this),
            store = noUpdateStore,
            source = FakeSource(mutableListOf(Result.success(info("0.1.6")))),
            now = now,
        )
        noUpdateManager.checkNow()
        advanceUntilIdle()
        assertNull("检查结果不再有更新时应清理 download_retry", noUpdateStore.retry)
        assertTrue(noUpdateManager.state.value.phase is UpdatePhase.UpToDate)

        val noReleaseStore = FakeStore().apply { this.retry = retry }
        val noReleaseManager = manager(
            scope = testScope(this),
            store = noReleaseStore,
            source = FakeSource(
                mutableListOf(Result.failure(UpdateException(UpdateFailure.NoRelease))),
            ),
            now = now,
        )
        noReleaseManager.checkNow()
        advanceUntilIdle()
        assertNull("NoRelease 应清理 download_retry", noReleaseStore.retry)
    }

    @Test
    fun backgroundCheckAppliesSameRetryTargetRule() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val retry = retryState(target = target, updatedAtMillis = now)

        val sameStore = FakeStore().apply { this.retry = retry }
        val sameManager = manager(
            scope = testScope(this),
            store = sameStore,
            source = FakeSource(mutableListOf(Result.success(target))),
            now = now,
            foreground = false,
        )
        advanceUntilIdle()
        assertTrue(sameManager.checkForUpdateInBackground() is BackgroundCheckResult.UpdateAvailable)
        assertEquals("后台检查同目标成功应保留 download_retry", retry, sameStore.retry?.withoutWorkId())

        val changedStore = FakeStore().apply { this.retry = retry }
        val changedManager = manager(
            scope = testScope(this),
            store = changedStore,
            source = FakeSource(mutableListOf(Result.success(info("0.1.8")))),
            now = now,
            foreground = false,
        )
        advanceUntilIdle()
        val changedResult = changedManager.checkForUpdateInBackground()
        advanceUntilIdle()
        assertTrue(changedResult is BackgroundCheckResult.UpdateAvailable)
        assertNull("后台检查目标变化后应清理 download_retry", changedStore.retry)

        val failedStore = FakeStore().apply { this.retry = retry }
        val failedManager = manager(
            scope = testScope(this),
            store = failedStore,
            source = FakeSource(
                mutableListOf(Result.failure(UpdateException(UpdateFailure.Network))),
            ),
            now = now,
            foreground = false,
        )
        advanceUntilIdle()
        val failedResult = failedManager.checkForUpdateInBackground()
        advanceUntilIdle()
        assertEquals(BackgroundCheckResult.Failed(UpdateFailure.Network), failedResult)
        assertEquals("后台普通检查失败不得清理 download_retry", retry, failedStore.retry?.withoutWorkId())

        val noReleaseStore = FakeStore().apply { this.retry = retry }
        val noReleaseManager = manager(
            scope = testScope(this),
            store = noReleaseStore,
            source = FakeSource(
                mutableListOf(Result.failure(UpdateException(UpdateFailure.NoRelease))),
            ),
            now = now,
            foreground = false,
        )
        advanceUntilIdle()
        val noReleaseResult = noReleaseManager.checkForUpdateInBackground()
        advanceUntilIdle()
        assertEquals(BackgroundCheckResult.Failed(UpdateFailure.NoRelease), noReleaseResult)
        assertNull("后台 NoRelease 应清理 download_retry", noReleaseStore.retry)
    }

    @Test
    fun failedCheckDoesNotClearDownloadRetry() = runTest {
        val now = 1_700_000_000_000L
        listOf(UpdateFailure.Network, UpdateFailure.Timeout).forEach { failure ->
            val retry = retryState(updatedAtMillis = now)
            val store = FakeStore().apply { this.retry = retry }
            val manager = manager(
                scope = testScope(this),
                store = store,
                source = FakeSource(
                    mutableListOf(Result.failure(UpdateException(failure))),
                ),
                now = now,
            )
            manager.checkNow()
            advanceUntilIdle()
            assertEquals("检查失败 $failure 不应清理 download_retry", retry, store.retry?.withoutWorkId())
            assertTrue(manager.state.value.phase is UpdatePhase.CheckFailed)
        }
    }

    @Test
    fun newDownloadChannelDismissAndManualRetryClearRetryState() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val retry = retryState(target = target, updatedAtMillis = now)

        val downloadStore = FakeStore().apply { this.retry = retry }
        val downloadManager = manager(
            scope = testScope(this),
            store = downloadStore,
            source = FakeSource(mutableListOf(Result.success(target))),
            now = now,
        )
        downloadManager.checkNow()
        advanceUntilIdle()
        assertEquals(retry, downloadStore.retry?.withoutWorkId())
        downloadManager.startDownload()
        runCurrent()
        assertNull("开始新下载应清理 download_retry", downloadStore.retry)
        assertTrue(downloadManager.state.value.phase is UpdatePhase.Downloading)

        val channelStore = FakeStore().apply { this.retry = retry }
        val channelManager = manager(
            scope = testScope(this),
            store = channelStore,
            now = now,
            config = testConfig.copy(betaChannelEnabled = true),
        )
        advanceUntilIdle()
        channelManager.setChannel(UpdateChannel.BETA)
        advanceUntilIdle()
        assertNull("切换通道应清理 download_retry", channelStore.retry)
        assertEquals(UpdateChannel.BETA, channelManager.state.value.channel)

        val dismissStore = FakeStore().apply { this.retry = retry }
        val dismissManager = manager(scope = testScope(this), store = dismissStore, now = now)
        advanceUntilIdle()
        dismissManager.dismiss()
        advanceUntilIdle()
        assertNull("dismiss 应清理 download_retry", dismissStore.retry)

        val retryStore = FakeStore()
        val retryScheduler = FakeScheduler()
        val retryManager = manager(
            scope = testScope(this),
            store = retryStore,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = retryScheduler,
            now = now,
        )
        retryManager.checkNow()
        advanceUntilIdle()
        retryManager.startDownload()
        runCurrent()
        retryScheduler.emit(
            DownloadWorkState(
                workId = retryScheduler.lastWorkId,
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.ChecksumMismatch,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertTrue(retryManager.state.value.phase is UpdatePhase.DownloadFailed)
        // 模拟持久化 key 在失败终态后仍残留：手动 retry 必须把它一并清除。
        retryStore.retry = retry
        retryManager.retry()
        runCurrent()
        assertNull("手动 retry 应清理 download_retry", retryStore.retry)
        assertTrue(retryManager.state.value.phase is UpdatePhase.Downloading)
    }

    @Test
    fun retryStateClearsOnSuccessVerificationFailureAndFinalFailure() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val retry = retryState(target = target, updatedAtMillis = now)

        // 成功：历史/重试 Work 直接 SUCCEEDED，进入校验/安装前即清理。
        val successDir = tempFolder.newFolder()
        val successApk = writeApk(successDir, "retry-success-0.1.7.apk")
        val successStore = FakeStore().apply { this.retry = retry }
        val successScheduler = FakeScheduler()
        val successInstaller = FakeInstaller()
        val successManager = manager(
            scope = testScope(this),
            store = successStore,
            scheduler = successScheduler,
            installer = successInstaller,
            workDir = successDir,
            now = now,
        )
        advanceUntilIdle()
        assertEquals(retry, successStore.retry?.withoutWorkId())
        val successWorkId = requireNotNull(successScheduler.lastWorkId)
        successScheduler.emit(
            DownloadWorkState(
                workId = successWorkId,
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 8L,
                totalBytes = 16L,
                info = target,
            ),
        )
        runCurrent()
        successScheduler.emit(
            DownloadWorkState(
                workId = successWorkId,
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = successApk.absolutePath,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertNull("下载成功应清理 download_retry", successStore.retry)
        assertTrue(successManager.state.value.phase is UpdatePhase.Idle)
        assertTrue(successInstaller.installed != null)

        // 校验失败：清理 retry 并进入终态失败。
        val invalidDir = tempFolder.newFolder()
        val invalidApk = writeApk(invalidDir, "retry-invalid-0.1.7.apk")
        val invalidStore = FakeStore().apply { this.retry = retry }
        val invalidScheduler = FakeScheduler()
        val invalidManager = manager(
            scope = testScope(this),
            store = invalidStore,
            scheduler = invalidScheduler,
            validator = FakeValidator(UpdateFailure.ApkInvalid),
            workDir = invalidDir,
            now = now,
        )
        advanceUntilIdle()
        assertEquals(retry, invalidStore.retry?.withoutWorkId())
        val invalidWorkId = requireNotNull(invalidScheduler.lastWorkId)
        invalidScheduler.emit(
            DownloadWorkState(
                workId = invalidWorkId,
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        invalidScheduler.emit(
            DownloadWorkState(
                workId = invalidWorkId,
                status = DownloadWorkState.Status.SUCCEEDED,
                apkPath = invalidApk.absolutePath,
                info = target,
            ),
        )
        advanceUntilIdle()
        val invalidPhase = invalidManager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals(UpdateFailure.ApkInvalid, invalidPhase.failure)
        assertNull("校验失败应清理 download_retry", invalidStore.retry)

        // 终态失败：不可重试失败直接进入 DownloadFailed 并清理。
        val failedStore = FakeStore().apply { this.retry = retry }
        val failedScheduler = FakeScheduler()
        val failedManager = manager(
            scope = testScope(this),
            store = failedStore,
            scheduler = failedScheduler,
            now = now,
        )
        advanceUntilIdle()
        assertEquals(retry, failedStore.retry?.withoutWorkId())
        val failedWorkId = requireNotNull(failedScheduler.lastWorkId)
        failedScheduler.emit(
            DownloadWorkState(
                workId = failedWorkId,
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        failedScheduler.emit(
            DownloadWorkState(
                workId = failedWorkId,
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.ChecksumMismatch,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertTrue(failedManager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull("终态失败应清理 download_retry", failedStore.retry)
    }

    // ── 0.14.0 M1 自动重试状态机（R-GEN/R-RETRY/交互） ────────────

    @Test
    fun retryableFailurePersistsBeforeDelayAndAdvancesBudget() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val observedPersistedNumbers = mutableListOf<Int?>()
        scheduler.onEnqueueDelayed = { _, _ ->
            observedPersistedNumbers += store.retry?.autoRetryNumber
        }
        val cfg = testConfig.copy(
            downloadAutoRetryMaxRetries = 2,
            downloadAutoRetryBaseDelayMs = 0L,
            downloadAutoRetryMaxDelayMs = 0L,
        )
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = cfg,
            now = now,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertEquals("initial", scheduler.lastWorkId)
        val workIdsDurableAtCallback = mutableListOf<String?>()
        scheduler.onAfterRequestId = { workIdsDurableAtCallback += store.retry?.workId }

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals("首次失败后应先持久化第 1 次重试再调度", listOf(1), observedPersistedNumbers)
        assertEquals(
            "workId 必须在调度器回调返回前同步持久化，避免 Work 先失败导致槽位误判",
            listOf("retry-1"),
            workIdsDurableAtCallback,
        )
        assertEquals(1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)
        assertEquals(0L, scheduler.delayedRequests.single().second)
        val retry1 = requireNotNull(scheduler.lastWorkId)
        val waitingPhase = manager.state.value.phase as UpdatePhase.Downloading
        assertEquals(1, waitingPhase.autoRetryNumber)
        assertEquals(now, waitingPhase.nextRetryAtMillis)

        scheduler.nextWorkId = "retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = retry1,
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        val runningPhase = manager.state.value.phase as UpdatePhase.Downloading
        assertEquals(1, runningPhase.autoRetryNumber)
        assertEquals(0L, runningPhase.nextRetryAtMillis)
        scheduler.emit(
            DownloadWorkState(
                workId = retry1,
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
                info = target,
            ),
        )
        runCurrent()
        assertEquals("第 1 次自动重试失败应推进到第 2 次", listOf(1, 2), observedPersistedNumbers)
        assertEquals(listOf("retry-1", "retry-2"), workIdsDurableAtCallback)
        assertEquals(2, store.retry?.autoRetryNumber)
        assertEquals(2, scheduler.delayedRequests.size)
        val retry2 = requireNotNull(scheduler.lastWorkId)

        scheduler.emit(
            DownloadWorkState(
                workId = retry2,
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = retry2,
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull("重试预算耗尽后应清除 download_retry", store.retry)
        assertEquals("预算耗尽后不得再安排第 3 次延迟重试", 2, scheduler.delayedRequests.size)
    }

    @Test
    fun lateOldGenerationFailureDoesNotAdvanceRetryCount() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "old" }
        val cfg = testConfig.copy(
            downloadAutoRetryMaxRetries = 2,
            downloadAutoRetryBaseDelayMs = 30_000L,
            downloadAutoRetryMaxDelayMs = 300_000L,
        )
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = cfg,
            now = now,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        assertEquals("old", scheduler.lastWorkId)

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "old",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)

        // 同一旧 workId 的迟到/重复 FAILED 已被退休，不得推进到第 2 次。
        scheduler.emit(
            DownloadWorkState(
                workId = "old",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)

        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals("retry-1", scheduler.lastWorkId)
        scheduler.nextWorkId = "retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
                info = target,
            ),
        )
        runCurrent()
        assertEquals("当前代际失败才推进到第 2 次", 2, store.retry?.autoRetryNumber)
        assertEquals(2, scheduler.delayedRequests.size)
    }

    @Test
    fun cancelDuringRetryEnqueueDoesNotResurrectRetryState() = runTest {
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val cfg = testConfig.copy(
            downloadAutoRetryMaxRetries = 2,
            downloadAutoRetryBaseDelayMs = 0L,
            downloadAutoRetryMaxDelayMs = 0L,
        )
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = cfg,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        val heldEnqueue = CompletableDeferred<Unit>()
        scheduler.nextWorkId = "retry-1"
        scheduler.enqueueGates.add(heldEnqueue)
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertTrue(scheduler.submittedWorkIds.contains("retry-1"))

        // 重试入队仍在 await：等待态暂停应取消延迟重试并清掉持久化 key。
        manager.pauseDownload()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull("等待态暂停不得创建 PausedDownload", store.paused)
        assertNull(store.retry)
        assertTrue(scheduler.cancelledWorkIds.contains("retry-1"))

        heldEnqueue.complete(Unit)
        runCurrent()
        assertNull("迟到入队结果不得复活 download_retry", store.retry)
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertEquals(1, scheduler.delayedRequests.size)
    }

    @Test
    fun repeatedFailureWorkStateDoesNotDoubleAdvanceRetry() = runTest {
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val cfg = testConfig.copy(
            downloadAutoRetryMaxRetries = 2,
            downloadAutoRetryBaseDelayMs = 0L,
            downloadAutoRetryMaxDelayMs = 0L,
        )
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = cfg,
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.nextWorkId = "retry-1"
        val oldFailure = DownloadWorkState(
            workId = "initial",
            status = DownloadWorkState.Status.FAILED,
            failure = UpdateFailure.Network,
            info = target,
        )
        scheduler.emit(oldFailure)
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)

        scheduler.emit(oldFailure)
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)

        scheduler.nextWorkId = "retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        val retryFailure = DownloadWorkState(
            workId = "retry-1",
            status = DownloadWorkState.Status.FAILED,
            failure = UpdateFailure.Timeout,
            info = target,
        )
        scheduler.emit(retryFailure)
        runCurrent()
        assertEquals(2, store.retry?.autoRetryNumber)
        assertEquals(2, scheduler.delayedRequests.size)

        scheduler.emit(retryFailure)
        runCurrent()
        assertEquals("重复 FAILED 不得再次推进", 2, store.retry?.autoRetryNumber)
        assertEquals(2, scheduler.delayedRequests.size)
    }

    @Test
    fun retryBackoffDoesNotTriggerStartWatchdog() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 30_000L,
                downloadAutoRetryMaxDelayMs = 300_000L,
            ),
            now = now,
            retryJitter = { 0.0 },
        )
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.events.collect { events += it }
        }
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, scheduler.delayedRequests.size)
        assertEquals(30_000L, scheduler.delayedRequests.single().second)
        assertEquals(
            now + 30_000L,
            store.retry?.nextRetryAtMillis,
        )
        val waitingPhase = manager.state.value.phase as UpdatePhase.Downloading
        assertEquals(1, waitingPhase.autoRetryNumber)
        assertEquals(now + 30_000L, waitingPhase.nextRetryAtMillis)

        // 退避等待 20s 不应触发下载启动看门狗。
        advanceTimeBy(20_001L)
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        assertNotNull(store.retry)
        assertTrue(events.filterIsInstance<UpdateEvent.DownloadFailed>().isEmpty())

        // 到达退避截止时间后延迟重试才真正入队；WAITING 不得被当作 0% 下载并触发看门狗。
        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals("retry-1", scheduler.lastWorkId)
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.WAITING,
                info = target,
            ),
        )
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        advanceTimeBy(20_001L)
        runCurrent()
        assertTrue("延迟 Work 的 WAITING 不得启动看门狗", manager.state.value.phase is UpdatePhase.Downloading)
        assertNotNull(store.retry)
        assertTrue(events.filterIsInstance<UpdateEvent.DownloadFailed>().isEmpty())
    }

    @Test
    fun downloadRetryRestoresRemainingDelayAndRemainingBudget() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")
        val restoredState = retryState(
            target = target,
            retryNumber = 2,
            nextRetryAtMillis = now + 2_000L,
            updatedAtMillis = now,
        )
        val store = FakeStore().apply { retry = restoredState }
        val scheduler = FakeScheduler().apply { nextWorkId = "retry-restored" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            now = now,
        )
        runCurrent()
        assertEquals(restoredState, store.retry?.withoutWorkId())
        assertEquals(1, scheduler.delayedRequests.size)
        assertEquals("恢复应使用持久化绝对截止时间计算剩余等待", 2_000L, scheduler.delayedRequests.single().second)

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("retry-restored", scheduler.lastWorkId)
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-restored",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-restored",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull("恢复的 autoRetryNumber=2 已是最后一次预算，失败后不再安排第 3 次", store.retry)
        assertEquals(1, scheduler.delayedRequests.size)
    }

    @Test
    fun pauseDuringActiveRetryClearsRetryStateAndPersistsPausedSnapshot() = runTest {
        val target = info("0.1.7", minSupportedVersion = "0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
                forcedEscapeFailures = 2,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 10L,
                totalBytes = 16L,
                info = target,
            ),
        )
        runCurrent()

        manager.pauseDownload()
        runCurrent()
        val phase = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue("暂停重试中的下载应进入暂停态", phase.paused)
        assertEquals(10L, phase.downloadedBytes)
        assertNull(store.retry)
        assertNotNull("暂停应持久化 PausedDownload", store.paused)
        assertTrue(scheduler.cancelledWorkIds.contains("retry-1"))
        assertFalse(manager.state.value.forcedEscapeAllowed)
    }

    @Test
    fun pauseDuringRetryWaitClearsRetryWithoutPausedSnapshot() = runTest {
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 30_000L,
                downloadAutoRetryMaxDelayMs = 300_000L,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)

        manager.pauseDownload()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull("重试等待态暂停不得创建 PausedDownload", store.paused)
        assertNull(store.retry)
        advanceTimeBy(30_000L)
        runCurrent()
        assertFalse("已取消的等待态不得在延迟结束后入队", scheduler.submittedWorkIds.contains("retry-1"))
        assertEquals(1, scheduler.delayedRequests.size)

        // dismiss 在重试等待态同样清 retry、取消延迟 Work 并回到 Idle。
        val dismissStore = FakeStore()
        val dismissScheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val dismissManager = manager(
            scope = testScope(this),
            store = dismissStore,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = dismissScheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 30_000L,
                downloadAutoRetryMaxDelayMs = 300_000L,
            ),
        )
        dismissManager.checkNow()
        advanceUntilIdle()
        dismissManager.startDownload()
        runCurrent()
        dismissScheduler.nextWorkId = "retry-1"
        dismissScheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        dismissManager.dismiss()
        runCurrent()
        assertTrue(dismissManager.state.value.phase is UpdatePhase.Idle)
        assertNull(dismissStore.retry)
        assertNull(dismissStore.paused)
        advanceTimeBy(30_000L)
        runCurrent()
        assertFalse(dismissScheduler.submittedWorkIds.contains("retry-1"))
        assertEquals(1, dismissScheduler.delayedRequests.size)
    }

    @Test
    fun resumeAfterPauseStartsFreshRetryBudget() = runTest {
        val target = info("0.1.7")
        val store = FakeStore().apply {
            paused = PausedDownload(target, downloadedBytes = 8L, totalBytes = 16L)
        }
        val scheduler = FakeScheduler().apply { nextWorkId = "resumed" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
            ),
        )
        advanceUntilIdle()
        assertTrue((manager.state.value.phase as UpdatePhase.Downloading).paused)
        manager.resumeDownload()
        runCurrent()
        val resumed = manager.state.value.phase as UpdatePhase.Downloading
        assertFalse(resumed.paused)
        assertEquals("resumed", scheduler.lastWorkId)
        assertTrue("恢复应立即入队，不走重试延迟", scheduler.delayedRequests.isEmpty())
        assertNull(store.retry)

        scheduler.emit(
            DownloadWorkState(
                workId = "resumed",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "resumed",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals("继续后首次失败应从 autoRetryNumber=1 重新起算", 1, store.retry?.autoRetryNumber)
        assertEquals(1, scheduler.delayedRequests.size)
    }

    @Test
    fun networkPolicyBlockedDoesNotCreateRetryOrIncrementFailureCount() = runTest {
        val target = info("0.1.7", minSupportedVersion = "0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY,
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
                forcedEscapeFailures = 1,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                networkPolicyBlocked = true,
                info = target,
            ),
        )
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue(phase.networkPolicyBlocked)
        assertTrue(phase.forced)
        assertFalse("网络策略拦截不能增强制失败计数", phase.escapeAllowed)
        assertNull("网络策略拦截不能创建 download_retry", store.retry)
        assertTrue("网络策略拦截不能安排重试", scheduler.delayedRequests.isEmpty())
    }

    @Test
    fun networkPolicyBlockedOnRetryClearsRetryStateAndStopsRetrying() = runTest {
        val target = info("0.1.7", minSupportedVersion = "0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY,
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
                forcedEscapeFailures = 1,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()
        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                networkPolicyBlocked = true,
                info = target,
            ),
        )
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue(phase.networkPolicyBlocked)
        assertTrue(phase.forced)
        assertFalse(phase.escapeAllowed)
        assertNull("重试被计量策略拦截后应清除 download_retry", store.retry)
        assertEquals("拦截后不得继续安排后续重试", 1, scheduler.delayedRequests.size)
    }

    @Test
    fun autoRetryIntermediateFailuresDoNotAdvanceForcedEscapeCount() = runTest {
        val target = info("0.1.7", minSupportedVersion = "0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
                forcedEscapeFailures = 2,
            ),
        )
        val events = mutableListOf<UpdateEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.events.collect { events += it }
        }
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        assertTrue("中间失败不得进入 DownloadFailed", manager.state.value.phase is UpdatePhase.Downloading)
        assertTrue(events.filterIsInstance<UpdateEvent.DownloadFailed>().isEmpty())
        assertFalse(manager.state.value.forcedEscapeAllowed)

        scheduler.nextWorkId = "retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(2, store.retry?.autoRetryNumber)
        assertTrue("第 2 次中间失败仍不得进入 DownloadFailed", manager.state.value.phase is UpdatePhase.Downloading)
        assertTrue(events.filterIsInstance<UpdateEvent.DownloadFailed>().isEmpty())

        scheduler.emit(
            DownloadWorkState(
                workId = "retry-2",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-2",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        val phase = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertEquals("终态失败只发一次 DownloadFailed 事件", 1, events.filterIsInstance<UpdateEvent.DownloadFailed>().size)
        assertFalse("三次尝试只计一次强制失败，未达到阈值", phase.escapeAllowed)
        assertTrue(phase.forced)
    }

    @Test
    fun manualRetryResetsRetryBudgetButKeepsForcedFailureCount() = runTest {
        val target = info("0.1.7", minSupportedVersion = "0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply { nextWorkId = "initial" }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
                forcedEscapeFailures = 2,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        runCurrent()

        scheduler.nextWorkId = "retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(1, store.retry?.autoRetryNumber)
        scheduler.nextWorkId = "retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(2, store.retry?.autoRetryNumber)
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-2",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "retry-2",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        val firstTerminal = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertFalse("首轮耗尽重试后仅计 1 次强制失败", firstTerminal.escapeAllowed)

        scheduler.nextWorkId = "round2-initial"
        manager.retry()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Downloading)
        assertNull(store.retry)
        assertEquals("round2-initial", scheduler.lastWorkId)

        scheduler.nextWorkId = "round2-retry-1"
        scheduler.emit(
            DownloadWorkState(
                workId = "round2-initial",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        runCurrent()
        assertEquals("手动 retry 应重置自动重试预算", 1, store.retry?.autoRetryNumber)
        scheduler.nextWorkId = "round2-retry-2"
        scheduler.emit(
            DownloadWorkState(
                workId = "round2-retry-1",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "round2-retry-1",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Timeout,
                info = target,
            ),
        )
        runCurrent()
        assertEquals(2, store.retry?.autoRetryNumber)
        scheduler.emit(
            DownloadWorkState(
                workId = "round2-retry-2",
                status = DownloadWorkState.Status.RUNNING,
                info = target,
            ),
        )
        runCurrent()
        scheduler.emit(
            DownloadWorkState(
                workId = "round2-retry-2",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        val secondTerminal = manager.state.value.phase as UpdatePhase.DownloadFailed
        assertTrue("手动 retry 不重置强制失败计数，第二轮终态应允许退出", secondTerminal.escapeAllowed)
        assertNull(store.retry)
    }

    @Test
    fun enqueueFailureUsesRetryBudgetAndEndsInTerminalFailure() = runTest {
        val target = info("0.1.7")
        val store = FakeStore()
        val scheduler = FakeScheduler().apply {
            throwOnEnqueue = true
            nextWorkId = "never-submitted"
        }
        val manager = manager(
            scope = testScope(this),
            store = store,
            source = FakeSource(mutableListOf(Result.success(target))),
            scheduler = scheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 1,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
            ),
        )
        manager.checkNow()
        advanceUntilIdle()
        manager.startDownload()
        advanceUntilIdle()

        assertTrue(manager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull("重试预算耗尽后应清理持久化计划", store.retry)
        assertEquals("仅应安排一次自动重试", 1, scheduler.delayedRequests.size)
        assertTrue("入队失败的任务不得进入已提交列表", scheduler.submittedWorkIds.isEmpty())
    }

    // ── 0.14.0 M3 冷启动立即暂停 ─────────────────────────────────

    @Test
    fun coldStartPauseWaitsForFirstDownloadingWorkState() = runTest {
        val store = FakeStore()
        val scheduler = FakeScheduler()
        val notifier = FakeNotifier()
        val manager = manager(
            scope = testScope(this),
            store = store,
            scheduler = scheduler,
            notifier = notifier,
        )

        // 冷启动广播早于首个 WorkState：Init 完成后暂停先被缓冲，UI 保持 Idle，不静默丢失。
        manager.pauseDownload()
        runCurrent()
        assertTrue(manager.state.value.phase is UpdatePhase.Idle)
        assertNull(store.paused)
        assertTrue(notifier.pausedNotifications.isEmpty())

        val target = info("0.1.7")
        scheduler.emit(
            DownloadWorkState(
                workId = "cold-work",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 40L,
                totalBytes = 100L,
                bytesPerSecond = 10L,
                etaSeconds = 6L,
                info = target,
            ),
        )
        runCurrent()

        val phase = manager.state.value.phase as UpdatePhase.Downloading
        assertTrue("首个 RUNNING 到达后应自动应用缓冲的暂停", phase.paused)
        assertEquals("0.1.7", phase.info.versionName)
        assertEquals(40L, phase.downloadedBytes)
        assertEquals(100L, phase.totalBytes)
        assertEquals(0L, phase.bytesPerSecond)
        assertEquals(-1L, phase.etaSeconds)
        assertEquals("应取消冷启动恢复出来的下载 Work", listOf("cold-work"), scheduler.cancelledWorkIds)
        assertNotNull("暂停应持久化 PausedDownload 快照", store.paused)
        assertEquals(40L, store.paused?.downloadedBytes)
        assertEquals(1, notifier.pausedNotifications.size)
        assertEquals(40L, notifier.pausedNotifications.single().second)
    }

    @Test
    fun restoredRetryReconcilesExistingWorkInfo() = runTest {
        val now = 1_700_000_000_000L
        val target = info("0.1.7")

        // WAITING：接管已有延迟任务，不重新入队。
        val waitingState = retryState(
            target = target,
            retryNumber = 1,
            nextRetryAtMillis = now + 2_000L,
            updatedAtMillis = now,
        ).copy(workId = "existing-retry")
        val waitingStore = FakeStore().apply { retry = waitingState }
        val waitingScheduler = FakeScheduler().apply {
            existingWorkState = DownloadWorkState(
                workId = "existing-retry",
                status = DownloadWorkState.Status.WAITING,
                info = target,
            )
        }
        val waitingManager = manager(
            scope = testScope(this),
            store = waitingStore,
            scheduler = waitingScheduler,
            now = now,
        )
        runCurrent()
        assertTrue("已有 WAITING 时应接管而非 REPLACE 重排", waitingScheduler.delayedRequests.isEmpty())
        assertTrue(waitingScheduler.submittedWorkIds.isEmpty())
        assertEquals(waitingState, waitingStore.retry)
        waitingScheduler.emit(
            DownloadWorkState(
                workId = "existing-retry",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 30L,
                totalBytes = 100L,
                info = target,
            ),
        )
        runCurrent()
        val waitingPhase = waitingManager.state.value.phase as UpdatePhase.Downloading
        assertEquals(30L, waitingPhase.downloadedBytes)
        assertEquals(1, waitingPhase.autoRetryNumber)

        // RUNNING：接管已有重试为当前下载并保留进度/重试序号。
        val runningStore = FakeStore().apply {
            retry = retryState(
                target = target,
                retryNumber = 2,
                nextRetryAtMillis = now + 2_000L,
                updatedAtMillis = now,
            ).copy(workId = "existing-running")
        }
        val runningScheduler = FakeScheduler().apply {
            nextWorkId = "next-retry"
            existingWorkState = DownloadWorkState(
                workId = "existing-running",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 40L,
                totalBytes = 100L,
                bytesPerSecond = 12L,
                etaSeconds = 5L,
                info = target,
            )
        }
        val runningManager = manager(
            scope = testScope(this),
            store = runningStore,
            scheduler = runningScheduler,
            now = now,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
            ),
        )
        runCurrent()
        assertTrue("已有 RUNNING 时应接管而非重排/取消", runningScheduler.delayedRequests.isEmpty())
        val runningPhase = runningManager.state.value.phase as UpdatePhase.Downloading
        assertEquals(40L, runningPhase.downloadedBytes)
        assertEquals(2, runningPhase.autoRetryNumber)
        assertEquals(12L, runningPhase.bytesPerSecond)
        assertEquals(2, runningStore.retry?.autoRetryNumber)

        // 接管后的 RUNNING 失败应按当前重试槽位结算；预算已满则进入终态。
        runningScheduler.emit(
            DownloadWorkState(
                workId = "existing-running",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            ),
        )
        advanceUntilIdle()
        assertTrue(runningManager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull("已有 RUNNING 失败后不应重置预算", runningStore.retry)
        assertTrue("预算已满时不得再调度重试", runningScheduler.delayedRequests.isEmpty())

        // FAILED：按当前 retryNumber 推进到下一次（而不是重排同一槽位）。
        val failedStore = FakeStore().apply {
            retry = retryState(
                target = target,
                retryNumber = 1,
                nextRetryAtMillis = now + 2_000L,
                updatedAtMillis = now,
            ).copy(workId = "failed-retry")
        }
        val failedScheduler = FakeScheduler().apply {
            existingWorkState = DownloadWorkState(
                workId = "failed-retry",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            )
        }
        val failedManager = manager(
            scope = testScope(this),
            store = failedStore,
            scheduler = failedScheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
            ),
            now = now,
        )
        runCurrent()
        assertEquals("已有 FAILED 应结算当前槽位并推进到第 2 次", 2, failedStore.retry?.autoRetryNumber)
        assertEquals(1, failedScheduler.delayedRequests.size)
        assertTrue(failedManager.state.value.phase !is UpdatePhase.DownloadFailed)

        // FAILED 且预算耗尽：直接终态并清理。
        val exhaustedStore = FakeStore().apply {
            retry = retryState(
                target = target,
                retryNumber = 2,
                nextRetryAtMillis = now + 2_000L,
                updatedAtMillis = now,
            ).copy(workId = "exhausted-retry")
        }
        val exhaustedScheduler = FakeScheduler().apply {
            existingWorkState = DownloadWorkState(
                workId = "exhausted-retry",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            )
        }
        val exhaustedManager = manager(
            scope = testScope(this),
            store = exhaustedStore,
            scheduler = exhaustedScheduler,
            now = now,
        )
        advanceUntilIdle()
        assertTrue(exhaustedManager.state.value.phase is UpdatePhase.DownloadFailed)
        assertNull(exhaustedStore.retry)
        assertTrue("FAILED 结算耗尽后不得再入队", exhaustedScheduler.delayedRequests.isEmpty())

        // 新槽位已持久化但尚未绑定 workId：旧 Work 的 FAILED 不得被结算到新槽位。
        val unboundStore = FakeStore().apply {
            retry = retryState(
                target = target,
                retryNumber = 2,
                nextRetryAtMillis = now + 2_000L,
                updatedAtMillis = now,
            ) // workId = null（新槽位尚未入队绑定）
        }
        val unboundScheduler = FakeScheduler().apply {
            nextWorkId = "new-slot-work"
            existingWorkState = DownloadWorkState(
                workId = "old-failed",
                status = DownloadWorkState.Status.FAILED,
                failure = UpdateFailure.Network,
                info = target,
            )
        }
        val unboundManager = manager(
            scope = testScope(this),
            store = unboundStore,
            scheduler = unboundScheduler,
            config = testConfig.copy(
                downloadAutoRetryMaxRetries = 2,
                downloadAutoRetryBaseDelayMs = 0L,
                downloadAutoRetryMaxDelayMs = 0L,
            ),
            now = now,
        )
        advanceUntilIdle()
        assertTrue("旧 FAILED 不得让未绑定新槽位直接终态", unboundManager.state.value.phase !is UpdatePhase.DownloadFailed)
        assertEquals("应重排当前槽位而不是推进预算", 2, unboundStore.retry?.autoRetryNumber)
        assertEquals(1, unboundScheduler.delayedRequests.size)
        assertTrue(unboundScheduler.cancelledWorkIds.contains("old-failed"))
        assertEquals("new-slot-work", unboundStore.retry?.workId)
    }

}
