package io.github.releasekite.core

import java.io.File

/**
 * APK 安装与校验契约。
 *
 * 移植自 ZhiBox `UpdateInstaller.kt`：接口留在 core，Android 实现（FileProvider +
 * `ACTION_VIEW` + `canRequestPackageInstalls`）留在 `releasekite` 模块。
 */

/** 安装器实现路径：旧系统安装 Intent（默认，兼容）或 PackageInstaller 会话。 */
enum class UpdateInstallMode {
    /** 通过 FileProvider + ACTION_VIEW 拉起系统安装器（旧行为，无法拿到细分结果）。 */
    LEGACY_INTENT,

    /** 通过 PackageInstaller 会话安装，状态回调可细分取消/拦截/失败（0.7.0）。 */
    PACKAGE_INSTALLER,
}

/** 安装流程终态/未完成原因（0.7.0 安装结果细分）。 */
enum class InstallOutcomeKind {
    SUCCESS,
    CANCELLED,
    BLOCKED,
    FAILED,
    UNKNOWN,
}

/** 一次安装的结果；`message` 保留系统返回的诊断文本（可能为空）。 */
data class InstallOutcome(
    val versionName: String,
    val kind: InstallOutcomeKind,
    val message: String? = null,
)

/** APK 安装结果（manager 据此切换状态机）。 */
sealed interface InstallResult {
    /** 已拉起系统安装器（应用会进入后台）。 */
    data object Launched : InstallResult

    /** 缺少「安装未知应用」授权，需要用户去系统设置。 */
    data object PermissionRequired : InstallResult

    data class Failed(val failure: UpdateFailure) : InstallResult
}

/** APK 包名/版本号/签名校验（安装前的最后一道防线）。 */
interface ApkValidator {
    /** 通过返回 null；不通过返回对应失败原因。 */
    fun validate(apk: File): UpdateFailure?
}

/**
 * 系统安装器封装：
 * - Android 8+ 需要 `canRequestPackageInstalls()`（REQUEST_INSTALL_PACKAGES + 用户授权）；
 * - 通过 FileProvider 把工作目录下的 APK 交给安装器；
 * - 只允许安装本应用自身（包名/versionCode/签名由平台的 [ApkValidator] 校验）。
 */
interface UpdateInstaller {
    fun canInstallPackages(): Boolean

    /** 拉起安装器；**实现负责切 Main 线程**（契约 §1.9 替换点）。 */
    suspend fun install(apk: File): InstallResult

    /**
     * 0.7.0 可选重载：同时传入目标版本名，供 PackageInstaller 结果回调关联版本。
     * 默认实现回退到 [install]；旧自定义 [UpdateInstaller] 无需实现。
     */
    suspend fun install(apk: File, versionName: String): InstallResult = install(apk)

    /** 打开「安装未知应用」授权设置页（实现内部处理 Activity/Context 细节）。 */
    fun openInstallPermissionSettings()
}
