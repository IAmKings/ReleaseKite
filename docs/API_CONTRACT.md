# ReleaseKite API 契约（冻结）

> 本文件由 Lead 维护，T1–T4 并行开发期间**不得修改**；若实现中确需调整，先报 Lead。
> 目标：`releasekite-core` 纯 JVM；`releasekite` 只做 Android 适配；`releasekite-compose` 只做 UI。
> 行为契约与回归不变量见 `docs/MIGRATION_ZHIBOX.md` 与 ZhiBox `docs/product/APP_UPDATE_SPEC.md`。

## 0. 源码映射

| ReleaseKite | ZhiBox 源 |
|---|---|
| `core/Version.kt` | `UpdateModels.kt` 的 `AppVersion` / `parseAppVersion` / `isNewerVersion` |
| `core/UpdateModels.kt` | `UpdateModels.kt` 的 `UpdateInfo` / `UpdateFailure` / `UpdateTrigger` / `UpdatePhase` / `UpdateUiState` |
| `core/UpdateMeta.kt` | `UpdateModels.kt` 的 `UpdateMeta` / `UpdateMetaParser` |
| `core/GitHubReleaseParser.kt` | `UpdateModels.kt` 的 `UpdateReleaseParser` / `plainTextFromMarkdown` |
| `GiteeUpdateSource.kt`（可选模块） | Gitee API v5 Release/附件/`-update.json` 解析，非 ZhiBox 迁移 |
| `core/UpdateSource.kt` | `UpdateApi.kt` |
| `core/UpdateDownloader.kt` | `UpdateDownloader.kt` |
| `core/UpdateStore.kt` | `UpdatePreferences.kt` 的 `UpdateStore`（接口） |
| `core/UpdatePolicy.kt` | `UpdatePolicy.kt` |
| `core/UpdateRollout.kt` | `UpdateRollout.kt` |
| `core/UpdateRoutes.kt` | `UpdateRoutes.kt` |
| `core/UpdateSchedule.kt` | `UpdateDownloadScheduler.kt` 的 `DownloadWorkState` / `UpdateDownloadScheduler` + 新增 `DownloadRequest` |
| `core/UpdateInstaller.kt` | `UpdateInstaller.kt` 的接口部分 |
| `core/UpdateNotifier.kt` | 由 `UpdateNotifications` 调用点抽象 |
| `core/UpdateEnvironment.kt` | 由 `Context/BuildConfig/AppForegroundTracker` 调用点抽象 |
| `core/UpdateManager.kt` | `AppUpdateManager.kt`（857 行，逐段移植） |

## 1. `releasekite-core`（包 `io.github.releasekite.core`）

### 1.1 配置与常量

```kotlin
enum class DownloadNetworkPolicy { ANY, UNMETERED_ONLY }

data class ReleaseKiteConfig(
    val repository: String,
    val apkAssetPattern: Regex = Regex(""".*\.apk$""", RegexOption.IGNORE_CASE),
    val checksumAssetSuffix: String = ".sha256",
    val metadataAssetSuffix: String? = "-update.json",
    val requireChecksum: Boolean = true,
    val downloadMirrors: List<String> = UpdateDefaults.DEFAULT_DOWNLOAD_MIRRORS,
    val downloadSegments: Int = 1, // 0=自适应，1=关闭，2..16=固定
    val userAgent: String = "ReleaseKite",
    val downloadFilePrefix: String = "releasekite",
    val betaChannelEnabled: Boolean = true,
    val autoCheckIntervalMs: Long = UpdateDefaults.AUTO_CHECK_INTERVAL_MS,
    val autoRetryIntervalMs: Long = UpdateDefaults.AUTO_RETRY_INTERVAL_MS,
    val forcedCacheMaxAgeMs: Long = UpdateDefaults.FORCED_CACHE_MAX_AGE_MS,
    val cacheRevalidateIntervalMs: Long = UpdateDefaults.CACHE_REVALIDATE_INTERVAL_MS,
    val downloadTimeoutMs: Long = UpdateDefaults.DOWNLOAD_TIMEOUT_MS,
    val downloadStartTimeoutMs: Long = UpdateDefaults.DOWNLOAD_START_TIMEOUT_MS,
    val forcedEscapeFailures: Int = UpdateDefaults.FORCED_ESCAPE_FAILURES,
    val adaptiveSegmentsUnmeteredOnly: Boolean = true, // downloadSegments=0 时仅非计量网络启用
    val installMode: UpdateInstallMode = UpdateInstallMode.LEGACY_INTENT, // 0.7.0：PACKAGE_INSTALLER 可细分安装结果
    val downloadMaxBytesPerSecond: Long = 0L, // 0.8.0：0=不限速；>0 单流/分片/线路重试共享令牌桶
    val downloadNetworkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy.ANY, // 0.9.0：ANY/UNMETERED_ONLY
    val downloadHostAllowlist: Set<String> = emptySet(), // 0.9.0：非空 = 自定义源下载 host 白名单
    val downloadAutoRetryMaxRetries: Int = UpdateDefaults.DOWNLOAD_AUTO_RETRY_MAX_RETRIES, // 0.14.0：0..5，0=关闭跨任务自动重试
    val downloadAutoRetryBaseDelayMs: Long = UpdateDefaults.DOWNLOAD_AUTO_RETRY_BASE_DELAY_MS, // 0.14.0
    val downloadAutoRetryMaxDelayMs: Long = UpdateDefaults.DOWNLOAD_AUTO_RETRY_MAX_DELAY_MS, // 0.14.0
)
```
构造时 `require(...)` 校验：
- `repository` 匹配 `^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$`；
- `downloadMirrors` 每项 `https://` 且以 `/` 结尾；`downloadSegments` 在 `0..MAX_DOWNLOAD_SEGMENTS`（0=自适应，1=关闭，2..16=固定，默认 1）；
- `apkAssetPattern` 非空；`checksumAssetSuffix` 非空且以 `.` 开头；
- 所有 `*Ms >= 0`，`forcedEscapeFailures >= 1`；`downloadMaxBytesPerSecond >= 0`（0=不限速，负数拒绝）；
- 0.9.0：`downloadHostAllowlist` 仅接受纯 host（不含 scheme/路径/空格）；默认空集合 = GitHub Release 模式，
  非空进入自定义源下载模式（仅允许这些 HTTPS host，路径不限定 GitHub release 布局，不自动尝试 GitHub 镜像）；
  `downloadNetworkPolicy` 默认 `ANY`，`UNMETERED_ONLY` 在 Worker 预检阶段拦截计量网络；
- `downloadFilePrefix` 仅允许 `[A-Za-z0-9._-]`（非法字符替换为 `_`，不抛异常）；
- 0.14.0：`downloadAutoRetryMaxRetries` 在 `0..5`（默认 2，0 关闭跨任务自动重试）；`downloadAutoRetryBaseDelayMs >= 0`（默认 30_000）；`downloadAutoRetryMaxDelayMs >= downloadAutoRetryBaseDelayMs`（默认 300_000）；自动重试调度/退避细节见 [0.14.0 M0 设计](0.14.0_M0_DESIGN.md)。

默认镜像 `UpdateDefaults.DEFAULT_DOWNLOAD_MIRRORS`（面向中国大陆的公共 GitHub 代理，按顺序回退）：
`ghfast.top` → `gh-proxy.com` → `ghproxy.net`。镜像只覆盖 Release 资产下载
（APK / `.sha256` / `-update.json`），**更新检查仍直连 `api.github.com`**；直连未冷却时优先直连，
直连连续失败 `FAILURE_THRESHOLD=2` 次进入 `COOLDOWN_MS=6h` 冷却，冷却期内优先镜像
（见 §1.7 线路调度）。传 `emptyList()` 可完全关闭镜像。

`downloadSegments`（默认 `1` 关闭；`2..16` 固定；`0` 为 0.6.0 自适应，范围 `0..UpdateDefaults.MAX_DOWNLOAD_SEGMENTS`）启用**单链接多分片并行下载**：
同一线路的 APK 链接按 HTTP Range 切成 N 段（每片至少 `256 KiB`）并发拉取，仅当服务器返回
`206` + 合法 `Content-Range` 时启用；服务器忽略 Range 返回 `200` 或文件过小时自动回退现有单流。
分片进度保存在 `<part>.segments` 目录（每片一个 `segment-<i>` 文件，文件长度即该片已下载进度，
`plan` 记录总长、分片数、版本/tag、资产路径与 SHA-256），支持失败后断点续传；资产身份变化或
`plan` 不匹配时丢弃旧分片重下。单段 `Network`/`Timeout` 有 2 次有限重试；全部分片完成后按序
重组为 `.part`，再做整文件大小/SHA-256 校验与原子改名。进度回调单调递增（回退单流/重试不倒退），
分段目录初始化/写入/组装 IO 错误归类为 `FileUnavailable`；服务器忽略 Range 返回 200、文件过小
或关闭分段时走单流并清理废弃分段目录。镜像与直连共用该引擎（每个分片仍走逐跳 HTTPS + host 白名单校验）。

派生属性：`val sanitizedDownloadFilePrefix: String`
- 构造期由 `downloadFilePrefix` 清洗得到（非法字符替换为 `_`，清洗后为空回退 `"releasekite"`）；
- 原始 `downloadFilePrefix` 保留调用方原值以便配置往返；**落盘文件名一律使用该派生值**
  （`downloadFilePrefix` 本身不直接参与文件名拼接）。

