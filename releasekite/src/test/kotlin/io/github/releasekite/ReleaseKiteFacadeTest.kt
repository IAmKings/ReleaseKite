package io.github.releasekite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.releasekite.core.ApkValidator
import io.github.releasekite.core.DownloadNetworkPolicy
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.DownloadWorkState
import io.github.releasekite.core.InstallResult
import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateInstallMode
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdatePhase
import io.github.releasekite.core.UpdateInstaller
import io.github.releasekite.core.UpdateSource
import io.github.releasekite.internal.AndroidUpdateEnvironment
import io.github.releasekite.internal.AndroidUpdateInstaller
import io.github.releasekite.internal.SharedPrefsUpdateStore
import io.github.releasekite.internal.ReleaseKiteForegroundTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * [ReleaseKite] 门面回归（契约 §2）：
 * - `initialize` 幂等：重复调用返回同一 [io.github.releasekite.core.UpdateManager]；
 * - 读取宿主 PackageManager 的 versionName（替代 BuildConfig 编译期版本）；
 * - 默认 User-Agent 注入库版本 + 宿主包名，且只覆盖 core 默认值；
 * - `onForeground()/onBackground()` 只更新进程内前台标记（驱动下游
 *   [AndroidUpdateEnvironment.isAppForeground]）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseKiteFacadeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetForegroundTracker() {
        // 引用计数与 facade 单例都是进程级：与其他测试类互相隔离（Robolectric 共用 sandbox classloader）。
        ReleaseKiteForegroundTracker.reset()
        ReleaseKite.resetForTests()
    }

    @After
    fun clearSingleton() {
        ReleaseKite.resetForTests()
    }

    @Test
    fun initializeIsIdempotentAndReadsHostVersion() {
        // 门面默认实现包含 WorkManagerUpdateDownloadScheduler，需先初始化测试 WorkManager。
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }

        val manager = ReleaseKite.initialize(
            context,
            ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
        )

        assertTrue(ReleaseKite.isInitialized())
        assertSame(manager, ReleaseKite.manager)
        // 幂等：第二次 initialize（即使 config 不同）返回首次实例。
        assertSame(
            manager,
            ReleaseKite.initialize(context, ReleaseKiteConfig(repository = "someone/else")),
        )

        // 版本读取：与 PackageManager 当前安装信息一致。
        val packageVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        assertEquals(packageVersion, manager.state.value.currentVersionName)

        // 默认 UA：ReleaseKite/<libVersion> (<package>)。
        assertEquals(
            "ReleaseKite/${BuildConfig.RELEASEKITE_VERSION} (${context.packageName})",
            manager.config.userAgent,
        )

        // 前后台标记：门面只维护 tracker，不驱动 Manager.onAppResumed()。
        val environment = AndroidUpdateEnvironment(context)
        ReleaseKite.onForeground()
        assertTrue(environment.isAppForeground)
        ReleaseKite.onBackground()
        assertFalse(environment.isAppForeground)
    }

    @Test
    fun initializeAcceptsCustomUpdateSource() {
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        val called = CompletableDeferred<Unit>()
        val customSource = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
                called.complete(Unit)
                return Result.failure(UpdateException(UpdateFailure.Network))
            }
        }
        val manager = ReleaseKite.initialize(
            context,
            ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
            updateSource = customSource,
        )
        manager.checkNow()
        runBlocking {
            withTimeout(5_000L) { called.await() }
        }
    }

    @Test
    fun initializeUsesInjectedDownloadSchedulerAndForwardsCustomSourceSettings() = runBlocking {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionName = "1.0.0"
            versionCode = 1
        }
        val scheduler = object : UpdateDownloadScheduler {
            @Volatile
            var request: DownloadRequest? = null

            override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) {
                this.request = request
                onRequestId("custom-scheduler-work")
            }

            override fun observe(): Flow<DownloadWorkState> = emptyFlow()

            override fun cancel(workId: String?) = Unit
        }
        val source = object : UpdateSource {
            override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> =
                Result.success(
                    UpdateInfo(
                        versionName = "9.9.9",
                        tagName = "v9.9.9",
                        title = "Custom source update",
                        notes = "",
                        publishedAt = null,
                        htmlUrl = "https://files.example.com/app",
                        apkUrl = "https://files.example.com/app.apk",
                        apkSizeBytes = 1L,
                        sha256 = "a".repeat(64),
                        sha256Url = null,
                    ),
                )
        }
        val manager = ReleaseKite.initialize(
            context,
            ReleaseKiteConfig(
                repository = "releasekite/ReleaseKite",
                downloadNetworkPolicy = DownloadNetworkPolicy.UNMETERED_ONLY,
                downloadHostAllowlist = setOf("Files.Example.com"),
            ),
            updateSource = source,
            downloadScheduler = scheduler,
        )
        manager.checkNow()
        try {
            withTimeout(5_000L) {
                while (manager.state.value.phase !is UpdatePhase.Available) delay(10)
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(
                "phase=${manager.state.value.phase}, current=${manager.state.value.currentVersionName}",
                e,
            )
        }
        manager.startDownload()
        withTimeout(5_000L) {
            while (scheduler.request == null) delay(10)
        }
        val request = scheduler.request!!
        assertEquals(DownloadNetworkPolicy.UNMETERED_ONLY, request.networkPolicy)
        assertEquals(setOf("files.example.com"), request.downloadHostAllowlist)
        manager.pauseDownload()
    }

    @Test
    fun initializeAcceptsHttpsReleasesApiBase() {
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        val manager = ReleaseKite.initialize(
            context,
            ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
            releasesApiBase = "https://127.0.0.1:1/custom/releases",
        )
        manager.checkNow()
        runBlocking {
            withTimeout(8_000L) {
                while (manager.state.value.phase !is UpdatePhase.CheckFailed) delay(10)
            }
        }
        val phase = manager.state.value.phase as UpdatePhase.CheckFailed
        assertTrue("自定义 API base 连接失败应为 Network：${phase.failure}", phase.failure is UpdateFailure.Network)
    }

    @Test
    fun createUsesInjectedCustomInstallerWithVersionName() = runBlocking {
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionName = "1.0.0"
            versionCode = 1
        }
        val store = SharedPrefsUpdateStore(context)
        val apk = File(context.cacheDir, "facade-custom-installer.apk").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(16))
        }
        val version = "999.0.0"
        val info = UpdateInfo(
            versionName = version,
            tagName = "v$version",
            title = "Facade test",
            notes = "",
            publishedAt = null,
            htmlUrl = "",
            apkUrl = "",
            apkSizeBytes = 16L,
            sha256 = null,
            sha256Url = null,
        )
        store.saveCached(info)
        store.downloadedVersion = version
        store.downloadedApkPath = apk.absolutePath
        store.installerLaunchedVersion = null
        store.installerLaunchedVersionCode = null
        val installed = CountDownLatch(1)
        var installedVersion: String? = null
        val customInstaller = object : UpdateInstaller {
            override fun canInstallPackages(): Boolean = true
            override suspend fun install(apk: File): InstallResult = InstallResult.Launched
            override suspend fun install(apk: File, versionName: String): InstallResult {
                installedVersion = versionName
                installed.countDown()
                return InstallResult.Launched
            }
            override fun openInstallPermissionSettings() = Unit
        }
        try {
            val manager = ReleaseKite.create(
                appContext = context,
                config = ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
                customSource = null,
                releasesApiBase = null,
                customInstaller = customInstaller,
                validator = object : ApkValidator {
                    override fun validate(apk: File): UpdateFailure? = null
                },
            )
            manager.installDownloadedIfReady()
            assertTrue("自定义安装器应被 facade 注入并调用", installed.await(3, TimeUnit.SECONDS))
            assertEquals(version, installedVersion)
        } finally {
            store.downloadedVersion = null
            store.downloadedApkPath = null
            store.installerLaunchedVersion = null
            store.installerLaunchedVersionCode = null
            store.clearCache()
        }
    }

    @Test
    fun defaultInstallerUsesConfiguredInstallMode() {
        val legacy = ReleaseKite.buildInstaller(
            context,
            ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
        ) as AndroidUpdateInstaller
        assertEquals(UpdateInstallMode.LEGACY_INTENT, legacy.installMode)

        val packageInstaller = ReleaseKite.buildInstaller(
            context,
            ReleaseKiteConfig(
                repository = "releasekite/ReleaseKite",
                installMode = UpdateInstallMode.PACKAGE_INSTALLER,
            ),
        ) as AndroidUpdateInstaller
        assertEquals(UpdateInstallMode.PACKAGE_INSTALLER, packageInstaller.installMode)
    }
}
