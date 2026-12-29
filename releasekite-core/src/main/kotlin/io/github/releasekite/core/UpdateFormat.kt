package io.github.releasekite.core

/**
 * 0.7.2：download 展示层的共享格式化工具（Android 通知栏与 Compose 共用，避免模块间重复 ETA 逻辑）。
 */
object UpdateFormat {
    /** 预计剩余时间（秒）；负数/未知返回 null；格式为 45s / 2m 5s / 1h 2m。 */
    fun formatEta(etaSeconds: Long): String? {
        if (etaSeconds < 0L) return null
        val hours = etaSeconds / 3600L
        val minutes = (etaSeconds % 3600L) / 60L
        val seconds = etaSeconds % 60L
        return when {
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }
}
