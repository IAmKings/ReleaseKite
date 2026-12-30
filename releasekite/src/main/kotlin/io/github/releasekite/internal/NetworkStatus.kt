package io.github.releasekite.internal

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * 一次网络能力快照：互联网可用性、是否非计量（Wi‑Fi/以太网）与下行带宽估计。
 *
 * `ACCESS_NETWORK_STATE` 缺失或系统读取异常时按保守值返回（允许联网、按计量网络处理），
 * 由调用方记录可诊断警告，绝不因权限缺失抛出到宿主/Worker 崩溃。
 */
internal data class NetworkStatus(
    val hasInternet: Boolean,
    val isUnmetered: Boolean,
    val downstreamBandwidthBytesPerSecond: Long,
)

internal fun networkStatus(
    context: Context,
    log: (String, Throwable?) -> Unit,
): NetworkStatus {
    val manager = try {
        context.getSystemService(ConnectivityManager::class.java)
    } catch (e: Exception) {
        log(
            "ReleaseKite：读取网络状态失败（请确认 INTERNET/ACCESS_NETWORK_STATE 权限未被宿主移除）",
            e,
        )
        return NetworkStatus(hasInternet = true, isUnmetered = false, downstreamBandwidthBytesPerSecond = 0L)
    } ?: return NetworkStatus(hasInternet = true, isUnmetered = true, downstreamBandwidthBytesPerSecond = 0L)
    return try {
        val network = manager.activeNetwork
            ?: return NetworkStatus(hasInternet = false, isUnmetered = false, downstreamBandwidthBytesPerSecond = 0L)
        val capabilities = manager.getNetworkCapabilities(network)
            ?: return NetworkStatus(hasInternet = false, isUnmetered = false, downstreamBandwidthBytesPerSecond = 0L)
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isUnmetered = hasInternet &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val bandwidth = if (hasInternet) {
            capabilities.linkDownstreamBandwidthKbps.toLong() * 1024L / 8L
        } else {
            0L
        }
        NetworkStatus(hasInternet, isUnmetered, bandwidth)
    } catch (e: SecurityException) {
        log(
            "ReleaseKite：缺少 ACCESS_NETWORK_STATE 权限，无法判断网络/计量状态；" +
                "请确认库 AndroidManifest 权限未被宿主移除（按计量网络保守处理）",
            e,
        )
        NetworkStatus(hasInternet = true, isUnmetered = false, downstreamBandwidthBytesPerSecond = 0L)
    } catch (e: Exception) {
        log("ReleaseKite：读取网络状态异常，继续按默认网络处理", e)
        NetworkStatus(hasInternet = true, isUnmetered = false, downstreamBandwidthBytesPerSecond = 0L)
    }
}
