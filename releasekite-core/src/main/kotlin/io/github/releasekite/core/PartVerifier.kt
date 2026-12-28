package io.github.releasekite.core

import io.github.releasekite.core.internal.sha256Hex
import java.io.File

/**
 * 下载产物校验与落地：非空检查、声明大小、整文件 SHA-256、原子 rename。
 *
 * 所有失败都转换为带分类的 [UpdateException]，并在校验失败时清理 `.part`，
 * 不把坏文件留给安装器（回归提交 ac810ad）。
 */
internal class PartVerifier(
    private val digest: (File) -> String = { sha256Hex(it) },
) {
    fun verifyAndFinalize(
        part: File,
        target: File,
        info: UpdateInfo,
        expectedSha: String?,
    ) {
        if (!part.isFile || part.length() == 0L) {
            part.delete()
            throw UpdateException(UpdateFailure.Network, "下载内容为空")
        }
        if (info.apkSizeBytes > 0 && part.length() != info.apkSizeBytes) {
            part.delete()
            throw UpdateException(UpdateFailure.ChecksumMismatch, "APK 大小不符")
        }
        if (expectedSha != null) {
            val actualSha = digest(part)
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                part.delete()
                throw UpdateException(UpdateFailure.ChecksumMismatch)
            }
        }
        if (target.isFile) target.delete()
        if (!part.renameTo(target)) {
            part.delete()
            throw UpdateException(UpdateFailure.FileUnavailable, "APK 落盘失败")
        }
    }
}
