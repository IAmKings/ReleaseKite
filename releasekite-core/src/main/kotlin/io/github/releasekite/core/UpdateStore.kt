package io.github.releasekite.core

/**
 * 更新检查的持久化状态：节流时间戳、缓存的最新版本、已取消（dismissed）版本、线路健康、
 * 待安装 APK 记录。
 *
 * 移植自 ZhiBox `UpdatePreferences.kt` 的 `UpdateStore` 接口；持久化实现（SharedPreferences）
 * 留在 Android 模块，core 只保留契约与测试/预览用的 [InMemoryUpdateStore]。
 *
 * 跨进程恢复相关字段（`downloaded*` / `installerLaunchedVersion` / `consumedWorkId`）
 * 是 [UpdateManager] 成功去重与安装恢复的关键（回归提交 6110dfc）。
 */
interface UpdateStore {
    var lastSuccessAtMillis: Long
    var lastAttemptAtMillis: Long
    var dismissedVersion: String?

    /** 自动检查开关（默认 true；关闭后仅手动检查）。 */
    var autoCheckEnabled: Boolean

    /** 更新通道（默认 STABLE；BETA 接收 GitHub prerelease）。 */
    var channel: UpdateChannel

    /** 本地安装标识（随机 UUID；仅用于灰度分桶，不上报）。 */
    var installId: String

    fun cachedInfo(): UpdateInfo?
    fun saveCached(info: UpdateInfo)
    fun clearCache()

    /**
     * 最近一次成功拉取 API 响应携带的 ETag（按更新通道隔离）。
     *
     * 默认实现返回 null / 忽略写入，保证既有自定义 [UpdateStore] 源码与二进制兼容；
     * 实现后 [GitHubUpdateSource] 可在下一次检查发送 `If-None-Match`，收到 304 时复用缓存信息。
     */
    fun cachedEtag(channel: UpdateChannel): String? = null

    /** 保存/清除 ETag；`etag` 为 null 或空白表示该通道当前没有可用 ETag。 */
    fun saveCachedEtag(channel: UpdateChannel, etag: String?) {}

    /** 缓存是否包含灰度/强制元数据（旧缓存为 false，不能用于灰度/强制判断）。 */
    val cachedMetaKnown: Boolean

    /** 缓存写入时间（0=旧缓存/未知）；用于强制缓存的过期校验。 */
    val cachedAtMillis: Long

    /** 下载线路健康统计（本地，不上报）。 */
    fun routeHealth(): Map<String, RouteHealth>
    fun updateRouteHealth(health: Map<String, RouteHealth>)

    /** 后台下载完成、等待安装的 APK（跨进程恢复用）。 */
    var downloadedVersion: String?
    var downloadedApkPath: String?

    /** 已经拉起过系统安装器的版本（防止用户取消安装后重启又自动拉起）。 */
    var installerLaunchedVersion: String?

    /**
     * 拉起系统安装器时的 versionCode（[installerLaunchedVersion] 的配套字段）。
     *
     * 应用回到前台或冷启动时与 [UpdateEnvironment.currentVersionCode] 比对：变化即视为
     * 安装成功并清理标记；未变化则进入 [UpdatePhase.InstallNotCompleted]，避免把
     * 「Intent 已发出」误当成「安装已完成」（Play Protect 拦截等场景）。
     */
    var installerLaunchedVersionCode: Long?

    /**
     * 一次性记录「已拉起安装器」的版本名与拉起时的 versionCode。
     *
     * 默认实现分两步写；SharedPreferences 实现会合并为一次 commit，避免两份标记
     * 只落盘一半导致安装结果判定错位。
     */
    fun markInstallerLaunched(version: String, versionCode: Long) {
        installerLaunchedVersion = version
        installerLaunchedVersionCode = versionCode
    }

    /** 已经消费过的下载任务 id（防止重启后重复消费 SUCCEEDED，回归提交 6110dfc）。 */
    var consumedWorkId: String?

    /**
     * 0.7.0：平台安装器结果回调写入的待消费结果（PackageInstaller 状态 / MY_PACKAGE_REPLACED）。
     * 默认实现不持久化，旧自定义 [UpdateStore] 无需改动。
     */
    fun pendingInstallOutcome(): InstallOutcome? = null

    /** 保存/清除待消费安装结果；`null` 表示清除。 */
    fun savePendingInstallOutcome(outcome: InstallOutcome?) {}

    /**
     * 0.8.0 暂停快照（目标版本 + 进度）；默认实现不持久化，旧自定义 Store 无需改动，
     * Manager 仍保留进程内快照。
     */
    fun pausedDownload(): PausedDownload? = null

