package io.github.releasekite.internal

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import io.github.releasekite.core.InstallResult
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInstallMode
import io.github.releasekite.core.UpdateInstaller
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 系统安装器封装（契约 §2）：
 * - Android 8+ 需要 `canRequestPackageInstalls()`（REQUEST_INSTALL_PACKAGES + 用户授权）；
 * - 通过 FileProvider（authority `${packageName}.releasekite.updates`）把
 *   `cacheDir/releasekite/updates` 下的 APK 以 content:// 交给系统安装器；
 * - `install()` 是 suspend 且**实现内部切 Main**（契约 §1.8）：
 *   Manager 不再负责线程切换，`startActivity` 必须在主线程发起。
 */
class AndroidUpdateInstaller(
    context: Context,
    internal val installMode: UpdateInstallMode = UpdateInstallMode.LEGACY_INTENT,
) : UpdateInstaller {

    private val appContext = context.applicationContext

    private val authority = "${appContext.packageName}.releasekite.updates"
    private val permissionWarningLogged = AtomicBoolean(false)

    override fun canInstallPackages(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val granted = runCatching {
            appContext.packageManager.canRequestPackageInstalls()
        }.getOrElse {
            Log.w(TAG, "读取“安装未知应用”权限状态失败", it)
            false
        }
        if (!granted) {
            warnPermissionOnce(
                "缺少 REQUEST_INSTALL_PACKAGES 或未开启“安装未知应用”授权：无法拉起系统安装器；" +
                    "请引导用户调用 openInstallPermissionSettings() 授权（下载/校验不受影响）",
            )
        }
        return granted
    }

    override suspend fun install(apk: File): InstallResult = install(apk, versionName = "")

    override suspend fun install(apk: File, versionName: String): InstallResult = when (installMode) {
        UpdateInstallMode.LEGACY_INTENT -> installLegacy(apk)
        UpdateInstallMode.PACKAGE_INSTALLER -> installWithPackageInstaller(apk, versionName)
    }

    private suspend fun installLegacy(apk: File): InstallResult = withContext(Dispatchers.Main) {
        if (!canInstallPackages()) return@withContext InstallResult.PermissionRequired
        try {
            val uri: Uri = FileProvider.getUriForFile(appContext, authority, apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            InstallResult.Launched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "拉起系统安装器失败（请检查 REQUEST_INSTALL_PACKAGES 与 FileProvider 配置）", e)
            InstallResult.Failed(UpdateFailure.InstallFailed)
        }
    }

    /**
     * 0.7.0：通过 PackageInstaller 会话提交安装；状态结果由 [InstallResultReceiver] 接收并持久化。
     * 提交成功后返回 [InstallResult.Launched]，实际成功/取消/拦截/失败通过待消费结果异步通知 Manager。
     */
    @SuppressLint("InlinedApi")
    private suspend fun installWithPackageInstaller(apk: File, versionName: String): InstallResult {
        if (!canInstallPackages()) return InstallResult.PermissionRequired
        return withContext(Dispatchers.IO) {
            try {
                val installer = appContext.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL,
                ).apply {
                    setSize(apk.length())
                    setInstallLocation(PackageInfo.INSTALL_LOCATION_AUTO)
                }
                val sessionId = installer.createSession(params)
                try {
                    installer.openSession(sessionId).use { session ->
                        session.openWrite(SESSION_APK_NAME, 0L, apk.length()).use { output ->
                            apk.inputStream().use { input -> input.copyTo(output) }
                            session.fsync(output)
                        }
                        val statusIntent = Intent(appContext, InstallResultReceiver::class.java).apply {
                            action = InstallResultReceiver.ACTION_INSTALL_STATUS
                            putExtra(InstallResultReceiver.EXTRA_VERSION_NAME, versionName)
                        }
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ) {
                            PendingIntent.FLAG_MUTABLE
                        } else {
                            0
                        }
                        val pending = PendingIntent.getBroadcast(
                            appContext,
                            sessionId,
                            statusIntent,
                            flags,
                        )
                        session.commit(pending.intentSender)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    runCatching { installer.abandonSession(sessionId) }
                    throw e
                }
                InstallResult.Launched
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "PackageInstaller 会话失败（请检查安装未知应用授权与系统限制）", e)
                InstallResult.Failed(UpdateFailure.InstallFailed)
            }
        }
    }

    /**
     * 打开「安装未知应用」授权设置页。
     *
     * [Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES] 从 API 26 起才有：低版本没有该设置页
     * （`canInstallPackages()` 在 API < 26 恒 true），直接 no-op，避免启动不存在的 Activity
     * 或触发 InlinedApi 误用（三方深审 P2）。
     */
    @SuppressLint("InlinedApi")
    override fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${appContext.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
            .onFailure { Log.w(TAG, "无法打开“安装未知应用”授权设置页", it) }
    }

    private fun warnPermissionOnce(message: String) {
        if (permissionWarningLogged.compareAndSet(false, true)) {
            Log.w(TAG, message)
        }
    }

    private companion object {
        const val TAG = "ReleaseKite"
        const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        const val SESSION_APK_NAME = "base.apk"
    }
}