```kotlin
object UpdateDefaults {
    const val NOTES_LIMIT = 4_000
    const val AUTO_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1_000L
    const val AUTO_RETRY_INTERVAL_MS = 60 * 60 * 1_000L
    const val FORCED_CACHE_MAX_AGE_MS = 24 * 60 * 60 * 1_000L
    const val CACHE_REVALIDATE_INTERVAL_MS = 6 * 60 * 60 * 1_000L
    const val DOWNLOAD_TIMEOUT_MS = 5 * 60 * 1_000L
    const val DOWNLOAD_START_TIMEOUT_MS = 20_000L
    const val FORCED_ESCAPE_FAILURES = 3
    const val MAX_DOWNLOAD_SEGMENTS = 16
    val DEFAULT_DOWNLOAD_MIRRORS: List<String> = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
    )
    const val RELEASES_PER_PAGE = 10
    const val MIN_PERIODIC_CHECK_INTERVAL_MINUTES = 15L
    const val MAX_RELEASE_BODY_BYTES = 1_024 * 1_024
    const val MAX_META_BODY_BYTES = 64 * 1024
    const val MAX_SHA_FILE_BYTES = 4 * 1024
    const val MAX_REDIRECTS = 5
}
```

### 1.2 版本

```kotlin
data class SemanticVersion(
    val raw: String,
    val parts: List<Int>,
    val prerelease: List<String> = emptyList(),
) : Comparable<SemanticVersion>

fun parseVersion(raw: String): SemanticVersion?
fun isNewerVersion(remote: String, current: String): Boolean
```
语义与源 `AppVersion` 完全一致（`v`/缺段/`+build` 容错；预发布排序；不可解析保守返回 false）。

### 1.3 模型

```kotlin
enum class UpdateChannel { STABLE, BETA }
enum class UpdateTrigger { AUTO, MANUAL }

data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val title: String,
    val notes: String,
    val publishedAt: String?,
    val htmlUrl: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256: String?,
    val sha256Url: String?,
    val channel: UpdateChannel = UpdateChannel.STABLE,
    val rolloutPercent: Int = 100,
    val minSupportedVersion: String? = null,
    val metaUrl: String? = null,
)

sealed interface UpdateFailure {
    data object Network : UpdateFailure
    data object Timeout : UpdateFailure
    data class Http(val code: Int, val rateLimited: Boolean = false) : UpdateFailure
    data object Parse : UpdateFailure
    data object NoRelease : UpdateFailure
    data object IncompleteRelease : UpdateFailure
    data object NoChecksum : UpdateFailure
    data object ChecksumMismatch : UpdateFailure
    data object ApkInvalid : UpdateFailure
    data object InsufficientSpace : UpdateFailure
    data object InstallPermission : UpdateFailure
    data object InstallFailed : UpdateFailure
    data object FileUnavailable : UpdateFailure
    data object Cancelled : UpdateFailure
    data object ReleaseUnavailable : UpdateFailure
}

class UpdateException(
    val failure: UpdateFailure,
    message: String? = null,
) : Exception(message ?: failure.toString())

sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data class Checking(val trigger: UpdateTrigger) : UpdatePhase
    data class UpToDate(val trigger: UpdateTrigger, val versionName: String) : UpdatePhase
    data class Available(val trigger: UpdateTrigger, val info: UpdateInfo, val forced: Boolean = false) : UpdatePhase
    data class RolloutPending(val info: UpdateInfo, val rolloutPercent: Int) : UpdatePhase
    data class Downloading(
        val info: UpdateInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long = 0L,
        val etaSeconds: Long = -1L,
        val paused: Boolean = false, // 0.8.0：暂停态；不新增 sealed 子类
        val autoRetryNumber: Int = 0, // 0.14.0：等待/执行第几次自动重试；0=首次尝试
        val nextRetryAtMillis: Long = 0L, // 0.14.0：下次自动重试绝对时间；0=非等待态
    ) : UpdatePhase
    data class Verifying(val info: UpdateInfo) : UpdatePhase
    data class NeedInstallPermission(val info: UpdateInfo) : UpdatePhase
    data class InstallNotCompleted(
        val info: UpdateInfo,
        val reason: InstallOutcomeKind = InstallOutcomeKind.UNKNOWN, // 0.7.0 安装结果细分
        val detail: String? = null,
    ) : UpdatePhase
    data class CheckFailed(val trigger: UpdateTrigger, val failure: UpdateFailure) : UpdatePhase
    data class DownloadFailed(
        val info: UpdateInfo,
        val failure: UpdateFailure,
        val forced: Boolean = false,
        val escapeAllowed: Boolean = false,
        val networkPolicyBlocked: Boolean = false, // 0.9.0：计量网络策略拦截（failure 仍为 Network 兼容载体）
    ) : UpdatePhase
}

data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val currentVersionName: String,
    val lastCheckAtMillis: Long = 0L,
    val autoCheckEnabled: Boolean = true,
    val channel: UpdateChannel = UpdateChannel.STABLE,
    val betaChannelEnabled: Boolean = true,
    val routeHealth: Map<String, RouteHealth> = emptyMap(),
    val forcedEscapeAllowed: Boolean = false,
)
```
- **0.8.0 暂停/恢复**：`UpdatePhase.Downloading.paused=true` 表示用户暂停态（速度/ETA 归零，进度保留）；
  `pauseDownload()` 取消当前 Work 并保留 `.part`/分片，`resumeDownload()` 按当前配置重新入队续传；
  `PausedDownload(info, downloadedBytes, totalBytes, pausedAtMillis = 0L)` 通过
  `UpdateStore.pausedDownload()`/`savePausedDownload()` 持久化（末尾 `pausedAtMillis` 默认参数保持
  0.8.0 调用兼容；持久化兼容读取 0.8.0 扁平快照与 0.8.1+ 嵌套 `info` 快照，写入统一为嵌套格式），
  冷启动只恢复暂停态、不自动续传；暂停态对应版本的 `.part`/分片不被 7 天缓存清理删除；旧自定义
  Store 默认不持久化但仍可进程内暂停/恢复。暂停会递增下载代际并忽略迟到的旧 Work 状态；
  `startDownload()`/切通道/`dismiss()` 清理暂停快照，暂停态不产生 `DownloadFailed` 事件。0.14.0 冷启动立即暂停：首个 `Downloading`/`RUNNING` 尚未到达时 `pauseDownload()` 先缓冲暂停动作；首个 `RUNNING` 到达后使用其真实进度进入暂停、取消 Work、保存暂停快照并发出暂停通知；新下载、恢复下载、`dismiss()`、切通道与下载终态会清除该缓冲，避免误暂停后续任务。
- **0.14.0 自动重试持久化、Core 状态机与 Android 延迟调度**：新增 `DownloadRetryState(info, channel, autoRetryNumber, nextRetryAtMillis, updatedAtMillis = 0L, workId = null)`（`workId` 可选，绑定回调返回前同步持久化，用于恢复时匹配当前槽位 WorkInfo；仅匹配时结算 FAILED）；`UpdateStore` 通过默认实现方法 `downloadRetryState()`/`saveDownloadRetryState()` 读写，SharedPrefs 使用单 key `download_retry`（schema=1，嵌套 `info`）同步 commit，非法 JSON/schema/字段读取时返回 `null` 并清除 key，旧自定义 Store 无需改动。Manager Init 校验通道、目标版本、配置、重试序号、TTL 与时钟容差，并处理暂停/待安装冲突；检查成功目标变化/无更新/`NoRelease`、新下载、切通道、暂停/恢复、dismiss、手动 retry、成功/校验失败/终态失败等路径清除 retry 状态，清理不产生失败 UI。Core 自动重试按 `Network`/`Timeout`/5xx/408/425/429 等瞬时传输错误分类，按 `min(maxDelay, baseDelay×2^(n-1)×(rateLimited?4:1))` 与 ±20% 抖动计算延迟，先持久化 `DownloadRetryState` 再调用 `UpdateDownloadScheduler.enqueueDelayed`；中间失败不发送 `UpdateEvent.DownloadFailed`、不增加强制失败计数，终态失败只计一次；恢复时先通过 `UpdateDownloadScheduler.currentWorkState()` 对齐已有 WorkInfo：WAITING 接管绑定、RUNNING 接管为当前下载、FAILED 仅在持久化 `workId` 与 WorkInfo id 匹配时按当前重试槽位结算（`workId` 在入队回调返回前同步 commit；未绑定/不匹配则重排当前槽位而不消耗预算）、无已有任务才按持久化 `autoRetryNumber` 与剩余延迟重排。不新增 `UpdatePhase` 子类，退避等待期间不因延迟 Work 的 `WAITING` 启动 20s 启动看门狗；手动 `retry()` 重置自动重试预算但不重置 `forcedEscapeFailures`。Android `WorkManagerUpdateDownloadScheduler.enqueueDelayed` 使用 `setInitialDelay` 持久化延迟、唯一工作 `REPLACE`、绑定 target，并按 workId/唯一工作取消；`UpdatePhase.Downloading` 末尾的 `autoRetryNumber`/`nextRetryAtMillis` 为向后兼容可选字段，用于 Compose 展示等待重试文案及无障碍描述（不新增 sealed 子类）。冷启动通知栏立即暂停先经 `UpdateManager.pendingPause` 缓冲，首个 `RUNNING` 到达后执行；新下载、恢复、dismiss、切通道与终态清除缓冲。完整清理/代际/暂停/网络策略规则见 [0.14.0 M0 设计](0.14.0_M0_DESIGN.md)。
- **0.9.0 网络策略**：`ReleaseKiteConfig.downloadNetworkPolicy = UNMETERED_ONLY` 时，Worker 在网络预检后
  若当前为计量网络，直接返回 `DownloadFailed(info, UpdateFailure.Network, networkPolicyBlocked=true)`
  （不启动 FGS、不写下载字节、不计入强制更新失败逃生次数）；默认 `ANY` 保持既有行为。自定义
  `UpdateDownloadScheduler` 应读取 `DownloadRequest.networkPolicy` 并遵守同一契约。
