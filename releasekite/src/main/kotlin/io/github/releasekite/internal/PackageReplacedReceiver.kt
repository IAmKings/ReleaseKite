package io.github.releasekite.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.releasekite.core.InstallOutcome
import io.github.releasekite.core.InstallOutcomeKind

/**
 * 0.7.0：系统完成本应用覆盖安装后广播 `ACTION_MY_PACKAGE_REPLACED`，记录一次安装成功结果。
 * 新进程可能尚未初始化 Manager，因此只持久化结果；下次 onAppEntered/onAppResumed 消费。
 */
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val appContext = context.applicationContext
        runInstallOutcomeAsync {
            val store = SharedPrefsUpdateStore(appContext)
            // 只有 ReleaseKite 记录过待安装/已拉起安装标记时才归因；Play 商店等外部自更新不得误报 SUCCESS。
            val version = store.installerLaunchedVersion
                ?: store.downloadedVersion
                ?: return@runInstallOutcomeAsync
            store.savePendingInstallOutcome(
                InstallOutcome(
                    versionName = version,
                    kind = InstallOutcomeKind.SUCCESS,
                ),
            )
            runCatching { AndroidUpdateNotifier(appContext).cancelDownloadComplete() }
        }
    }
}
