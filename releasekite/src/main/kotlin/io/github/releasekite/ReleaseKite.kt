package io.github.releasekite

import android.content.Context
import io.github.releasekite.core.GitHubUpdateSource
import io.github.releasekite.core.ApkValidator
import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateSource
import io.github.releasekite.core.UpdateInstaller
import io.github.releasekite.core.UpdateManager
import io.github.releasekite.internal.AndroidApkValidator
import io.github.releasekite.internal.AndroidUpdateEnvironment
import io.github.releasekite.internal.AndroidUpdateInstaller
import io.github.releasekite.internal.AndroidUpdateNotifier
import io.github.releasekite.internal.PeriodicUpdateCheckScheduler
import io.github.releasekite.internal.ReleaseKiteForegroundTracker
import io.github.releasekite.internal.SharedPrefsUpdateStore
import io.github.releasekite.internal.WorkManagerUpdateDownloadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * ReleaseKite Android 门面：按契约用默认实现组装 [UpdateManager]（进程内单例）。
 *
 * 生命周期约定：
 * - `Application.onCreate()`（或宿主自定义入口）调用一次 [initialize]；
 * - `onForeground()/onBackground()` 只维护下载完成时「自动拉起安装器 vs 发通知」需要的
 *   进程内前后台标记，**不会**驱动 `UpdateManager.onAppResumed()`；
 * - `onAppEntered()/onAppResumed()` 由 UI 层（`ReleaseKiteHost` 或宿主自己）按 Activity
 *   生命周期驱动，避免门面与 UI 重复触发同一状态机。
 */
object ReleaseKite {

    @Volatile
    private var instance: UpdateManager? = null

    /**
     * 初始化全局管理器；重复调用幂等（返回首次创建的实例，后续 config 被忽略）。
     *
     * 契约 §2：从 PackageManager 读取宿主版本名/版本号，默认 UA 注入库版本与宿主包名
     * （仅当 `config.userAgent` 仍是 core 默认值 `"ReleaseKite"` 时覆盖）。
     */
    fun initialize(context: Context, config: ReleaseKiteConfig): UpdateManager =
        initialize(context, config, updateSource = null, releasesApiBase = null, installer = null)

    /**
     * 初始化全局管理器，可注入自定义 [updateSource] 或覆盖 GitHub API base。
     *
     * - [updateSource] 非空时优先使用宿主提供的源（企业内网/Gitee/自建 JSON 等）；
     * - 否则使用 [GitHubUpdateSource]，[releasesApiBase] 为空时保持
     *   `https://api.github.com/repos/<repository>/releases`；非空时必须是 `https://` 开头，
     *   通常形如 `https://api.github.com/repos/owner/repo/releases` 或 GitHub Enterprise 对应路径；
     * - ETag 持久化复用同一个 [SharedPrefsUpdateStore] 实例；
     * - [downloadScheduler] 非空时替代默认 WorkManager 调度器/Worker，用于私有/鉴权源下载
     *   （公共/预签名源优先使用 `ReleaseKiteConfig.downloadHostAllowlist` + 内置 Worker）；
     * - 重复调用仍幂等（返回首次创建的实例，后续 config/source/base 被忽略）。
     */
    fun initialize(
        context: Context,
        config: ReleaseKiteConfig,
        updateSource: UpdateSource? = null,
        releasesApiBase: String? = null,
        installer: UpdateInstaller? = null,
        downloadScheduler: UpdateDownloadScheduler? = null,
    ): UpdateManager {
        // 幂等优先：已初始化后忽略本次参数（包括自定义源/API base）。
        instance?.let { return it }
        return synchronized(this) {
            instance ?: run {
                val normalizedBase = releasesApiBase?.let { base ->
                    require(base.isNotBlank() && base.startsWith("https://")) {
                        "releasesApiBase 必须是非空且以 https:// 开头的地址：$base"
                    }
                    base.trimEnd('/')
                }
                create(
                    appContext = context.applicationContext,
                    config = config,
                    customSource = updateSource,
                    releasesApiBase = normalizedBase,
                    customInstaller = installer,
                    customScheduler = downloadScheduler,
                ).also { instance = it }
            }
        }
    }

    /** 仅测试用：清理全局单例，隔离不同初始化场景的用例。 */
    internal fun resetForTests() {
        instance = null
    }

    /** 已初始化的全局管理器；未初始化时抛 [IllegalStateException]。 */
    val manager: UpdateManager
        get() = instance
            ?: error("ReleaseKite 尚未初始化：请先在 Application/入口处调用 ReleaseKite.initialize(context, config)")