- `routeHealth` 是本地线路健康的只读快照：初始化时从 `UpdateStore` 读一次，并在每次下载终态
  （成功进入校验、失败弹窗、历史任务静默清理）后重新同步——后台 Worker 跨进程写入的冷却/
  失败计数会随状态一起可见，接入方无需自行轮询 store。
- `InstallNotCompleted` 旧路径由 versionCode 比对得出（Launched 只代表 Intent 已发出）：拉起安装器时
  记录 `installerLaunchedVersion` + `installerLaunchedVersionCode`，应用回前台/冷启动时若
  `environment.currentVersionCode` 未变化则发布该 phase（变化则清理标记并记一次成功）。
  0.7.0 起带 `reason`（`InstallOutcomeKind`）与 `detail`：`UpdateInstallMode.PACKAGE_INSTALLER`
  或 `MY_PACKAGE_REPLACED` 广播提供细分结果（成功/取消/Play Protect 拦截/失败/未知），
  Compose 按原因展示文案；旧 `LEGACY_INTENT` 无法细分时保持 `UNKNOWN`。`dismiss()` 会清理标记、
  待消费结果与待安装记录。
- **宿主可观测事件（0.7.0）**：`UpdateManager.events: SharedFlow<UpdateEvent>`（best-effort，
  `extraBufferCapacity=32`，不阻塞状态机；慢消费者可能丢事件）。事件类型：
  ```kotlin
  sealed interface UpdateEvent {
      data class CheckCompleted(val trigger: UpdateTrigger, val info: UpdateInfo?, val failure: UpdateFailure?) : UpdateEvent
      data class DownloadStarted(val info: UpdateInfo) : UpdateEvent
      data class DownloadCompleted(val info: UpdateInfo, val apkPath: String?) : UpdateEvent
      data class DownloadFailed(val info: UpdateInfo, val failure: UpdateFailure) : UpdateEvent
      data class InstallStarted(val info: UpdateInfo) : UpdateEvent
      data class InstallFinished(val versionName: String, val outcome: InstallOutcome) : UpdateEvent
  }
  ```
  宿主在自身协程范围 `collect` 即可观测检查/下载/安装生命周期；事件只含本地状态，不上报服务器。
  同一保留的安装结果在 `onAppEntered`/`onAppResumed` 重复触发时只发出一次 `InstallFinished`；
  `InstallNotCompleted` 再次回前台可重新消费后续到达的细分结果。同步安装器失败（`InstallResult.Failed`）
  也会发出 `InstallFinished(FAILED)`。共享 ETA 格式化由 `UpdateFormat.formatEta(etaSeconds)` 提供
  （45s / 2m 5s / 1h 2m；负数返回 null）。

### 1.4 元数据 / 解析

```kotlin
data class UpdateMeta(val rolloutPercent: Int = 100, val minSupportedVersion: String? = null)

object UpdateMetaParser {
    fun parse(body: String): UpdateMeta        // schema != 1 / 非法值抛 UpdateException(Parse)
    fun apply(info: UpdateInfo, meta: UpdateMeta): UpdateInfo
}

fun plainTextFromMarkdown(markdown: String, limit: Int = UpdateDefaults.NOTES_LIMIT): String

object GitHubReleaseParser {
    fun parseLatestRelease(body: String, config: ReleaseKiteConfig): UpdateInfo
    fun parseReleaseList(body: String, config: ReleaseKiteConfig): UpdateInfo
    fun parseSha256File(text: String): String?
}
```
- 资产挑选：`config.apkAssetPattern.matches(name)`；0 个或多个 → `IncompleteRelease`。
- `browser_download_url` 必须 `https://github.com/`；`sha256Url` 必须与 APK 同名前缀 + `config.checksumAssetSuffix`。
- `requireChecksum=true` 且 `digest`/`.sha256` 皆无 → `NoChecksum`。
- `notes` 为空时保持空串（**不再在 core 写中文兜底**，由 UI 显示本地化占位）。
- metadata 资产按 `endsWith(config.metadataAssetSuffix)` 选取；`config.metadataAssetSuffix == null` 时跳过。

### 1.5 网络源

```kotlin
interface UpdateSource {
    suspend fun fetchLatest(channel: UpdateChannel = UpdateChannel.STABLE): Result<UpdateInfo>
}

class GitHubUpdateSource(
    private val config: ReleaseKiteConfig,
    private val releasesApiBase: String = "https://api.github.com/repos/${config.repository}/releases",
    private val userAgent: String = config.userAgent,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val store: UpdateStore? = null,
) : UpdateSource
```
- stable：`$releasesApiBase/latest`；beta：`$releasesApiBase?per_page=10`。
- 请求头：`Accept: application/vnd.github+json`、`X-GitHub-Api-Version: 2022-11-28`、`User-Agent`。
- 条件请求（0.5.0）：`store` 非空且已有缓存信息与对应通道 ETag 时，附带 `If-None-Match`；
  收到 `304 Not Modified` 复用 `store.cachedInfo()` 的 Release 部分（若此时无缓存则 `Parse` 失败），
  但仍按 0.4.0 语义重新拉取并应用 `-update.json`（灰度/强制独立调整不丢失）。`200` 解析并应用
  元数据后得到新的 `ETag`（无 ETag 时清除旧值）；**ETag 仅在 Manager 已把对应 `UpdateInfo`
  写入缓存后（或首次无缓存时）才持久化**，否则先挂起，待缓存一致后再提升，避免新 ETag 配旧缓存。
  `If-None-Match` 只在初始 API 请求携带，不随重定向发送到其它 host；`304` 不是重定向，
  `SafeHttpClient` 不会跟跳；304 后重新拉取 `-update.json` 失败时回退默认 100% 灰度 / 非强制，
  不沿用旧缓存的灰度与强制字段。
- 重定向/白名单/Range/镜像统一由内部 `SafeHttpClient` 处理（逐跳 https + host 白名单 ≤5 跳）；
  `releasesApiBase` 的 host 自动加入 API 允许 host（同时允许重定向到 GitHub 域）。
- 404 → `NoRelease`；403/429 → `Http(code, rateLimited)`；非 2xx → `Http(code)`；超时 → `Timeout`；IO → `Network`。
- 响应体上限 1MB；阻塞 IO 在 `Dispatchers.IO`；关键点 `ensureActive()`。
- `update.json` 拉取逻辑在 `GitHubUpdateSource` 内：cache-buster + `Cache-Control: no-cache`、手动重定向 ≤5 跳、每跳 https + host 白名单、直连失败走镜像、单线路坏 JSON 继续尝试、最终失败回退默认值（不阻断更新）。

### 1.6 下载器

```kotlin
interface UpdateDownloader {
    suspend fun download(
        info: UpdateInfo,
        targetDir: File,
        filePrefix: String,
        routeHealth: Map<String, RouteHealth> = emptyMap(),
        onRouteResult: (RouteHealth) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File
}

class HttpUpdateDownloader(
    private val config: ReleaseKiteConfig,
    private val userAgent: String = config.userAgent,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val freeBytes: (File) -> Long = { it.usableSpace },
    private val mirrorPrefixes: List<String> = config.downloadMirrors,
    private val testAllowedHosts: Set<String> = emptySet(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val isUnmeteredNetwork: Boolean = true,
    private val throughputHintBytesPerSecond: Long = 0L,
    private val allowedDownloadHosts: Set<String> = emptySet(), // 0.9.0：非空进入自定义源模式
    private val requestHeadersProvider: (URL) -> Map<String, String> = { emptyMap() }, // 仅首跳发送
) : UpdateDownloader
```
行为与源 `HttpUpdateDownloader` 一致，差异：
- 文件名 `"$filePrefix-${info.versionName}.apk"`（versionName 清洗非法文件名字符）；
- `expectedSha` 可为 null（`config.requireChecksum=false` 且无校验值）→ 跳过 SHA，仅做大小/安装校验；
- `UpdateConfig.repoOwner/repoName` → `config.repository` 拆分；
- 其余超时/镜像/白名单/续传/404 判定不变。
- 0.9.0 自定义源模式：`allowedDownloadHosts` 非空时只允许这些 HTTPS host（及同集合重定向），路径不再限定
  `/<repository>/releases/download/`；内置 GitHub 镜像不自动尝试；`requestHeadersProvider(URL)` 返回的头
  仅在每次尝试的首跳发送，重定向（含同 host）一律剥离，避免凭证泄漏；空集合保持原 GitHub 安全边界。
