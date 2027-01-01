package io.github.releasekite.internal

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.releasekite.ReleaseKite
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.DownloadWorkState
import io.github.releasekite.core.PausedDownload
import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateManager
import io.github.releasekite.core.UpdatePhase
import io.github.releasekite.core.UpdateSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** 0.13.0：通知栏暂停/继续广播接收器与暂停通知联动。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadControlReceiverTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val notificationManager: NotificationManager
        get() = application.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        ReleaseKite.resetForTests()
        application.getSharedPreferences("releasekite_update", Context.MODE_PRIVATE)
            .edit().clear().commit()
        Shadows.shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notificationManager.cancelAll()
        Shadows.shadowOf(application.packageManager)
            .getInternalMutablePackageInfo(application.packageName).apply {
                versionName = "1.0.0"
                versionCode = 1
            }
    }

    @After
    fun tearDown() {
        ReleaseKite.resetForTests()
        notificationManager.cancelAll()
    }

    private fun info(version: String = "9.9.9") = UpdateInfo(
        versionName = version,
        tagName = "v$version",
        title = "Release $version",
        notes = "",
        publishedAt = null,
        htmlUrl = "https://github.com/releasekite/ReleaseKite/releases/tag/v$version",
        apkUrl = "https://github.com/releasekite/ReleaseKite/releases/download/v$version/app.apk",
        apkSizeBytes = 100L,
        sha256 = "a".repeat(64),
        sha256Url = null,
    )

    private class FixedSource(private val value: UpdateInfo) : UpdateSource {
        override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> =
            Result.success(value)
    }

    private class FakeScheduler : UpdateDownloadScheduler {
        val requests: MutableList<DownloadRequest> = mutableListOf()
        val cancelledWorkIds: MutableList<String?> = mutableListOf()
        private val current = MutableStateFlow(DownloadWorkState())
        override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) {
            requests += request
            onRequestId("work-${requests.size}")
        }
        override fun observe(): Flow<DownloadWorkState> = current
        override fun cancel(workId: String?) {
            cancelledWorkIds += workId
        }
        fun emit(state: DownloadWorkState) {
            current.value = state
        }
    }

    private fun initialize(scheduler: FakeScheduler = FakeScheduler()): UpdateManager =
        ReleaseKite.initialize(
            context = application,
            config = ReleaseKiteConfig(repository = "releasekite/ReleaseKite"),
            updateSource = FixedSource(info()),
            downloadScheduler = scheduler,
        )

    private suspend fun awaitPhase(
        manager: UpdateManager,
        predicate: (UpdatePhase) -> Boolean,
    ) {
        withTimeout(5_000L) {
            while (!predicate(manager.state.value.phase)) delay(10L)
        }
    }

    private fun pausedNotification() = Shadows.shadowOf(notificationManager)
        .getNotification(AndroidUpdateNotifier.PAUSED_NOTIFICATION_ID)

    @Test
    fun receiverIgnoresUnknownActionsAndIsSafeWithoutInitialization() {
        val receiver = DownloadControlReceiver()
        receiver.onReceive(application, Intent("unknown.action"))
        receiver.onReceive(application, Intent(DownloadControlReceiver.ACTION_PAUSE))
        receiver.onReceive(application, Intent(DownloadControlReceiver.ACTION_RESUME))
        assertFalse(ReleaseKite.isInitialized())
    }

    @Test
    fun receiverPauseAndResumeDriveManagerAndNotification() = runBlocking {
        val scheduler = FakeScheduler()
        val manager = initialize(scheduler)
        manager.checkNow()
        awaitPhase(manager) { it is UpdatePhase.Available }
        manager.startDownload()
        awaitPhase(manager) { it is UpdatePhase.Downloading && !it.paused }

        val receiver = DownloadControlReceiver()
        receiver.onReceive(application, Intent(DownloadControlReceiver.ACTION_PAUSE))
        awaitPhase(manager) { it is UpdatePhase.Downloading && it.paused }
        assertNotNull("暂停后应展示 4206 暂停通知", pausedNotification())

        // 重复点击暂停：幂等，不破坏暂停态。
        receiver.onReceive(application, Intent(DownloadControlReceiver.ACTION_PAUSE))
        assertTrue((manager.state.value.phase as UpdatePhase.Downloading).paused)

        receiver.onReceive(application, Intent(DownloadControlReceiver.ACTION_RESUME))
        awaitPhase(manager) { it is UpdatePhase.Downloading && !it.paused }
        withTimeout(5_000L) {
            while (scheduler.requests.size < 2) delay(10L)
        }
        assertNull("继续后应清除暂停通知", pausedNotification())
        assertEquals(2, scheduler.requests.size)
    }

    @Test
    fun coldStartResumeActionBeforeAsyncInitRestoresAndResumes() = runBlocking {
        SharedPrefsUpdateStore(application).savePausedDownload(
            PausedDownload(info(), downloadedBytes = 50L, totalBytes = 100L),
        )
        val scheduler = FakeScheduler()
        val manager = initialize(scheduler)

        // 模拟广播冷启动：Init 仍在异步队列时立刻点击「继续」。
        DownloadControlReceiver().onReceive(
            application,
            Intent(DownloadControlReceiver.ACTION_RESUME),
        )
        awaitPhase(manager) { it is UpdatePhase.Downloading && !it.paused }
        withTimeout(5_000L) {
            while (scheduler.requests.isEmpty()) delay(10L)
        }
        assertNull("恢复后应清除暂停通知", pausedNotification())
        assertEquals(1, scheduler.requests.size)
    }

    @Test
    fun coldStartPauseBeforeWorkStateIsNotLost() = runBlocking {
        val scheduler = FakeScheduler()
        val manager = initialize(scheduler)

        // 进程被通知广播冷启动：暂停先到，首个 RUNNING WorkState 尚未到达。
        DownloadControlReceiver().onReceive(
            application,
            Intent(DownloadControlReceiver.ACTION_PAUSE),
        )
        scheduler.emit(
            DownloadWorkState(
                workId = "cold-work",
                status = DownloadWorkState.Status.RUNNING,
                downloadedBytes = 40L,
                totalBytes = 100L,
                bytesPerSecond = 10L,
                etaSeconds = 6L,
                info = info(),
            ),
        )

        awaitPhase(manager) { it is UpdatePhase.Downloading && it.paused }
        val paused = manager.state.value.phase as UpdatePhase.Downloading
        assertEquals(40L, paused.downloadedBytes)
        assertEquals(100L, paused.totalBytes)
        assertTrue("缓冲的暂停应取消冷启动恢复出的 Work", scheduler.cancelledWorkIds.contains("cold-work"))
        withTimeout(5_000L) {
            while (pausedNotification() == null) delay(10L)
        }
        assertNotNull("暂停后应展示 4206 暂停通知", pausedNotification())
        withTimeout(5_000L) {
            while (SharedPrefsUpdateStore(application).pausedDownload() == null) delay(10L)
        }
    }
}