    /** 保存/清除暂停快照；`null` 表示清除。 */
    fun savePausedDownload(paused: PausedDownload?) {}

    /**
     * 0.14.0：下载自动重试计划（目标、通道、当前自动重试序号与下次重试时间）。
     *
     * 默认实现不持久化，旧自定义 [UpdateStore] 无需改动；未实现时 Manager 只保留进程内状态。
     */
    fun downloadRetryState(): DownloadRetryState? = null

    /** 保存/清除自动重试计划；`null` 表示清除。 */
    fun saveDownloadRetryState(retry: DownloadRetryState?) {}
}

/**
 * 内存实现：测试 / Compose preview / 宿主自定义存储的起点。
 *
 * 全部字段可在构造时初始化；[saveCached] 会同时刷新 [cachedAtMillis] 并标记
 * [cachedMetaKnown] = true（等价 SharedPreferences 实现写入 `cached_meta_schema=2`）。
 */
class InMemoryUpdateStore(
    lastSuccessAtMillis: Long = 0L,
    lastAttemptAtMillis: Long = 0L,
    dismissedVersion: String? = null,
    autoCheckEnabled: Boolean = true,
    channel: UpdateChannel = UpdateChannel.STABLE,
    installId: String = DEFAULT_INSTALL_ID,
    cachedInfo: UpdateInfo? = null,
    cachedMetaKnown: Boolean = cachedInfo != null,
    cachedAtMillis: Long = 0L,
    routeHealth: Map<String, RouteHealth> = emptyMap(),
    downloadedVersion: String? = null,
    downloadedApkPath: String? = null,
    installerLaunchedVersion: String? = null,
    installerLaunchedVersionCode: Long? = null,
    consumedWorkId: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : UpdateStore {

    override var lastSuccessAtMillis: Long = lastSuccessAtMillis
    override var lastAttemptAtMillis: Long = lastAttemptAtMillis
    override var dismissedVersion: String? = dismissedVersion
    override var autoCheckEnabled: Boolean = autoCheckEnabled
    override var channel: UpdateChannel = channel
    override var installId: String = installId

    private var cached: UpdateInfo? = cachedInfo

    override var cachedMetaKnown: Boolean = cachedMetaKnown
        private set

    override var cachedAtMillis: Long = cachedAtMillis
        private set

    private var routes: Map<String, RouteHealth> = routeHealth
    private val etags: MutableMap<UpdateChannel, String> = mutableMapOf()

    override fun cachedEtag(channel: UpdateChannel): String? = etags[channel]?.takeIf { it.isNotBlank() }

    override fun saveCachedEtag(channel: UpdateChannel, etag: String?) {
        if (etag.isNullOrBlank()) etags.remove(channel) else etags[channel] = etag
    }

    override var downloadedVersion: String? = downloadedVersion
    override var downloadedApkPath: String? = downloadedApkPath
    override var installerLaunchedVersion: String? = installerLaunchedVersion
    override var installerLaunchedVersionCode: Long? = installerLaunchedVersionCode
    override var consumedWorkId: String? = consumedWorkId

    private var installOutcome: InstallOutcome? = null
    override fun pendingInstallOutcome(): InstallOutcome? = installOutcome
    override fun savePendingInstallOutcome(outcome: InstallOutcome?) {
        installOutcome = outcome
    }

    private var paused: PausedDownload? = null
    override fun pausedDownload(): PausedDownload? = paused
    override fun savePausedDownload(paused: PausedDownload?) {
        this.paused = paused
    }

    private var downloadRetry: DownloadRetryState? = null
    override fun downloadRetryState(): DownloadRetryState? = downloadRetry
    override fun saveDownloadRetryState(retry: DownloadRetryState?) {
        downloadRetry = retry
    }

    override fun cachedInfo(): UpdateInfo? = cached

    override fun saveCached(info: UpdateInfo) {
        cached = info
        cachedMetaKnown = true
        cachedAtMillis = clock()
    }

    override fun clearCache() {
        cached = null
        // 与 SharedPreferences 实现一致：清缓存同时移除元数据标记、写入时间戳与 ETag。
        cachedMetaKnown = false
        cachedAtMillis = 0L
        etags.clear()
    }

    override fun routeHealth(): Map<String, RouteHealth> = routes

    override fun updateRouteHealth(health: Map<String, RouteHealth>) {
        routes = health.toMap()
    }

    private companion object {
        const val DEFAULT_INSTALL_ID = "in-memory-install"
    }
}