- `config.downloadSegments > 1`（固定）或 `config.downloadSegments == 0`（自适应策略命中）且文件 ≥ `2 × 256 KiB` 时走多分片路径：固定分段计划
  `256 KiB 起`、`segment-<i>` 分片文件即进度、失败线路/重试可从各片长度续传；服务端忽略 Range
  返回 `200`、对 Range 返回 `416`，或 `206` 响应缺失/携带非法 `Content-Range` 时，清理分段状态并
  自动回退单流（整包大小 + SHA-256 仍为最终校验）；取消/整体超时主动 `disconnect` 在途连接
  （单流、分片与 `.sha256` 获取）。
- 内部拆分（公开构造器/接口不变）：`SegmentStore`（目录/plan/分片进度/组装/清理）、
  `PartVerifier`（大小/SHA-256/原子改名）、`SegmentDownloader`/`RouteAttempt`（并发分片与重试）。
- 取消/超时覆盖**建连与等待响应头/重定向跳阶段**：`SafeHttpClient.openFollowingRedirects` 为 suspend，
  每一跳的 `responseCode` 均通过 `responseCodeCancellable()` 断连监听；body 读取阶段继续由
  `withDisconnectOnCancel` 监听，`readLimited` 每读到一块数据检查取消，且 API/元数据 catch 会先
  `ensureActive()` 再分类。因此取消发生在等待首字节/响应头/慢速 body 时也会尽快退出，不会把
  `CancellationException` 误报成 `Network` 或元数据默认值。

### 1.7 存储 / 策略 / 灰度 / 线路

```kotlin
interface UpdateStore {
    var lastSuccessAtMillis: Long
    var lastAttemptAtMillis: Long
    var dismissedVersion: String?
    var autoCheckEnabled: Boolean
    var channel: UpdateChannel
    var installId: String
    fun cachedInfo(): UpdateInfo?
    fun saveCached(info: UpdateInfo)
    fun clearCache()
    // 0.5.0 可选条件请求支持（默认实现不持久化，旧自定义 Store 无需改动）：
    fun cachedEtag(channel: UpdateChannel): String? = null
    fun saveCachedEtag(channel: UpdateChannel, etag: String?) {}
    val cachedMetaKnown: Boolean
    val cachedAtMillis: Long
    fun routeHealth(): Map<String, RouteHealth>
    fun updateRouteHealth(health: Map<String, RouteHealth>)
    var downloadedVersion: String?
    var downloadedApkPath: String?
    var installerLaunchedVersion: String?
    var installerLaunchedVersionCode: Long?
    fun markInstallerLaunched(version: String, versionCode: Long) // 默认实现分两步；SharedPrefs 合并一次 commit
    var consumedWorkId: String?
    // 0.7.0 安装结果持久化（默认实现不持久化，旧自定义 Store 无需改动）：
    fun pendingInstallOutcome(): InstallOutcome? = null
    fun savePendingInstallOutcome(outcome: InstallOutcome?) {}
    // 0.8.0 暂停快照（默认实现不持久化，旧自定义 Store 无需改动）：
    fun pausedDownload(): PausedDownload? = null
    fun savePausedDownload(paused: PausedDownload?) {}
    // 0.14.0 下载自动重试计划（默认实现不持久化，旧自定义 Store 无需改动）：
    fun downloadRetryState(): DownloadRetryState? = null
    fun saveDownloadRetryState(retry: DownloadRetryState?) {}
}

class InMemoryUpdateStore : UpdateStore   // 测试/preview 用，全部字段可初始化
```

```kotlin
object UpdatePolicy {
    sealed interface LaunchAction {
        data class ShowCached(val info: UpdateInfo) : LaunchAction
        data class RolloutPending(val info: UpdateInfo) : LaunchAction
        data object Check : LaunchAction
        data object Skip : LaunchAction
    }
    fun decideOnLaunch(
        nowMillis: Long,
        store: UpdateStore,
        currentVersionName: String,
        config: ReleaseKiteConfig,
    ): LaunchAction
    fun shouldAutoPrompt(info: UpdateInfo, currentVersionName: String, dismissedVersion: String?): Boolean
}
```

```kotlin
object UpdateRollout {
    fun cohort(installId: String, versionName: String): Int
    fun isEligible(installId: String, info: UpdateInfo): Boolean
    fun isForced(info: UpdateInfo, currentVersionName: String): Boolean
}

data class RouteHealth(
    val id: String,
    val lastSuccessAt: Long = 0L,
    val lastFailureAt: Long = 0L,
    val consecutiveFailures: Int = 0,
    val lastLatencyMs: Long = 0L,
    val cooldownUntil: Long = 0L,
) { val isCoolingDown: Boolean get() = cooldownUntil > 0L }

object UpdateRouteSelector {
    const val DIRECT_ID = "direct"
    const val FAILURE_THRESHOLD = 2
    const val COOLDOWN_MS = 6 * 60 * 60 * 1_000L
    fun plan(nowMillis: Long, mirrorIds: List<String>, health: Map<String, RouteHealth>, directId: String = DIRECT_ID): List<String>
    fun record(nowMillis: Long, previous: RouteHealth?, success: Boolean, latencyMs: Long, id: String): RouteHealth
}
```

### 1.8 调度 / 安装 / 通知 / 环境

```kotlin
data class DownloadRequest(
    val info: UpdateInfo,
    val repository: String,          // owner/repo：Worker 重建下载器时用于 release 路径白名单
    val filePrefix: String,
    val userAgent: String,
    val mirrors: List<String>,
    val requireChecksum: Boolean,
    val timeoutMs: Long,
    val segments: Int = 1,
    val adaptiveSegmentsUnmeteredOnly: Boolean = true,
    val maxBytesPerSecond: Long = 0L, // 0.8.0：0=不限速
    val networkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy.ANY, // 0.9.0
    val downloadHostAllowlist: Set<String> = emptySet(), // 0.9.0
)

data class DownloadWorkState(
    val workId: String? = null,
    val status: Status = Status.IDLE,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    /** 0.6.0：Worker 最近 1s 采样速度；0 表示尚无有效样本。 */
    val bytesPerSecond: Long = 0L,
    /** 0.6.0：预计剩余秒数；-1 表示未知。 */
    val etaSeconds: Long = -1L,
    val apkPath: String? = null,
    val failure: UpdateFailure? = null,
    val info: UpdateInfo? = null,   // 与 workId 绑定的持久化下载目标；旧调度实现可不提供
    val networkPolicyBlocked: Boolean = false, // 0.9.0：FAILED 是否由计量网络策略拦截
) {
    enum class Status { IDLE, WAITING, RUNNING, SUCCEEDED, FAILED, CANCELLED }
}

interface UpdateDownloadScheduler {
    suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit)
    // 0.14.0 延迟入队（默认实现当前进程延迟后调用 enqueue，旧实现无需改动）：
    suspend fun enqueueDelayed(
        request: DownloadRequest,
        delayMillis: Long,
        onRequestId: (String) -> Unit,
    ) {
        if (delayMillis > 0L) delay(delayMillis)
        enqueue(request, onRequestId)
    }
    // 0.14.0：查询当前唯一/绑定任务状态；旧自定义调度器默认 null（按无 WorkInfo 重排）
    suspend fun currentWorkState(): DownloadWorkState? = null
    fun observe(): Flow<DownloadWorkState>
    fun cancel(workId: String? = null)
}
// 说明：默认实现保留旧调度器兼容；0.14.0 的 WorkManagerUpdateDownloadScheduler 已覆盖 enqueueDelayed，
// 使用 setInitialDelay 持久化延迟并沿用唯一工作 REPLACE/目标绑定。未覆盖延迟的自定义调度器退化为当前进程
// 延迟后调用 enqueue，进程重启由 UpdateStore.download_retry 恢复并重排。
```
0.6.0 新增 WorkManager 进度 key：`bytes_per_second`（Long，默认 0）、`eta_seconds`（Long，默认 -1）；
缺省/旧任务数据按默认值映射。`UpdatePhase.Downloading` 同步携带 `bytesPerSecond`/`etaSeconds`。

0.6.0 自适应分片：`ReleaseKiteConfig.downloadSegments = 0` 时由 `AdaptiveSegmentPolicy` 选择 1..8 片
（`1` 关闭、`2..16` 固定；默认 `adaptiveSegmentsUnmeteredOnly = true` 仅非计量网络启用，计量网络回退
单流）；Worker 以 `NetworkCapabilities.linkDownstreamBandwidthKbps` 作为带宽提示；`DownloadRequest.segments`
与 Worker input `segments` 允许 0，缺省仍为 1；`adaptiveSegmentsUnmeteredOnly` 经 Worker input
`adaptive_segments_unmetered_only`（默认 true）透传。网络状态（互联网/非计量/带宽估计）在 Worker 任务
开始时取一次快照，下载中途切换网络不会重新规划分片，仅下一次任务生效。

0.9.0 自定义源与网络策略：`ReleaseKiteConfig.downloadHostAllowlist` 非空时内置 Worker 重建
`DownloadRequest.downloadHostAllowlist` 并传给 `HttpUpdateDownloader.allowedDownloadHosts`；公共/签名 URL 的
自定义源（Gitee、企业内网、自建 OTA/CDN）可直接通过 `ReleaseKite.initialize(..., updateSource = ...)` 使用
内置 WorkManager 下载链路。需要鉴权头/特殊传输时通过 `ReleaseKite.initialize(..., downloadScheduler = ...)`
注入自定义 `UpdateDownloadScheduler`/Worker（Worker 内使用 `HttpUpdateDownloader` 的 `requestHeadersProvider`）。
`downloadNetworkPolicy`、`networkPolicy`、`downloadHostAllowlist` 经 Worker input `network_policy`（缺省 ANY）、
`download_host_allowlist`（`\n` 分隔，缺省空集合）透传；Worker 输出 `network_policy_blocked`（布尔，默认 false）。