    fun isInitialized(): Boolean = instance != null

    /**
     * 0.11.0：启用/更新后台周期检查（WorkManager 唯一周期任务）。
     *
     * 必须在 [initialize] 之后调用；Worker 复用当前全局 manager 的 source/config/store。
     * 默认仅非计量网络（Wi‑Fi/以太网）且电量不低时执行，最小间隔 15 分钟（系统省电策略可能延后）。
     * 检查发现可提示新版本时发「发现新版本」通知，点击打开宿主；灰度未命中/已取消/强制规则与
     * 前台检查一致（强制更新优先，仍会提示）。
     *
     * @param intervalMinutes 检查间隔（分钟），必须 >= [UpdateDefaults.MIN_PERIODIC_CHECK_INTERVAL_MINUTES]。
     * @param unmeteredOnly 是否仅在非计量网络执行（默认 true）；false 允许移动网络。
     */
    fun schedulePeriodicCheck(
        context: Context,
        intervalMinutes: Long,
        unmeteredOnly: Boolean = true,
    ) {
        require(intervalMinutes >= UpdateDefaults.MIN_PERIODIC_CHECK_INTERVAL_MINUTES) {
            "periodicCheck 间隔必须 >= ${UpdateDefaults.MIN_PERIODIC_CHECK_INTERVAL_MINUTES} 分钟：$intervalMinutes"
        }
        check(isInitialized()) {
            "ReleaseKite 尚未初始化：请先调用 ReleaseKite.initialize(...) 再启用后台周期检查"
        }
        PeriodicUpdateCheckScheduler.schedule(context.applicationContext, intervalMinutes, unmeteredOnly)
    }

    /** 0.11.0：取消后台周期检查（幂等；已发出的「发现新版本」通知保留，除非宿主自行清除）。 */
    fun cancelPeriodicCheck(context: Context) {
        PeriodicUpdateCheckScheduler.cancel(context.applicationContext)
    }

    /**
     * 宿主回到前台（引用计数 +1）：Worker 据此选择「直接拉起安装器」而不是发完成通知。
     *
     * 每个 Activity/窗口在 onStart 调用一次即可；多 Activity 重叠时计数保证不会因
     * 某个 Activity 先 onStop 而误判为后台（见 [ReleaseKiteForegroundTracker]）。
     */
    fun onForeground() {
        ReleaseKiteForegroundTracker.onForeground()
    }

    /** 宿主退到后台（引用计数 -1，clamp >= 0）：后台下载完成后改发点击安装通知。 */
    fun onBackground() {
        ReleaseKiteForegroundTracker.onBackground()
    }

    internal fun create(
        appContext: Context,
        config: ReleaseKiteConfig,
        customSource: UpdateSource?,
        releasesApiBase: String?,
        customInstaller: UpdateInstaller?,
        validator: ApkValidator = AndroidApkValidator(appContext),
        customScheduler: UpdateDownloadScheduler? = null,
    ): UpdateManager {
        val effectiveConfig = withDefaultUserAgent(appContext, config)
        val store = SharedPrefsUpdateStore(appContext)
        val source = customSource ?: GitHubUpdateSource(
            config = effectiveConfig,
            releasesApiBase = releasesApiBase
                ?: "https://api.github.com/repos/${effectiveConfig.repository}/releases",
            store = store,
        )
        return UpdateManager(
            config = effectiveConfig,
            environment = AndroidUpdateEnvironment(appContext),
            source = source,
            scheduler = customScheduler ?: WorkManagerUpdateDownloadScheduler(appContext),
            installer = customInstaller ?: buildInstaller(appContext, effectiveConfig),
            validator = validator,
            store = store,
            notifier = AndroidUpdateNotifier(appContext),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            clock = System::currentTimeMillis,
        )
    }

    /** 0.7.2：默认安装器装配与 config.installMode 对齐（internal 供同模块测试验证）。 */
    internal fun buildInstaller(context: Context, config: ReleaseKiteConfig): UpdateInstaller =
        AndroidUpdateInstaller(context, config.installMode)

    /** 宿主未显式覆盖 UA 时注入库版本与宿主包名，便于 GitHub 侧识别调用方。 */
    private fun withDefaultUserAgent(context: Context, config: ReleaseKiteConfig): ReleaseKiteConfig =
        if (config.userAgent == DEFAULT_USER_AGENT) {
            config.copy(
                userAgent = "ReleaseKite/${BuildConfig.RELEASEKITE_VERSION} (${context.packageName})",
            )
        } else {
            config
        }

    private const val DEFAULT_USER_AGENT = "ReleaseKite"
}
