package io.github.releasekite.internal

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.releasekite.core.UpdateInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** 0.6.1：通知栏进度文案的速度/ETA 展示（未知仅显示速度，无样本保持原百分比文案）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUpdateNotifierTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val notifier = AndroidUpdateNotifier(context)

    private val info = UpdateInfo(
        versionName = "1.7.0",
        tagName = "v1.7.0",
        title = "1.7.0",
        notes = "",
        publishedAt = null,
        htmlUrl = "https://github.com/releasekite/ReleaseKite/releases/tag/v1.7.0",
        apkUrl = "https://github.com/releasekite/ReleaseKite/releases/download/v1.7.0/releasekite-1.7.0.apk",
        apkSizeBytes = 70L * 1024 * 1024,
        sha256 = "d".repeat(64),
        sha256Url = null,
    )

    private fun contentText(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test
    fun progressNotificationShowsSpeedAndEta() {
        val notification = notifier.progressNotification(
            info = info,
            downloadedBytes = 35L * 1024 * 1024,
            totalBytes = 70L * 1024 * 1024,
            bytesPerSecond = 2L * 1024 * 1024,
            etaSeconds = 30L,
        )
        assertEquals("Version 1.7.0 · 50% · 2.0 MB/s · ETA 30s", contentText(notification))
    }

    @Test
    fun progressNotificationShowsOnlySpeedWhenEtaUnknown() {
        val notification = notifier.progressNotification(
            info = info,
            downloadedBytes = 35L * 1024 * 1024,
            totalBytes = 70L * 1024 * 1024,
            bytesPerSecond = 2L * 1024 * 1024,
            etaSeconds = -1L,
        )
        assertEquals("Version 1.7.0 · 50% · 2.0 MB/s", contentText(notification))
    }

    @Test
    fun progressNotificationKeepsPercentOnlyWithoutSpeedSample() {
        val notification = notifier.progressNotification(
            info = info,
            downloadedBytes = 35L * 1024 * 1024,
            totalBytes = 70L * 1024 * 1024,
        )
        assertEquals("Version 1.7.0 · 50%", contentText(notification))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun progressNotificationShowsChineseSpeedAndEta() {
        val notification = notifier.progressNotification(
            info = info,
            downloadedBytes = 35L * 1024 * 1024,
            totalBytes = 70L * 1024 * 1024,
            bytesPerSecond = 2L * 1024 * 1024,
            etaSeconds = 125L,
        )
        assertEquals("版本 1.7.0 · 50% · 2.0 MB/s · 剩余 2m 5s", contentText(notification))
    }

    @Test
    fun updateAvailableNotificationShowsVersionAndViewAction() {
        val notification = notifier.updateAvailableNotification(info)

        assertEquals(
            "Update available",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(
            "Version 1.7.0 is available. Tap to view.",
            contentText(notification),
        )
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun updateAvailableNotificationShowsChineseText() {
        val notification = notifier.updateAvailableNotification(info)

        assertEquals(
            "发现新版本",
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(
            "版本 1.7.0 已发布，点击查看。",
            contentText(notification),
        )
    }

    @Test
    fun missingPostNotificationsLogsWarningAndDoesNotCrash() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowLog.clear()
        val freshNotifier = AndroidUpdateNotifier(application)

        freshNotifier.notifyUpdateAvailable(info)

        val notificationManager = application.getSystemService(NotificationManager::class.java)
        assertNull(
            Shadows.shadowOf(notificationManager)
                .getNotification(AndroidUpdateNotifier.UPDATE_AVAILABLE_NOTIFICATION_ID),
        )
        assertTrue(
            "缺少通知权限必须输出可定位的 ReleaseKite 警告日志：${ShadowLog.getLogs()}",
            ShadowLog.getLogs().any {
                it.tag == "ReleaseKite" && it.msg.contains("POST_NOTIFICATIONS")
            },
        )
    }
}