0.8.0 全局限速：`ReleaseKiteConfig.downloadMaxBytesPerSecond` 默认 `0` 不限速（构造拒绝负数），经
`DownloadRequest.maxBytesPerSecond` 与 Worker input `max_bytes_per_second`（缺省 0，负值安全回退 0）
透传。core 令牌桶容量为 1 秒配额（允许首秒突发，长期平均不超过上限），按单调时钟补充并可用取消/超时
中断等待；一次 `HttpUpdateDownloader.download()` 内单流、线路重试与所有并发分片共享同一限速器，
仅 APK 响应体计入限速（`.sha256`/元数据不限速）；限速值为 0 时不创建限速器、不增加等待。

`DownloadWorkState.info` 语义（本轮修复新增/明确）：
- 它是**与 `workId` 绑定的持久化下载目标**（完整 `UpdateInfo`），不是「最新检查缓存」；
  `workId != null` 时应提供 `info`，Manager 用它恢复下载/失败/强制标记，避免检查结果刷新后
  把旧任务误当成新版本；
- **旧调度实现兼容边界**：历史/第三方调度器可能不填 `info`。此时 Manager 仅以
  `currentActionInfo()`（当前 UI 正在展示的更新）或缓存做兜底；Manifest 中的
  `:releasekite` 实现会取消「缺少绑定目标」的旧任务并保留 `.part` 半包供用户重新发起下载，
  不会把新一轮检查缓存当作旧任务身份；
- 目标持久化在独立 prefs（`:releasekite` 为 `releasekite_download_target`），必须在
  WorkRequest 提交前写入（参见 §2）。

sealed interface InstallResult {
    data object Launched : InstallResult
    data object PermissionRequired : InstallResult
    data class Failed(val failure: UpdateFailure) : InstallResult
}

enum class UpdateInstallMode { LEGACY_INTENT, PACKAGE_INSTALLER }

enum class InstallOutcomeKind { SUCCESS, CANCELLED, BLOCKED, FAILED, UNKNOWN }

data class InstallOutcome(
    val versionName: String,
    val kind: InstallOutcomeKind,
    val message: String? = null,
)

// Launched 只代表安装器 Intent/会话已提交，不代表安装成功。
// 0.7.0：PACKAGE_INSTALLER 通过 PackageInstaller 状态广播细分结果；旧 LEGACY_INTENT
// 仍由 versionCode 比对，未变化时以 UNKNOWN 进入 InstallNotCompleted（见 §1.3）。

interface UpdateInstaller {
    fun canInstallPackages(): Boolean
    suspend fun install(apk: File): InstallResult   // 实现负责切 Main
    // 0.7.0 可选重载：默认回退到 install(apk)，旧自定义安装器无需改动
    suspend fun install(apk: File, versionName: String): InstallResult = install(apk)
    fun openInstallPermissionSettings()
}

interface ApkValidator {
    fun validate(apk: File): UpdateFailure?
}

interface UpdateNotifier {
    fun prepare()                                  // 创建通知渠道等
    fun notifyDownloadComplete(info: UpdateInfo)
    fun cancelDownloadComplete()
    fun cancelUpdateAvailable() {}                 // 0.11.0：取消「发现新版本」后台提醒（默认 no-op）
    fun notifyDownloadPaused(info: UpdateInfo, downloadedBytes: Long, totalBytes: Long) {} // 0.13.0（默认 no-op）
    fun cancelDownloadPaused() {}                  // 0.13.0：清除暂停通知（默认 no-op）
}

interface UpdateEnvironment {
    val workDir: File
    val currentVersionName: String
    val currentVersionCode: Long
    val isAppForeground: Boolean
    fun log(message: String, error: Throwable? = null)
}
```

### 1.9 状态机

```kotlin
class UpdateManager(
    val config: ReleaseKiteConfig,
    private val environment: UpdateEnvironment,
    private val source: UpdateSource,
    private val scheduler: UpdateDownloadScheduler,
    private val installer: UpdateInstaller,
    private val validator: ApkValidator,
    private val store: UpdateStore,
    private val notifier: UpdateNotifier,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryJitter: () -> Double = { Random.nextDouble(-0.2, 0.2) }, // 0.14.0：退避抖动注入（±20%）
) {
    val state: StateFlow<UpdateUiState>
    fun onAppEntered()
    fun onAppResumed()
    fun checkNow()
    suspend fun checkForUpdateInBackground(): BackgroundCheckResult // 0.11.0 后台周期检查
    fun startDownload()
    fun pauseDownload() // 0.8.0：非暂停下载态暂停；0.14.0 重试等待态清 retry 回 Idle/冷启动首个 RUNNING 前缓冲
    fun resumeDownload() // 0.8.0：仅暂停态生效
    fun retry()
    fun dismiss()
    fun setAutoCheckEnabled(enabled: Boolean)
    fun setChannel(channel: UpdateChannel)
    fun resetRouteHealth()
    fun installDownloadedIfReady()
    fun openInstallPermissionSettings()
}
```

0.11.0 后台周期检查（供 Android WorkManager 周期 Worker 调用；不打断下载/安装，后台非 busy 时同步可展示的 UI phase）：

```kotlin
sealed interface BackgroundCheckResult {
    data class UpdateAvailable(val info: UpdateInfo, val forced: Boolean = false) : BackgroundCheckResult
    data class UpToDate(val info: UpdateInfo) : BackgroundCheckResult
    data class RolloutPending(val info: UpdateInfo) : BackgroundCheckResult
    data class Dismissed(val info: UpdateInfo) : BackgroundCheckResult
    data class Failed(val failure: UpdateFailure) : BackgroundCheckResult
    data object Skipped : BackgroundCheckResult
}

