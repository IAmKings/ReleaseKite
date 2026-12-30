package io.github.releasekite.internal

import android.app.Application
import android.os.Build
import android.provider.Settings
import io.github.releasekite.core.InstallResult
import io.github.releasekite.core.UpdateInstallMode
import java.io.File
import kotlinx.coroutines.runBlocking
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers

/**
 * [AndroidUpdateInstaller] 安装授权设置页的 API 版本守卫回归（三方深审 P2）。
 *
 * `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` 仅 API 26+：低版本应直接 no-op，
 * 不能启动不存在的 Activity（InlinedApi 常量在低版本运行时会被内联进代码，风险真实存在）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUpdateInstallerTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    private var originalSdk: Int = Build.VERSION.SDK_INT

    @After
    fun restoreSdk() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
    }

    @Test
    fun openInstallPermissionSettingsIsNoOpBelowApi26() {
        val installer = AndroidUpdateInstaller(application)

        withSdkInt(Build.VERSION_CODES.LOLLIPOP_MR1) {
            installer.openInstallPermissionSettings()
            assertNull(
                "API < 26 不应启动不存在的「安装未知应用」设置页",
                shadowOf(application).nextStartedActivity,
            )
        }
    }

    @Test
    fun openInstallPermissionSettingsStartsSettingsFromApi26() {
        val installer = AndroidUpdateInstaller(application)

        withSdkInt(Build.VERSION_CODES.O) {
            installer.openInstallPermissionSettings()
            val intent = shadowOf(application).nextStartedActivity
            assertNotNull("API >= 26 应打开安装授权设置页", intent)
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.action)
            assertEquals("package:${application.packageName}", intent.data.toString())
        }
    }

    @Test
    fun packageInstallerModeRequiresInstallPermissionBeforeSession() = runBlocking {
        val shadowPm = shadowOf(application.packageManager)
        shadowPm.setCanRequestPackageInstalls(false)
        val installer = AndroidUpdateInstaller(application, UpdateInstallMode.PACKAGE_INSTALLER)
        val apk = File(application.cacheDir, "pkg-mode.apk").apply { writeBytes(ByteArray(16)) }

        assertEquals(InstallResult.PermissionRequired, installer.install(apk, "2.0.0"))
    }

    @Test
    fun missingInstallPermissionReturnsPermissionRequiredAndLogsWarning() = runBlocking {
        val shadowPm = shadowOf(application.packageManager)
        shadowPm.setCanRequestPackageInstalls(false)
        val installer = AndroidUpdateInstaller(application, UpdateInstallMode.PACKAGE_INSTALLER)
        val apk = File(application.cacheDir, "legacy-permission.apk").apply {
            writeBytes(ByteArray(16))
        }
        ShadowLog.clear()

        val result = installer.install(apk, "2.0.0")

        assertEquals(InstallResult.PermissionRequired, result)
        assertTrue(
            "缺少安装权限必须输出可定位的 ReleaseKite 警告日志：${ShadowLog.getLogs()}",
            ShadowLog.getLogs().any {
                it.tag == "ReleaseKite" && it.msg.contains("REQUEST_INSTALL_PACKAGES")
            },
        )
    }

    @Test
    fun packageInstallerModeStartsSessionAndReturnsLaunched() = runBlocking {
        val shadowPm = shadowOf(application.packageManager)
        shadowPm.setCanRequestPackageInstalls(true)
        val installer = AndroidUpdateInstaller(application, UpdateInstallMode.PACKAGE_INSTALLER)
        val apk = File(application.cacheDir, "pkg-session-test.apk").apply {
            writeBytes(ByteArray(1024) { 7 })
        }

        val result = installer.install(apk, "2.0.0")

        assertEquals(InstallResult.Launched, result)
    }

    private fun withSdkInt(sdk: Int, block: () -> Unit) {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        try {
            block()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
        }
    }
}
