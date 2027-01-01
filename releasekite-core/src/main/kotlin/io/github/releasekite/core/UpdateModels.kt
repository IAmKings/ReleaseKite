package io.github.releasekite.core

/**
 * 应用内更新的纯数据模型与状态机（逐段移植 ZhiBox `UpdateModels.kt` 的模型部分）。
 *
 * 与源相比只做两类变化：
 * - 去掉 `BuildConfig.VERSION_NAME` 依赖：当前版本由 [UpdateEnvironment] / 构造参数注入；
 * - 与配置泛化对齐：`notes` 不再写中文兜底（空串由 UI 显示本地化占位）。
 */

/** 更新通道：stable 只看正式版；beta 在 GitHub prerelease 中取最高 semver。 */
enum class UpdateChannel { STABLE, BETA }

/** 触发来源：自动（冷启动）或手动（设置里「检查更新」）。 */
enum class UpdateTrigger { AUTO, MANUAL }

/** 一条可下载的更新信息（GitHub release + 资产 + 校验值）。 */
data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val title: String,
    /** 更新说明（已 markdown→纯文本）；可为空串，占位文案由 UI 负责。 */
    val notes: String,
    val publishedAt: String?,
    val htmlUrl: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    /** 优先取 GitHub API 资产 digest；为空时用 [sha256Url] 回退下载 `.sha256` 文件。 */
    val sha256: String?,
    val sha256Url: String?,
    val channel: UpdateChannel = UpdateChannel.STABLE,
    /** 灰度比例（0..100；默认 100 = 全量）。 */
    val rolloutPercent: Int = 100,
    /** 强制更新下限（当前版本低于它时必须更新）；null = 不强制。 */
    val minSupportedVersion: String? = null,
    /** `update.json` 元数据资产地址（内部用，不展示）。 */
    val metaUrl: String? = null,
)

/** 失败原因（core 不引资源 ID，由 UI 层映射为可读文案）。 */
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

    /** 下载时 Release 资产已不存在（404/410）：版本已下架，应清缓存并重新检查。 */
    data object ReleaseUnavailable : UpdateFailure
}

/** 携带结构化失败原因的异常；manager 以此切换状态机。 */
class UpdateException(
    val failure: UpdateFailure,
    message: String? = null,
) : Exception(message ?: failure.toString())

/**
 * 更新服务状态机（UI 只读；所有流转只在 [UpdateManager] 内发生）。
 */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase

    data class Checking(val trigger: UpdateTrigger) : UpdatePhase

    data class UpToDate(val trigger: UpdateTrigger, val versionName: String) : UpdatePhase

    data class Available(
        val trigger: UpdateTrigger,
        val info: UpdateInfo,
        /** 强制更新：弹窗不可取消（连续下载失败达到阈值后允许暂时退出）。 */
        val forced: Boolean = false,
    ) : UpdatePhase

    /** 新版本正在分批推送（命中灰度才提示）。 */
    data class RolloutPending(val info: UpdateInfo, val rolloutPercent: Int) : UpdatePhase

    data class Downloading(
        val info: UpdateInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
        /** 最近采样窗口的下载速度（bytes/s）；0 表示尚无有效样本。 */
        val bytesPerSecond: Long = 0L,
        /** 预计剩余秒数；-1 表示总大小/速度未知。 */
        val etaSeconds: Long = -1L,
        /** 0.8.0：用户暂停态；进度/字节保留，速度/ETA 归零，不触发失败弹窗。 */
        val paused: Boolean = false,
        /** 0.14.0：当前/下一次自动重试序号；0 表示首次尝试或未处于重试计划。 */
        val autoRetryNumber: Int = 0,
        /** 0.14.0：下一次自动重试的绝对墙上时钟时间；0 表示不在退避等待（或重试已开始运行）。 */
        val nextRetryAtMillis: Long = 0L,
    ) : UpdatePhase

    data class Verifying(val info: UpdateInfo) : UpdatePhase

    data class NeedInstallPermission(val info: UpdateInfo) : UpdatePhase

    /**
     * 用户从系统安装器返回，但 versionCode 未变化：安装被取消或被系统拦截
     * （如 Play Protect「已屏蔽有害应用」）。
     *
     * Launched 只代表 Intent 已发出；本状态由 [UpdateManager.onAppResumed] /
     * 冷启动时的 versionCode 比对得出，用于把「安装没成功」暴露给宿主 UI。
     */
    data class InstallNotCompleted(
        val info: UpdateInfo,
        /** 0.7.0 安装结果细分；旧版无法判定时为 UNKNOWN。 */
        val reason: InstallOutcomeKind = InstallOutcomeKind.UNKNOWN,
        /** 系统安装器/Play Protect 返回的诊断文本（可能为空）。 */
        val detail: String? = null,
    ) : UpdatePhase

    data class CheckFailed(val trigger: UpdateTrigger, val failure: UpdateFailure) : UpdatePhase

    data class DownloadFailed(
        val info: UpdateInfo,
        val failure: UpdateFailure,
        val forced: Boolean = false,
        /** 强制更新连续失败后允许暂时退出，避免永久锁死。 */
        val escapeAllowed: Boolean = false,
        /** 0.9.0：由计量网络策略拦截（非真实网络/下载错误），UI 应提示连接 Wi‑Fi 后重试。 */
        val networkPolicyBlocked: Boolean = false,
    ) : UpdatePhase
}