suspend fun checkForUpdateInBackground(): BackgroundCheckResult
```

- 自动检查关闭、应用在前台、下载/校验/待安装/暂停快照存在、已有待安装记录时返回 `Skipped`（不联网、不写状态）；
- 开始抓取时记录 `store.channel` 与当前 `taskId`；在途期间切通道或启动前台/手动检查（`taskId` 递增）后，
  旧结果直接返回 `Skipped` 且不写缓存/时间戳/UI；结果返回时应用回到前台也直接 `Skipped` 且无副作用；
- 语义与前台 `CheckCompleted` 一致：成功写 `lastSuccessAtMillis`/`lastAttemptAtMillis` 与缓存，不高于当前版本清缓存；
  失败只写 `lastAttemptAtMillis` 并保留缓存/当前 phase；`NoRelease` 清缓存并在非 busy 时回到 `Idle`；
- 强制更新优先（`UpdateAvailable(forced=true)`，即使已 dismissed 或灰度未命中）；否则 dismissed 返回
  `Dismissed`，灰度未命中返回 `RolloutPending`，均不提示通知；若应用仍在后台且非下载/校验/待安装 busy，
  同步 `state.phase`（`Available`/`UpToDate`/`RolloutPending`；`NoRelease`→`Idle`）与 `lastCheckAtMillis`，
  使通知点击回到同一进程时立即展示结果；不修改下载/安装流程，不发 `UpdateEvent`（跨进程场景下一次
  `onAppEntered()` 从缓存快速展示）。

0.5.0 起所有 UI 状态/代际/看门狗/安装迁移经单一 `dispatch(Event)` 进入 `reduce`（`transitionLock`
内执行，等价事件队列 reducer）。store 读取（含首次 `installId` 生成、`routeHealth` 解析）在进入
`transitionLock` 前的 `StoreSnapshot` 中完成；`reduce` 只做状态迁移并收集 `Effects` 列表（store 写、
notifier、scheduler.cancel、日志、文件删除/清理等）；释放 `transitionLock` 后在 `eventLock` 内按事件
顺序执行这些副作用。网络、APK 校验、安装器等挂起操作在锁外运行，完成后把结果作为事件送回。公开方法
（`startDownload`/`dismiss`/`retry`/`checkNow`/`onAppResumed` 等）与 `UpdatePhase` 语义保持不变。

移植 `AppUpdateManager` 全部逻辑，替换点：
- `BuildConfig.VERSION_NAME` → `environment.currentVersionName`；
- `appContext.cacheDir/updates` → `environment.workDir`；
- `UpdateConfig.*` → `config.*`；
- `UpdateNotifications.*` → `notifier.prepare()/notifyDownloadComplete()/cancelDownloadComplete()`；
- `foreground()` → `environment.isAppForeground`；
- `withContext(Dispatchers.Main) { installer.install(...) }` → `installer.install(file)`（实现内部切 Main）；
- `installer.installPermissionIntent()` → `installer.openInstallPermissionSettings()`；
- 删除 `companion get(Context)` 与 `debugInjectMockState`；
- 删除 `UpdateConfig.ensureChannel` 调用，改为 `notifier.prepare()`。

0.8.0 下载控制约束：
- `pauseDownload()` 对 `Downloading(paused=false)` 生效；0.14.0 冷启动首个 `RUNNING` 前先缓冲暂停动作，到达后执行；重复暂停 no-op；新下载/恢复/dismiss/切通道/终态清除缓冲。暂停更新
  `.part`/分片文件不删除，状态变为 `Downloading(paused=true, bytesPerSecond=0, etaSeconds=-1)`，
  不弹出失败；迟到的旧 Work RUNNING/WAITING/SUCCEEDED/FAILED/CANCELLED 按暂停态与代际隔离忽略。
- `resumeDownload()` 仅对 `Downloading(paused=true)` 生效；使用当前 `ReleaseKiteConfig` 与暂停快照
  `UpdateInfo` 重新入队（恢复新 Work 的首个 WAITING/RUNNING/终态后清理快照），重复调用 no-op；
  目标版本已不高于当前版本时清除快照并回到 `Idle`。
- 冷启动 `Init` 从 `UpdateStore.pausedDownload()` 恢复暂停态，`onAppEntered()` 不会自动续传或自动检查；
  暂停快照通过 Manager scope 异步串行写入（不在主线程调用同步 `commit()`）。
- `UpdateManager.events` 不新增 sealed 子类型；暂停/恢复通过 `state` 的 `Downloading.paused` 观测。

手动检查的并发/状态约束（发布前深审加固）：
- `checkNow()` 在 `Downloading` / `Verifying` / `NeedInstallPermission` 期间被忽略，
  避免打断不可取消的下载或丢失待安装权限流程；`ReleaseKiteUpdateRow` 对这些 phase 同步置灰。
  其它 phase 的手动检查仍取消在途检查并递增代际。
- 下载状态流 `scheduler.observe()` 由 Manager 以「异常重连」方式订阅：底层 Flow 抛异常时
  记录日志并 1s 后重新订阅，不会让唯一的下载状态管道永久静默。
- `verifyCachedForced` 的 `NoRelease` 分支只在 phase 仍为 `Available` 时清缓存/关闭弹窗；
  下载/校验/待安装期间不得覆盖既有 phase。

Beta 偏好归一化与禁用守卫（配置是最终事实来源，见 MIGRATION_ZHIBOX §3）：
- 构造 `UpdateManager` 时（init）：若 `config.betaChannelEnabled == false` 且
  `store.channel == BETA`，把持久化通道归一化为 `STABLE`，再发布初始 `UpdateUiState`；
- `setChannel(BETA)`：`config.betaChannelEnabled == false` 时直接忽略（不修改 store/state）；
  通道真正变化时才清缓存、重置节流/失败退避与 `dismissedVersion`，并递增检查代际取消在途检查；
- `UpdateUiState.betaChannelEnabled` 始终来自 `config.betaChannelEnabled`，UI 据此隐藏 Beta 开关。
- 禁用 Beta 时，归一化在 `init` 内、**任何协程启动之前**完成，并同时清缓存/重置节流与
  `dismissedVersion`，避免冷启动协程先读到旧 Beta 缓存（本轮修复）。

本轮其它行为收紧（与 ZhiBox v0.1.17 及后续审查修复对齐）：
- **NoRelease 撤回强制缓存**：检查返回 404/无 Release（`UpdateFailure.NoRelease`）时清缓存并退出
  强制态；「新鲜强制缓存后台复查」与「强制缓存过期后联网检查」两条路径都不得回退到旧缓存继续强制；
- **强制缓存后台复查**：展示强制缓存后若自动检查开启，按 `autoRetryIntervalMs` 节流做一次静默
  复查；服务端仍有/更强制 → 更新缓存；`NoRelease` → 清缓存并回到 Idle；网络失败保留缓存强制
  （离线降级）；
- **恢复下载的强制标记**：进程重启后从 `DownloadWorkState.info`（绑定目标）重算
  `activeForced`，下载失败时保持强制属性（除非失败次数达到逃生阈值），不得降级为可取消；
- **冷启动竞态**：冷启动检查不得覆盖已经恢复的 WAITING/RUNNING/SUCCEEDED 下载身份
  （检查结果只更新缓存，不替换下载态）。

## 2. `releasekite`（Android，包 `io.github.releasekite` / `io.github.releasekite.internal`）

```kotlin
object ReleaseKite {
    fun initialize(context: Context, config: ReleaseKiteConfig): UpdateManager
    fun initialize(
        context: Context,
        config: ReleaseKiteConfig,
        updateSource: UpdateSource? = null,
        releasesApiBase: String? = null,
        installer: UpdateInstaller? = null, // 0.7.0 可注入自定义安装器（Play In-App Updates 等）
        downloadScheduler: UpdateDownloadScheduler? = null, // 0.9.0：自定义/私有源下载调度器/Worker
    ): UpdateManager
    val manager: UpdateManager
    fun isInitialized(): Boolean
    // 0.11.0：后台周期检查（必须在 initialize 之后调用；最小间隔 15 分钟）
    fun schedulePeriodicCheck(
        context: Context,
        intervalMinutes: Long,
        unmeteredOnly: Boolean = true,
    )
    fun cancelPeriodicCheck(context: Context)
    fun onForeground()
    fun onBackground()
}
```
- `initialize` 读取 `packageManager.getPackageInfo(packageName, 0).versionName` 与 `PackageInfoCompat.getLongVersionCode`；默认 UA `"ReleaseKite/${BuildConfig.RELEASEKITE_VERSION} (${packageName})"`（若 config.userAgent 仍为默认 `"ReleaseKite"`）。
- 默认实现：`GitHubUpdateSource`、`HttpUpdateDownloader`、`WorkManagerUpdateDownloadScheduler`、`SharedPrefsUpdateStore`、`AndroidApkValidator`、`AndroidUpdateInstaller`、`AndroidUpdateNotifier`、`AndroidUpdateEnvironment`；`CoroutineScope(SupervisorJob() + Dispatchers.IO)`。0.5.0 起同一个 `SharedPrefsUpdateStore` 同时注入 `GitHubUpdateSource`（ETag/304）与 `UpdateManager`。
- `initialize(..., updateSource = ...)`：注入自定义 `UpdateSource`（企业内网/Gitee/自建 JSON 等），此时不创建默认 GitHub 源；`initialize(..., releasesApiBase = ...)`：使用默认 GitHub 源但覆盖 API base，要求非空且以 `https://` 开头（尾部 `/` 会归一化）；两者都为 null 时保持匿名 `api.github.com`。0.7.0 起 `initialize(..., installer = ...)` 可注入自定义 `UpdateInstaller`（如 Play In-App Updates/企业分发适配器）；省略时使用 `AndroidUpdateInstaller(context, config.installMode)`。0.9.0 起 `initialize(..., downloadScheduler = ...)` 可注入自定义下载调度器/Worker（私有/鉴权源）；省略时使用 `WorkManagerUpdateDownloadScheduler`。自定义源公共/签名 URL 优先使用 `config.downloadHostAllowlist` + 内置 Worker；重复调用仍幂等，首次创建后忽略后续参数。
- 0.11.0 `schedulePeriodicCheck(context, intervalMinutes, unmeteredOnly = true)`：要求已 `initialize`，
  `intervalMinutes >= 15`（`UpdateDefaults.MIN_PERIODIC_CHECK_INTERVAL_MINUTES`）；唯一周期任务
  `releasekite-periodic-check`（tag 同名，`ExistingPeriodicWorkPolicy.UPDATE`），约束默认
  `NetworkType.UNMETERED` + `requiresBatteryNotLow=true`，`unmeteredOnly=false` 改为 `NETWORK_CONNECTED`；
  重复调度更新间隔/约束。`cancelPeriodicCheck(context)` 取消唯一周期任务（已发通知保留）。
- `config.installMode` 默认 `LEGACY_INTENT`（旧 `ACTION_VIEW` 路径不变）；设为 `PACKAGE_INSTALLER` 时 Android 实现通过 `PackageInstaller` 会话提交并通过 `InstallResultReceiver` 映射 `STATUS_SUCCESS/FAILURE_ABORTED/FAILURE_BLOCKED/其它失败`；`STATUS_PENDING_USER_ACTION` 会拉起系统确认界面。`PackageReplacedReceiver` 监听 `MY_PACKAGE_REPLACED` 记录成功。结果保存在 `releasekite_update` 的 `install_outcome_*` key，由 Manager 在回前台/冷启动时消费。

内部契约：
- 工作目录：`File(context.cacheDir, "releasekite/updates")`。
- prefs：`releasekite_update`（key 与 ZhiBox `SharedPrefsUpdateStore` 一致；`CACHE_META_SCHEMA=2`；ETag key `etag_stable` / `etag_beta`，`clearCache()` 一并清除；0.14.0 新增 `download_retry` 单 key，schema=1）。
- 下载目标 prefs：`releasekite_download_target`（独立文件；按 `workId` 保存本次下载的完整
  `UpdateInfo`，在 WorkRequest 提交前用 `commit()` 写入，供跨进程恢复使用）。
