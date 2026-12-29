package io.github.releasekite.internal

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.releasekite.ReleaseKite
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.DownloadWorkState
import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateSource
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPendingIntent

/**
 * 0.11.0 后台周期检查：调度参数/取消、周期 Worker、通知与跳过语义（Robolectric）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseKitePeriodicCheckTest {

    private lateinit var context: Application
    private val notificationManager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        runCatching { WorkManagerTestInitHelper.initializeTestWorkManager(context) }
        ReleaseKiteForegroundTracker.reset()
        ReleaseKite.resetForTests()
        SharedPrefsUpdateStore(context).apply {
            autoCheckEnabled = true
            channel = UpdateChannel.STABLE
        }
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Shadows.shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionName = "1.0.0"
            versionCode = 1
        }
        notificationManager.cancelAll()
    }

    @After
    fun tearDown() {
        ReleaseKite.resetForTests()
        ReleaseKiteForegroundTracker.reset()
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get(5, TimeUnit.SECONDS) }
    }

    private fun info(version: String) = UpdateInfo(
        versionName = version,
        tagName = "v$version",
        title = "Release $version",
        notes = "",
        publishedAt = null,
        htmlUrl = "https://github.com/owner/repo/releases/tag/v$version",
        apkUrl = "https://github.com/owner/repo/releases/download/v$version/app.apk",
        apkSizeBytes = 1L,
        sha256 = "a".repeat(64),
        sha256Url = null,
    )

    private class NoopScheduler : UpdateDownloadScheduler {
        override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) = Unit
        override fun observe(): Flow<DownloadWorkState> = emptyFlow()
        override fun cancel(workId: String?) = Unit
    }

    private class FixedSource(private val result: Result<UpdateInfo>) : UpdateSource {
        var calls: Int = 0
        override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> {
            calls++
            return result
        }
    }

    private fun initialize(source: UpdateSource) {
        ReleaseKite.initialize(
            context = context,
            config = ReleaseKiteConfig(repository = "owner/repo"),
            updateSource = source,
            downloadScheduler = NoopScheduler(),
        )
    }

    private fun awaitInfos(
        predicate: (List<WorkInfo>) -> Boolean,
    ): List<WorkInfo> {
        val workManager = WorkManager.getInstance(context)
        val deadline = System.currentTimeMillis() + 5_000L
        var infos = workManager
            .getWorkInfosForUniqueWork(PeriodicUpdateCheckScheduler.UNIQUE_WORK)
            .get(5, TimeUnit.SECONDS)
        while (!predicate(infos) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
            infos = workManager
                .getWorkInfosForUniqueWork(PeriodicUpdateCheckScheduler.UNIQUE_WORK)
                .get(5, TimeUnit.SECONDS)
        }
        return infos
    }

    @Test
    fun schedulePeriodicCheckRequiresInitializationAndMinimumInterval() {
        try {
            ReleaseKite.schedulePeriodicCheck(context, 60L)
            fail("未初始化时应拒绝调度周期检查")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("尚未初始化"))
        }
        initialize(FixedSource(Result.failure(IllegalStateException("unused"))))
        try {
            ReleaseKite.schedulePeriodicCheck(context, 14L)
            fail("小于 15 分钟应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("15"))
        }
    }

    @Test
    fun schedulePeriodicCheckAppliesIntervalConstraintsAndCanBeUpdated() {
        initialize(FixedSource(Result.failure(IllegalStateException("unused"))))

        ReleaseKite.schedulePeriodicCheck(context, 60L, unmeteredOnly = true)

        var info = awaitInfos { it.isNotEmpty() }.single()
        assertEquals(NetworkType.UNMETERED, info.constraints.requiredNetworkType)
        assertTrue(info.constraints.requiresBatteryNotLow())
        assertTrue(info.tags.contains(PeriodicUpdateCheckScheduler.TAG))
        assertEquals(
            TimeUnit.MINUTES.toMillis(60L),
            info.periodicityInfo?.repeatIntervalMillis,
        )

        ReleaseKite.schedulePeriodicCheck(context, 30L, unmeteredOnly = false)
        info = awaitInfos { infos ->
            infos.size == 1 &&
                infos.single().periodicityInfo?.repeatIntervalMillis == TimeUnit.MINUTES.toMillis(30L)
        }.single()
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertTrue(info.constraints.requiresBatteryNotLow())
    }

    @Test
    fun cancelPeriodicCheckCancelsUniqueWork() {
        initialize(FixedSource(Result.failure(IllegalStateException("unused"))))
        ReleaseKite.schedulePeriodicCheck(context, 60L)
        awaitInfos { it.isNotEmpty() }

        ReleaseKite.cancelPeriodicCheck(context)

        val infos = awaitInfos { infos ->
            infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }
        }
        assertTrue(infos.isNotEmpty())
        assertTrue(infos.all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun workerPostsUpdateAvailableNotificationWithoutInstallExtra() = runBlocking {
        val packageManager = Shadows.shadowOf(context.packageManager)
        val launcher = ComponentName(context, TestLauncherActivity::class.java)
        packageManager.addActivityIfNotPresent(launcher)
        packageManager.addIntentFilterForActivity(
            launcher,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
        initialize(FixedSource(Result.success(info("2.0.0"))))
        val worker = TestListenableWorkerBuilder<ReleaseKitePeriodicCheckWorker>(context).build()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Success)
        val notification = Shadows.shadowOf(notificationManager)
            .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID)
        assertNotNull(notification)
        assertEquals(
            "Update available",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(
            "Version 2.0.0 is available. Tap to view.",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertNotNull("更新可用通知必须有可点击的 PendingIntent", notification.contentIntent)
        val pending = Shadows.shadowOf(notification.contentIntent) as ShadowPendingIntent
        assertFalse(
            "发现新版本通知点击不得误带安装标记",
            pending.savedIntent.getBooleanExtra(AndroidUpdateNotifier.EXTRA_INSTALL_UPDATE, false),
        )
    }

    @Test
    fun workerCancelsAvailableNotificationWhenNoNewerVersion() = runBlocking {
        initialize(FixedSource(Result.success(info("1.0.0"))))
        AndroidUpdateNotifier(context).notifyUpdateAvailable(info("2.0.0"))
        assertNotNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
        val worker = TestListenableWorkerBuilder<ReleaseKitePeriodicCheckWorker>(context).build()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Success)
        assertNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
    }

    @Test
    fun workerSkipsNetworkWhenAutoCheckDisabled() = runBlocking {
        SharedPrefsUpdateStore(context).autoCheckEnabled = false
        val source = FixedSource(Result.success(info("2.0.0")))
        initialize(source)
        AndroidUpdateNotifier(context).notifyUpdateAvailable(info("2.0.0"))
        assertNotNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
        val worker = TestListenableWorkerBuilder<ReleaseKitePeriodicCheckWorker>(context).build()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(0, source.calls)
        assertNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
    }

    @Test
    fun workerWithoutInitializationIsNoOp() = runBlocking {
        val worker = TestListenableWorkerBuilder<ReleaseKitePeriodicCheckWorker>(context).build()

        val result = worker.doWork()

        assertTrue(result is ListenableWorker.Result.Success)
        assertNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
    }
}

class TestLauncherActivity : Activity()