/** 供 Compose 消费的完整状态（Dialog 与设置行共用）。 */
data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val currentVersionName: String,
    val lastCheckAtMillis: Long = 0L,
    /** 自动检查开关（默认开；关闭后仅手动检查）。 */
    val autoCheckEnabled: Boolean = true,
    /** 更新通道（stable/beta）。 */
    val channel: UpdateChannel = UpdateChannel.STABLE,
    /** 配置是否允许 Beta 通道（UI 决定是否展示切换项）。 */
    val betaChannelEnabled: Boolean = true,
    /** 下载线路健康（直连/镜像；诊断展示）。 */
    val routeHealth: Map<String, RouteHealth> = emptyMap(),
    /** 强制更新失败后是否允许暂时退出。 */
    val forcedEscapeAllowed: Boolean = false,
)

/**
 * 宿主可观测事件（0.7.0）：`UpdateManager.events` 以 SharedFlow 广播，best-effort、不阻塞状态机。
 */
sealed interface UpdateEvent {
    /** 检查完成；成功时 info 非空，失败时 failure 非空。 */
    data class CheckCompleted(
        val trigger: UpdateTrigger,
        val info: UpdateInfo?,
        val failure: UpdateFailure?,
    ) : UpdateEvent

    /** 用户/宿主发起下载，进入下载态。 */
    data class DownloadStarted(val info: UpdateInfo) : UpdateEvent

    /** 下载且校验通过、待安装记录已落库。 */
    data class DownloadCompleted(val info: UpdateInfo, val apkPath: String?) : UpdateEvent

    /** 下载失败（含校验/落库失败分类）。 */
    data class DownloadFailed(val info: UpdateInfo, val failure: UpdateFailure) : UpdateEvent

    /** 已向系统安装器发起安装（Intent 已发出或 PackageInstaller 会话已提交）。 */
    data class InstallStarted(val info: UpdateInfo) : UpdateEvent

    /** 安装流程得到结果（细分成功/用户取消/Play Protect 拦截/失败/未知）。 */
    data class InstallFinished(
        val versionName: String,
        val outcome: InstallOutcome,
    ) : UpdateEvent
}

/**
 * 后台周期检查结果（0.11.0；供 Android 周期 Worker 决定是否发「发现新版本」通知）。
 *
 * - 后台检查不打断下载/安装流程，但会更新缓存/节流时间戳，并在应用后台且非 busy 时同步可展示的 UI phase（不发 UpdateEvent）；
 * - [UpdateAvailable] 仅在版本更新、未处于灰度未命中/用户已取消提示时返回；
 * - 强制更新优先于 dismissed 与灰度（与前台检查一致）。
 */
sealed interface BackgroundCheckResult {
    /** 有可提示的新版本；[forced] 表示当前版本低于 `minSupportedVersion`。 */
    data class UpdateAvailable(val info: UpdateInfo, val forced: Boolean = false) : BackgroundCheckResult

    /** 当前已是最新（或服务端返回版本不高于当前版本）。 */
    data class UpToDate(val info: UpdateInfo) : BackgroundCheckResult

    /** 命中灰度但当前安装不在投放比例内，不通知。 */
    data class RolloutPending(val info: UpdateInfo) : BackgroundCheckResult

    /** 用户已取消过该版本的自动提示，不通知。 */
    data class Dismissed(val info: UpdateInfo) : BackgroundCheckResult

    /** 网络/解析等检查失败；沿用既有失败分类。 */
    data class Failed(val failure: UpdateFailure) : BackgroundCheckResult

    /** 自动检查关闭、应用在前台或下载/安装流程进行中，本次跳过且不发通知。 */
    data object Skipped : BackgroundCheckResult
}

/**
 * 0.8.0 暂停快照：跨进程恢复暂停态所需的最小状态（目标版本 + 进度）。
 * 下载文件本身的 `.part`/分片进度由下载器保留，本快照只用于 UI 与重建任务。
 *
 * [pausedAtMillis] 位于末尾并保留默认值：0.8.1 曾移除该公开参数导致兼容回退，
 * 后续补丁恢复以兼容 0.8.0 的命名参数/位置调用与快照往返；恢复决策不依赖该时间戳。
 */
data class PausedDownload(
    val info: UpdateInfo,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = info.apkSizeBytes,
    val pausedAtMillis: Long = 0L,
)

/**
 * 0.14.0：下载自动重试的跨进程持久化状态。
 *
 * [autoRetryNumber] 是已安排/正在执行的第几次自动重试（1..maxRetries）；
 * [nextRetryAtMillis] 是下一次自动重试的绝对墙上时钟时间；[updatedAtMillis]
 * 用于 TTL 清理与诊断。只保存公开 Release 元数据与重试计数，不包含鉴权信息。
 */
data class DownloadRetryState(
    val info: UpdateInfo,
    val channel: UpdateChannel,
    val autoRetryNumber: Int,
    val nextRetryAtMillis: Long,
    val updatedAtMillis: Long = 0L,
    /** 0.14.0：当前重试槽位已绑定的 Work id；null=尚未绑定/等待首次入队。 */
    val workId: String? = null,
)
