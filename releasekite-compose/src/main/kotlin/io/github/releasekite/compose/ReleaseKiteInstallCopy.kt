package io.github.releasekite.compose

import io.github.releasekite.core.InstallOutcomeKind

/** 安装未完成原因 → 弹窗正文/设置行文案资源；Dialog 与 Row 共用同一映射。 */
internal data class InstallReasonCopy(
    val dialogMessageRes: Int,
    val rowTextRes: Int,
)

internal fun installReasonCopy(reason: InstallOutcomeKind): InstallReasonCopy = when (reason) {
    InstallOutcomeKind.CANCELLED -> InstallReasonCopy(
        dialogMessageRes = R.string.releasekite_dialog_install_cancelled_message,
        rowTextRes = R.string.releasekite_row_install_cancelled,
    )

    InstallOutcomeKind.BLOCKED -> InstallReasonCopy(
        dialogMessageRes = R.string.releasekite_dialog_install_blocked_message,
        rowTextRes = R.string.releasekite_row_install_blocked,
    )

    InstallOutcomeKind.FAILED -> InstallReasonCopy(
        dialogMessageRes = R.string.releasekite_dialog_install_failed_message,
        rowTextRes = R.string.releasekite_row_install_failed,
    )

    InstallOutcomeKind.SUCCESS,
    InstallOutcomeKind.UNKNOWN,
    -> InstallReasonCopy(
        dialogMessageRes = R.string.releasekite_dialog_install_not_completed_message,
        rowTextRes = R.string.releasekite_row_install_not_completed,
    )
}