- 通知：channel `releasekite_update`，进度 ID 4201，完成 ID 4202，更新可用 ID 4204，暂停 ID 4206；PendingIntent requestCode 4203/4205/4207/4208/4209；小图标 `R.drawable.releasekite_ic_notification`。更新可用通知（0.11.0）只打开宿主、不带 `EXTRA_INSTALL_UPDATE`；下载完成通知会取消更新可用通知。
- FileProvider authority：`"${context.packageName}.releasekite.updates"`。
- 0.7.0 安装结果接收器（均 `exported=false`，由库清单声明）：`io.github.releasekite.internal.InstallResultReceiver`（action `io.github.releasekite.action.INSTALL_STATUS`，PackageInstaller 状态回调）与 `io.github.releasekite.internal.PackageReplacedReceiver`（action `android.intent.action.MY_PACKAGE_REPLACED`）。0.7.2 起接收器在 `onReceive` 用 `goAsync()` 把持久化/通知工作切到后台线程并捕获异常；`PackageReplacedReceiver` 仅在存在 `installerLaunchedVersion`/`downloadedVersion` 标记时记录 `SUCCESS`。
- Worker：`io.github.releasekite.internal.ReleaseKiteDownloadWorker`；唯一工作名 `releasekite-update-download`，tag `releasekite-update`；无 Network/Storage 约束。
- 0.11.0 周期 Worker：`io.github.releasekite.internal.ReleaseKitePeriodicCheckWorker`；唯一周期工作名与 tag 均为 `releasekite-periodic-check`，无输入 Data；调用 `ReleaseKite.manager.checkForUpdateInBackground()`；发现可提示新版本发更新可用通知，无更新/灰度未命中/已取消/`NoRelease`/`Skipped` 取消该通知；普通检查失败记录日志并保留现有缓存/phase 与周期任务，不修改下载/安装流程。宿主多进程/自定义 `WorkerFactory` 需同时支持该 Worker 构造器（consumer rules 已保留）。
- 更新可用通知清理（0.11.0）：Manager 在 `dismiss()`、关闭自动检查、切换通道、前台检查完成、开始/恢复下载、后台下载完成时调用 `UpdateNotifier.cancelUpdateAvailable()`；Android 默认实现清除 ID 4204（`notifyDownloadComplete` 也会取消）。下载完成通知 ID 4202 与更新可用通知互不复用。
- 0.13.0 通知栏下载控制：进度通知 4201 带「暂停」Action；暂停态由 `UpdateManager` 调用 `UpdateNotifier.notifyDownloadPaused()`，Android 默认实现发送独立暂停通知 4206（`setOngoing(false)`，带「继续」Action）；暂停通知与 Worker 的进度/FGS 通知 ID 分离，Worker 取消只清理 4201。Manager 在继续、取消、切换通道、开始新检查、清理失效暂停快照时调用 `cancelDownloadPaused()`；Init 恢复有效暂停快照时重新发送暂停通知。
- 0.13.0 广播接收器：`io.github.releasekite.internal.DownloadControlReceiver`（`exported=false`），action `io.github.releasekite.action.PAUSE_DOWNLOAD` / `RESUME_DOWNLOAD`，仅通过库内显式 `PendingIntent.getBroadcast`（`FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`，requestCode 4207/4208）触发；Intent 不带配置/下载地址/鉴权信息，接收器只调用已初始化的 `ReleaseKite.manager`，未初始化时安全记录日志并忽略；不从 Intent 重建配置。
- Worker input keys：`version`、`apk_url`、`apk_size`、`sha256`、`sha256_url`、`html_url`、`repository`、`file_prefix`、`user_agent`、`mirrors`（`\n` 分隔）、`require_checksum`、`timeout_ms`、`segments`（默认 1；`0`=自适应，`1`=关闭，`2..16`=固定；负值等非法值安全回退 `1`）、`adaptive_segments_unmetered_only`（默认 `true`，仅 `segments=0` 生效）、`max_bytes_per_second`（默认 `0`，0=不限速，负值安全回退 `0`）、`network_policy`（0.9.0，默认 `ANY`，支持 `UNMETERED_ONLY`）、`download_host_allowlist`（0.9.0，`\n` 分隔 host，缺省空集合）；output：`apk_path`、`failure`（**固定字符串编码**，见下）、`network_policy_blocked`（0.9.0，布尔，默认 false）。不保留 `installed_already`：目标版本已安装时 Worker 返回 `Result.success()` 且无 `apk_path`，Manager 按 SUCCEEDED + 无 apkPath 清理。
- 进度通知（前台服务/通知栏）是 Android 实现细节：`AndroidUpdateNotifier` 可提供 `progressNotification()/notifyProgress()/cancelProgress()` 等 public 方法供 Worker 使用；0.13.0 起 `pausedNotification()`/`notifyDownloadPaused()`/`cancelDownloadPaused()` 由 `UpdateNotifier` 回调接入 Manager，`progressNotification()` 带暂停 Action、暂停通知带继续 Action。0.6.1 起 `progressNotification()/notifyProgress()` 追加可选 `bytesPerSecond: Long = 0L`、`etaSeconds: Long = -1L` 参数（旧调用兼容）；通知文案展示速度与 ETA（未知 ETA 只显示速度，无速度样本保持百分比文案）。
- `UpdateDownloadContract.encodeUpdateFailure/decodeUpdateFailure` 使用**固定字符串**（不受 R8/
  混淆影响）：Http 为 `Http:<code>:<rateLimited>`，其余为与失败名一致的稳定字符串
  （`Network`、`Timeout`、`Parse`、`NoRelease`、`IncompleteRelease`、`NoChecksum`、
  `ChecksumMismatch`、`ApkInvalid`、`InsufficientSpace`、`InstallPermission`、
  `InstallFailed`、`FileUnavailable`、`Cancelled`、`ReleaseUnavailable`）；未知值解码为
  `Network`。**不要**使用 `failure::class.simpleName` 之类依赖运行时类名的编码。

## 3. `releasekite-compose`（包 `io.github.releasekite.compose`）

```kotlin
data class ReleaseKiteActions(
    val onDownload: () -> Unit,
    val onDismiss: () -> Unit,
    val onRetry: () -> Unit,
    val onOpenInstallSettings: () -> Unit,
    val onPause: () -> Unit = {},    // 0.8.0：下载中「暂停」
    val onResume: () -> Unit = {},   // 0.8.0：暂停态「继续下载」
)

data class ReleaseKiteDialogStyle(
    val shape: Shape = RoundedCornerShape(24.dp),
    val containerColor: Color? = null,
)

@Composable fun ReleaseKiteHost(
    modifier: Modifier = Modifier,
    manager: UpdateManager = ReleaseKite.manager,
    requestNotificationPermission: Boolean = true,
    style: ReleaseKiteDialogStyle = ReleaseKiteDialogStyle(),
)

@Composable fun ReleaseKiteUpdateDialog(
    state: UpdateUiState,
    actions: ReleaseKiteActions,
    modifier: Modifier = Modifier,
    style: ReleaseKiteDialogStyle = ReleaseKiteDialogStyle(),
)

@Composable fun ReleaseKiteUpdateRow(state: UpdateUiState, onClick: () -> Unit, modifier: Modifier = Modifier)
@Composable fun ReleaseKiteUpdateRow(manager: UpdateManager, modifier: Modifier = Modifier)

@Composable fun ReleaseKiteSettingsSection(
    state: UpdateUiState,
    onAutoCheckChange: (Boolean) -> Unit,
    onChannelChange: (UpdateChannel) -> Unit,
    onResetRouteHealth: () -> Unit,
    modifier: Modifier = Modifier,
)
@Composable fun ReleaseKiteSettingsSection(manager: UpdateManager, modifier: Modifier = Modifier)
```
- 可见 phase 与取消规则、按钮、进度、失败文案、设置行状态与 ZhiBox `AppUpdateDialog.kt` 完全一致。
- `ReleaseKiteHost` 负责 `onAppEntered`（每进程一次）、`onAppResumed`、前后台、通知权限请求；UI 只用 `stringResource`，资源前缀 `releasekite_`；0.6.1 起设置行下载态展示速度/ETA，弹窗下载态在无速度样本时展示准备提示、校验态展示完整性与签名说明；0.7.0 起 `InstallNotCompleted` 按 `reason`（取消/拦截/失败/未知）展示对应中英文文案，并在有 `detail` 时展示系统诊断文本；0.8.0 起暂停态展示标题「Download paused / 下载已暂停」、暂停提示、进度与「Resume download / 继续下载」按钮，非暂停下载态提供「Pause / 暂停」按钮（`onPause`/`onResume` 默认 no-op，Host 自动接 Manager）；暂停态不可通过返回键/点外部关闭，设置行显示「Download paused · N% · downloaded / total / 下载已暂停 · N% · downloaded / total」；0.9.0 起
`DownloadFailed(networkPolicyBlocked=true)` 弹窗显示「Wi‑Fi required / 需要 Wi‑Fi」与重试按钮，设置行显示
「Wi‑Fi required, tap to retry / 需要 Wi‑Fi，点击重试」。
- 默认英文，`values-zh-rCN` 中文；失败原因全覆盖；`testTag` 字符串：
  `releasekite_update_dialog`、`releasekite_update_now`、`releasekite_update_later`、
  `releasekite_update_retry`、`releasekite_update_settings`、`releasekite_update_row`；
  0.8.0 补充 `releasekite_update_pause`、`releasekite_update_resume`（暂停/继续按钮）。
  这些 tag 值属于稳定契约（宿主自动化/截图走查可按字符串匹配）；但常量对象
  `io.github.releasekite.compose.ReleaseKiteTestTags` 是 **internal**，不是公开 API，
  宿主不要 import，需要时用字面量或在宿主测试中自建常量。

## 4. `releasekite-source-gitea`（可选，0.10.0，包 `io.github.releasekite.gitea`）

纯 JVM 可选模块，`api(project(":releasekite-core"))`，不进入默认依赖图；用于 Gitea API v1。

