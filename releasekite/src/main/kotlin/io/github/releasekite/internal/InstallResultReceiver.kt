package io.github.releasekite.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import io.github.releasekite.core.InstallOutcome
import io.github.releasekite.core.InstallOutcomeKind

/**
 * 0.7.0：PackageInstaller 提交状态广播接收器（PendingIntent 显式回调）。
 *
 * - `STATUS_PENDING_USER_ACTION`：启动系统确认安装 Activity（Intent.EXTRA_INTENT），不落结果；
 * - 成功/用户取消/Play Protect 拦截/其它失败：映射为 [InstallOutcomeKind] 并写入
 *   [SharedPrefsUpdateStore.savePendingInstallOutcome]，由 UpdateManager 在回前台/冷启动时消费。
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirm) }
            }
            return
        }
        val appContext = context.applicationContext
        val versionFromIntent = intent.getStringExtra(EXTRA_VERSION_NAME)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val kind = installOutcomeKindForStatus(status)
        runInstallOutcomeAsync {
            val store = SharedPrefsUpdateStore(appContext)
            val version = versionFromIntent
                ?.takeIf { it.isNotBlank() }
                ?: store.installerLaunchedVersion
                ?: store.downloadedVersion
                ?: return@runInstallOutcomeAsync
            store.savePendingInstallOutcome(
                InstallOutcome(
                    versionName = version,
                    kind = kind,
                    message = message,
                ),
            )
            runCatching { AndroidUpdateNotifier(appContext).cancelProgress() }
            if (kind == InstallOutcomeKind.SUCCESS) {
                runCatching { AndroidUpdateNotifier(appContext).cancelDownloadComplete() }
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "io.github.releasekite.action.INSTALL_STATUS"
        const val EXTRA_VERSION_NAME = "io.github.releasekite.extra.INSTALL_VERSION"

        /** PackageInstaller 状态码 → 稳定安装结果分类（供接收器与单测共用）。 */
        internal fun installOutcomeKindForStatus(status: Int): InstallOutcomeKind = when (status) {
            PackageInstaller.STATUS_SUCCESS -> InstallOutcomeKind.SUCCESS
            PackageInstaller.STATUS_FAILURE_ABORTED -> InstallOutcomeKind.CANCELLED
            PackageInstaller.STATUS_FAILURE_BLOCKED -> InstallOutcomeKind.BLOCKED
            PackageInstaller.STATUS_PENDING_USER_ACTION -> InstallOutcomeKind.UNKNOWN
            else -> InstallOutcomeKind.FAILED
        }
    }
}