```kotlin
class GiteaUpdateSource(
    baseUrl: String,                              // HTTPS；含可选路径前缀，不得带 query/fragment
    config: ReleaseKiteConfig,                    // 复用 repository/apkAssetPattern/checksum/metadata/requireChecksum/userAgent/downloadHostAllowlist
    tokenProvider: (() -> String?)? = null,        // 可选；Authorization: token <token>
    openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    perPage: Int = UpdateDefaults.RELEASES_PER_PAGE, // beta 列表 limit，1..100
) : UpdateSource
```

- 端点：Stable `GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases/latest`（返回 draft/prerelease 时按
  `NoRelease` 失败安全处理）；Beta `GET {baseUrl}/api/v1/repos/{owner}/{repo}/releases?limit=N`，忽略 draft，
  取含 prerelease 的最高 SemVer；返回通道按 release.prerelease 标为 BETA/STABLE；
- 鉴权：`tokenProvider` 返回非空/非空白时发送 `Authorization: token <token>`，仅首跳发送；provider 抛出/
  空白/未提供均按无 token 处理；重定向不转发 token，且 API 重定向只允许同一 base host；token 不落盘、不日志；
- 网络边界：API/metadata 的 HTTPS、重定向、host 白名单与取消断连复用 core `SafeHttpClient`；取消/超时在
  建连、响应头与响应体阶段均立即 `disconnect`；
- 资产：`apkAssetPattern` 必须命中恰好一个 APK；`browser_download_url` 必须 `https://`；校验值优先
  Attachment `digest`（`sha256:<hex>`），回退同前缀 `.sha256`；`requireChecksum=true` 且均无 → `NoChecksum`；
- 元数据：若 `metadataAssetSuffix != null` 且存在 `-update.json` 资产，源从 `downloadHostAllowlist` +
  base host 中的受信 HTTPS host 拉取并合并 `UpdateMetaParser`；仅 base host 附带 token；失败/坏 JSON
  回退默认 100%/非强制，不阻断更新；
- 错误映射：404 → `NoRelease`；403/429 → `Http(code, rateLimited=429 或 X-RateLimit-Remaining=0)`；
  其他非 2xx → `Http(code)`；超时/IO → `Timeout`/`Network`；JSON/字段非法 → `Parse`（含 Beta 列表中
  非 draft 候选的 `tag_name` 全部不可解析；部分可解析时取最高合法候选）；缺/多 APK → `IncompleteRelease`；
- 资产下载不在此模块内：公共/预签名资产由 `ReleaseKiteConfig.downloadHostAllowlist` 走内置 Worker；
  私有资产需宿主注入 `downloadScheduler` + `HttpUpdateDownloader.requestHeadersProvider`；
- 不实现 ETag/304 条件请求（后续可按需扩展）；`perPage` 仅取列表第一页（默认 10 条），需要更多候选时
  可提高 `perPage`。

## 5. `releasekite-source-gitee`（可选，0.12.0，包 `io.github.releasekite.gitee`）

纯 JVM 可选模块，`api(project(":releasekite-core"))`，不进入默认依赖图；用于 Gitee API v5。

```kotlin
class GiteeUpdateSource(
    baseUrl: String,                              // HTTPS 站点根（如 https://gitee.com；误传 /api/v5 末尾会自动归一化）
    config: ReleaseKiteConfig,                    // 复用 repository/apkAssetPattern/checksum/metadata/requireChecksum/userAgent/downloadHostAllowlist
    tokenProvider: (() -> String?)? = null,        // 可选 Gitee access_token（私有仓库）；公开仓库无需
    openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    perPage: Int = 20,                            // releases 列表每页数量，1..100（只取第一页）
) : UpdateSource
```

- 端点（API base = `{baseUrl}/api/v5/repos/{owner}/{repo}`）：
  - Stable：先 `GET .../releases/latest`；若响应 `draft` 或 `prerelease`，回退
    `GET .../releases?page=1&per_page={perPage}&direction=desc`，过滤 draft/prerelease 后取最高 SemVer；
  - Beta：`GET .../releases?page=1&per_page={perPage}&direction=desc`，过滤 draft 后取最高 SemVer（含 prerelease）；
    返回通道按选中 Release 的 `prerelease` 字段标为 `BETA`/`STABLE`（若最高为正式版则返回 STABLE）；
  - 资产：`GET .../releases/{id}/attach_files?page=1&per_page=100`（仅第一页最多 100 个附件）；Release `assets` 中的
    源码 archive 不参与 APK 选择；
- 鉴权：公开仓库无需 token；`tokenProvider` 返回非空/非空白时作为 query `access_token` 附加到 API 及同 host
  metadata URL（token 经 URL 编码）；`tokenProvider` 抛异常、返回空白或省略按无 token；重定向不保留初始 query
  token、不落盘、不写日志、不进入 `UpdateInfo`；私有仓库的资产下载鉴权仍由宿主注入 `downloadScheduler`；
- 解析：版本取 `tag_name`（去开头 `v`/`V`，必须可解析 SemVer）；`title` 取 `name`（空回退 tag）、`notes` 为 `body`
  markdown→纯文本、`publishedAt` 取 `created_at`（回退 `published_at`）、`htmlUrl` 派生为
  `{baseUrl}/{owner}/{repo}/releases/tag/{tag}`；`apkSizeBytes` 取附件 `size`（缺失 0）；
- 资产：`apkAssetPattern` 必须恰好命中一个附件；`browser_download_url` 必须 `https://`；Gitee v5 附件无 digest，
  但若未来响应含 `digest`（`sha256:<hex>`）则优先；否则回退附件名 `<apkName> + checksumAssetSuffix`；`requireChecksum=true`
  且两者皆无 → `NoChecksum`；
- 元数据：若 `metadataAssetSuffix != null` 且存在匹配附件，从受信 HTTPS host（base host、官方 `foruda.gitee.com` 与
  `downloadHostAllowlist`）拉取并合并 `UpdateMetaParser`；仅 host == base host 时附加 token；失败/坏 JSON 回退
  100%/非强制；`metadataAssetSuffix=null` 关闭；
- 错误映射：404 → `NoRelease`；403/429 → `Http(code, rateLimited=true)`（Gitee 实测限额返回 403 且无 X-RateLimit 头）；其他非 2xx →
  `Http(code)`；超时/IO → `Timeout`/`Network`；JSON/附件非法/全部 tag 不可解析 → `Parse`；缺/多 APK →
  `IncompleteRelease`；
- 传输边界：API/metadata 请求复用 core `SafeHttpClient` 的重定向/HTTPS/host 白名单/取消断连；Gitee 列表只取第一页，
  匿名 API 实测限流约 60 次/小时；不实现 ETag/304；
- 下载：Gitee 附件 URL 的初始 host 通常为 `gitee.com`，会重定向到 `foruda.gitee.com` 的签名地址；使用内置
  `HttpUpdateDownloader` 时 `downloadHostAllowlist` 应包含 `gitee.com` 与 `foruda.gitee.com`（或按 §2.1 注入
  `downloadScheduler`）。实测附件 CDN 对 Range 请求返回 200 全量、无 `Content-Range`，因此多分片/断点续传不可依赖，
  下载器回退单流；私有资产下载不在此模块内。

## 6. 构建/测试命令

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :releasekite-core:test
./gradlew :releasekite:testDebugUnitTest
./gradlew :releasekite-compose:testDebugUnitTest
./gradlew :releasekite-source-gitea:test
./gradlew :releasekite-source-gitee:test
./gradlew :sample:assembleDebug
# 发布门禁（CI 同款）
./gradlew :releasekite:assembleRelease :releasekite-compose:assembleRelease :releasekite-source-gitea:jar :releasekite-source-gitee:jar :sample:assembleRelease
./gradlew :releasekite:lintRelease :releasekite-compose:lintRelease :sample:lintRelease
./gradlew :releasekite-core:publishToMavenLocal :releasekite:publishToMavenLocal :releasekite-compose:publishToMavenLocal :releasekite-source-gitea:publishToMavenLocal :releasekite-source-gitee:publishToMavenLocal
```

## 7. 文件所有权

| owner | 写入范围 |
|---|---|
| Lead | `settings.gradle.kts`、根 `build.gradle.kts`、`gradle.properties`、`gradle/**`、`gradlew*`、`.gitignore`、`docs/API_CONTRACT.md` |
| core-eng | `releasekite-core/**` |
| platform-eng | `releasekite/**` |
| compose-eng | `releasekite-compose/**` |
| release-eng | `sample/**`、`docs/**`（除 API_CONTRACT.md）、`samples/**`、`README.md`、`CHANGELOG.md`、`LICENSE`、`NOTICE`、`jitpack.yml`、`.github/**` |

下载目标单独保存于 `releasekite_download_target`，与 WorkRequest id 原子绑定后再提交任务。
恢复 WAITING/RUNNING/SUCCEEDED 时优先使用该目标，不使用可能已刷新为其他版本的检查缓存。
错误输出使用固定字符串编码，不依赖混淆后的运行时类名。
Android 适配层不接管缺少 workId 绑定目标的旧任务；未完成任务会取消并保留半包，供用户重新发起下载。

`enqueue` 必须先同步调用 `onRequestId` 完成代际校验；回调抛异常时原样传播，不能修改下载目标或提交 WorkRequest。校验通过后，在调度器锁内持久化 target 并提交任务。
`ReleaseKiteHost` 的前台引用由各自观察者持有，STOP 或移出组合时只归还一次。
