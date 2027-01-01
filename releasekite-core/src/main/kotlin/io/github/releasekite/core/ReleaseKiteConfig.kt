package io.github.releasekite.core

import io.github.releasekite.core.internal.DEFAULT_FILE_PREFIX
import io.github.releasekite.core.internal.sanitizeFilePrefix

/**
 * 0.9.0 下载网络策略：
 * - [ANY]：任意有网网络均可下载（默认，兼容 0.8.x 行为）；
 * - [UNMETERED_ONLY]：仅 Wi‑Fi/以太网等非计量网络允许下载，计量网络在 Worker 预检阶段拦截。
 */
enum class DownloadNetworkPolicy { ANY, UNMETERED_ONLY }

/** 0.9.0 自定义下载源 host 校验（纯 host，禁止空白、路径与端口）。 */
internal fun isValidDownloadHost(host: String): Boolean =
    host.isNotBlank() && host.none { it.isWhitespace() || it == '/' || it == ':' }

/** 0.9.0 自定义下载源 host 归一化：去空白、小写并过滤非法项。 */
internal fun normalizeDownloadHosts(hosts: Set<String>): Set<String> =
    hosts.map { it.trim().lowercase() }.filter(::isValidDownloadHost).toSet()

/**
 * ReleaseKite 的全局配置（宿主 App 在初始化时提供一次）。
 *
 * 相对 ZhiBox `UpdateConfig`（编译期常量 + `BuildConfig`）的泛化点：
 * - 仓库/资产命名不再是硬编码常量，`apkAssetPattern` / `checksumAssetSuffix` /
 *   `metadataAssetSuffix` / `downloadFilePrefix` 全部可配；
 * - 校验强度可降级（`requireChecksum=false`，仅大小 + 安装校验）；
 * - 元数据资产可整体关闭（`metadataAssetSuffix=null`）；
 * - 各节流/超时/看门狗间隔可配（单测/预览可注入短间隔）。
 *
 * 构造时用 `require` 做**快速失败**校验（非法仓库名/镜像/间隔在初始化阶段就暴露）；
 * `downloadFilePrefix` 是唯一的例外：非法字符替换为 `_` 而不是抛异常（见
 * [sanitizedDownloadFilePrefix]）。
 */
data class ReleaseKiteConfig(
    /** GitHub 仓库，`owner/repo`。 */
    val repository: String,
    /** APK 资产名匹配规则；默认任意 `.apk` 结尾（大小写不敏感）。 */
    val apkAssetPattern: Regex = Regex(""".*\.apk$""", RegexOption.IGNORE_CASE),
    /** 校验值资产后缀（与 APK 同名 + 该后缀）；默认 `.sha256`。 */
    val checksumAssetSuffix: String = ".sha256",
    /** 发布元数据资产后缀（灰度/强制）；null = 不拉取元数据。默认 `-update.json`。 */
    val metadataAssetSuffix: String? = "-update.json",
    /** 是否强制要求 SHA-256（`requireChecksum=false` 且无 digest 时跳过 SHA 校验）。 */
    val requireChecksum: Boolean = true,
    /**
     * 下载镜像前缀（按顺序回退；每项必须 `https://` 且以 `/` 结尾）。
     *
     * 默认值 [UpdateDefaults.DEFAULT_DOWNLOAD_MIRRORS] 是面向中国大陆的公共 GitHub 代理，
     * 直连不可用（失败/超时）后才按顺序尝试；直连连续失败 2 次进入 6h 冷却，期间优先镜像
     * （见 [UpdateRouteSelector]）。传 `emptyList()` 即关闭镜像，只走直连 GitHub。
     *
     * 注意：镜像只覆盖 Release 资产下载（APK / `.sha256` / `-update.json`），
     * 更新检查仍固定直连 `api.github.com`；完整性由 SHA-256 + 安装前签名校验保证，
     * 镜像不能作为独立信任根（见 `docs/SECURITY.md`）。
     */
    val downloadMirrors: List<String> = UpdateDefaults.DEFAULT_DOWNLOAD_MIRRORS,
    /**
     * 单链接并行分片下载的并发分段数：
     * - `1`（默认）= 关闭，行为与旧版一致；
     * - `2..16` = 固定分片数，对同一个 APK 链接按 HTTP Range 切成 N 段并行下载；
     * - `0`（0.6.0）= 自适应，由 [AdaptiveSegmentPolicy] 根据非计量网络、文件大小与下行带宽估计选 1..8 段。
     *
     * 仅当服务器返回 206 + 合法 Content-Range 时启用，忽略 Range 返回 200 会自动回退单流。
     * 分段进度保存在 `.part.segments` 目录，支持断点续传。
     */
    val downloadSegments: Int = 1,
    /** 请求 User-Agent。Android 侧默认会补成 `ReleaseKite/<version> (<package>)`。 */
    val userAgent: String = "ReleaseKite",
    /** 下载文件名前缀（只允许 `[A-Za-z0-9._-]`，非法字符替换为 `_`）。 */
    val downloadFilePrefix: String = DEFAULT_FILE_PREFIX,
    /** 是否开放 Beta（prerelease）通道；关闭后 UI 只允许 STABLE。 */
    val betaChannelEnabled: Boolean = true,
    /** 自动检查成功后的节流窗口（源：24h）。 */
    val autoCheckIntervalMs: Long = UpdateDefaults.AUTO_CHECK_INTERVAL_MS,
    /** 自动检查失败后的退避窗口（源：1h）。 */
    val autoRetryIntervalMs: Long = UpdateDefaults.AUTO_RETRY_INTERVAL_MS,
    /** 强制缓存的冷启动最大年龄（源：24h）。 */
    val forcedCacheMaxAgeMs: Long = UpdateDefaults.FORCED_CACHE_MAX_AGE_MS,
    /** 普通/灰度缓存的重新校验间隔（源：6h）。 */
    val cacheRevalidateIntervalMs: Long = UpdateDefaults.CACHE_REVALIDATE_INTERVAL_MS,
    /** 下载整体超时（传给后台下载调度，源：5min）。 */
    val downloadTimeoutMs: Long = UpdateDefaults.DOWNLOAD_TIMEOUT_MS,
    /** 下载启动看门狗：入队后这么久仍未进入 RUNNING 即失败重试（源：20s）。 */
    val downloadStartTimeoutMs: Long = UpdateDefaults.DOWNLOAD_START_TIMEOUT_MS,
    /** 强制更新连续下载失败多少次后允许暂时退出（源：3）。 */
    val forcedEscapeFailures: Int = UpdateDefaults.FORCED_ESCAPE_FAILURES,
    /**
     * 自适应分片（[downloadSegments] == 0）是否只在非计量网络启用；默认 true（仅 Wi‑Fi/以太网
     * 大文件自动分片）。计量网络下回退单流；宿主可显式设为 false 允许移动网络也自适应。
     * 放在末尾以保持既有位置参数构造调用源码兼容。
     */
    val adaptiveSegmentsUnmeteredOnly: Boolean = true,
    /**
     * 0.7.0 安装器路径：默认 [UpdateInstallMode.LEGACY_INTENT]（兼容旧系统安装 Intent）；
     * 设为 [UpdateInstallMode.PACKAGE_INSTALLER] 可通过 PackageInstaller 状态回调细分
     * 用户取消/Play Protect 拦截/失败/成功（需 Android 8+ 安装未知应用授权）。
     * 放在末尾以保持既有位置参数构造调用源码兼容。
     */
    val installMode: UpdateInstallMode = UpdateInstallMode.LEGACY_INTENT,
    /**
     * 0.8.0 全局限速（bytes/s）：0 表示不限速（默认）；>0 时单流/多分片/线路重试共享同一令牌桶，
     * 长期平均合计吞吐不超过该值（桶容量为 1 秒配额，允许首秒突发）。负数构造时拒绝。
     * 放在末尾以保持既有位置参数构造调用源码兼容。
     */
    val downloadMaxBytesPerSecond: Long = 0L,
    /**
     * 0.9.0 下载网络策略；默认 [DownloadNetworkPolicy.ANY]（保持既有行为）。
     * 设为 [DownloadNetworkPolicy.UNMETERED_ONLY] 时，Worker 在计量网络直接拦截并返回
     * `DownloadFailed(networkPolicyBlocked=true)`，不会启动下载或消耗流量。
     */
    val downloadNetworkPolicy: DownloadNetworkPolicy = DownloadNetworkPolicy.ANY,
    /**
     * 0.9.0 自定义/私有下载源 host 白名单（仅 host，不含 scheme/路径，如 `files.example.com`）。
     *
     * 默认空集合 = GitHub Release 模式：内置下载器只接受本仓库 GitHub release 资产路径。
     * 非空 = 自定义源模式：内置下载器仅允许这些 HTTPS host，路径不再限定 GitHub release 布局；
     * 用于 Gitee、企业内网、自建 OTA/CDN 等公共/签名 URL 源。需要鉴权头或特殊传输时，通过
     * `ReleaseKite.initialize(..., downloadScheduler = ...)` 注入自定义调度器/Worker，并配合
     * `HttpUpdateDownloader` 的 `requestHeadersProvider`（仅首跳发送）。
     */
    val downloadHostAllowlist: Set<String> = emptySet(),
    /**
     * 0.14.0 下载自动重试次数上限：`0` 关闭跨任务自动重试；`2` 表示首次失败后
     * 最多再自动重试 2 次（总计最多 3 次下载尝试）。放在末尾保持旧构造调用兼容。
     */
    val downloadAutoRetryMaxRetries: Int = UpdateDefaults.DOWNLOAD_AUTO_RETRY_MAX_RETRIES,
    /** 0.14.0 第一次自动重试的基础等待时间（毫秒）；0 表示立即重试（主要用于测试/特殊宿主）。 */
    val downloadAutoRetryBaseDelayMs: Long = UpdateDefaults.DOWNLOAD_AUTO_RETRY_BASE_DELAY_MS,
    /** 0.14.0 单次自动重试退避上限（毫秒），必须不小于基础等待时间。 */
    val downloadAutoRetryMaxDelayMs: Long = UpdateDefaults.DOWNLOAD_AUTO_RETRY_MAX_DELAY_MS,
) {

    init {
        require(REPOSITORY_PATTERN.matches(repository)) {
            "repository 必须形如 owner/repo（仅 A-Za-z0-9_.-）：$repository"
        }
        require(downloadMirrors.all { prefix ->
            prefix.startsWith("https://") && prefix.endsWith("/") &&
                runCatching { java.net.URL(prefix).host }.getOrNull()?.isNotBlank() == true
        }) {
            "downloadMirrors 每项必须是 https:// 开头、以 / 结尾且包含合法主机：$downloadMirrors"
        }
        require(downloadSegments in 0..UpdateDefaults.MAX_DOWNLOAD_SEGMENTS) {
            "downloadSegments 必须在 0..${UpdateDefaults.MAX_DOWNLOAD_SEGMENTS} 之间（0=自适应，1=关闭，2..16=固定）：$downloadSegments"
        }
        require(apkAssetPattern.pattern.isNotEmpty()) { "apkAssetPattern 不能为空" }
        require(checksumAssetSuffix.startsWith(".") && checksumAssetSuffix.length > 1) {
            "checksumAssetSuffix 必须以 . 开头且非空：$checksumAssetSuffix"
        }
        require(autoCheckIntervalMs >= 0L) { "autoCheckIntervalMs 必须 >= 0" }
        require(autoRetryIntervalMs >= 0L) { "autoRetryIntervalMs 必须 >= 0" }
        require(forcedCacheMaxAgeMs >= 0L) { "forcedCacheMaxAgeMs 必须 >= 0" }
        require(cacheRevalidateIntervalMs >= 0L) { "cacheRevalidateIntervalMs 必须 >= 0" }
        require(downloadTimeoutMs >= 0L) { "downloadTimeoutMs 必须 >= 0" }
        require(downloadStartTimeoutMs >= 0L) { "downloadStartTimeoutMs 必须 >= 0" }
        require(forcedEscapeFailures >= 1) { "forcedEscapeFailures 必须 >= 1" }
        require(downloadMaxBytesPerSecond >= 0L) { "downloadMaxBytesPerSecond 必须 >= 0（0=不限速）" }
        require(
            downloadHostAllowlist.all(::isValidDownloadHost),
        ) { "downloadHostAllowlist 每项必须是纯 host（不含 scheme/路径/空格）：$downloadHostAllowlist" }
        require(downloadAutoRetryMaxRetries in 0..UpdateDefaults.MAX_DOWNLOAD_AUTO_RETRIES) {
            "downloadAutoRetryMaxRetries 必须在 0..${UpdateDefaults.MAX_DOWNLOAD_AUTO_RETRIES} 之间：$downloadAutoRetryMaxRetries"
        }
        require(downloadAutoRetryBaseDelayMs >= 0L) {
            "downloadAutoRetryBaseDelayMs 必须 >= 0：$downloadAutoRetryBaseDelayMs"
        }
        require(downloadAutoRetryMaxDelayMs >= downloadAutoRetryBaseDelayMs) {
            "downloadAutoRetryMaxDelayMs 必须 >= downloadAutoRetryBaseDelayMs：$downloadAutoRetryMaxDelayMs < $downloadAutoRetryBaseDelayMs"
        }
    }

    /**
     * 实际参与文件名拼接的前缀。
     *
     * `downloadFilePrefix` 保留调用方原值（便于配置往返），真正落盘时统一经过清洗：
     * 非法字符替换为 `_`，清洗后为空则回退默认 `releasekite`。
     */
    val sanitizedDownloadFilePrefix: String = sanitizeFilePrefix(downloadFilePrefix)

    private companion object {
        val REPOSITORY_PATTERN = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")
    }
}

/**
 * core 的默认常量（与 ZhiBox `UpdateConfig` 数值保持一一对应）。
 *
 * 这些值只是 [ReleaseKiteConfig] 的默认参数，宿主可逐项覆盖。
 */
object UpdateDefaults {
    /** 更新说明本地展示上限（完整内容可跳浏览器）。 */
    const val NOTES_LIMIT = 4_000

    /** 自动检查成功后的节流窗口。 */
    const val AUTO_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1_000L

    /** 自动检查失败后的退避窗口。 */
    const val AUTO_RETRY_INTERVAL_MS = 60 * 60 * 1_000L

    /** 强制缓存超过该年龄时冷启动先联网校验（失败再回退缓存）。 */
    const val FORCED_CACHE_MAX_AGE_MS = 24 * 60 * 60 * 1_000L

    /** 普通/灰度缓存超过该年龄时自动重新校验。 */
    const val CACHE_REVALIDATE_INTERVAL_MS = 6 * 60 * 60 * 1_000L

    /** 下载整体超时（后台调度使用）。 */
    const val DOWNLOAD_TIMEOUT_MS = 5 * 60 * 1_000L

    /** 下载启动看门狗：入队 20s 未进入 RUNNING 即失败。 */
    const val DOWNLOAD_START_TIMEOUT_MS = 20_000L

    /** 单链接并行分片下载的并发分段数上限（配置 [ReleaseKiteConfig.downloadSegments] 的合法范围）。 */
    const val MAX_DOWNLOAD_SEGMENTS = 16

    /** 强制更新连续下载失败多少次后允许暂时退出。 */
    const val FORCED_ESCAPE_FAILURES = 3

    /** 0.14.0 下载自动重试默认次数上限（首次失败后最多再试 2 次）。 */
    const val DOWNLOAD_AUTO_RETRY_MAX_RETRIES = 2

    /** 0.14.0 下载自动重试次数配置的硬上限（防止配置导致长时间重试风暴）。 */
    const val MAX_DOWNLOAD_AUTO_RETRIES = 5

    /** 0.14.0 下载自动重试基础退避：30 秒。 */
    const val DOWNLOAD_AUTO_RETRY_BASE_DELAY_MS = 30_000L

    /** 0.14.0 下载自动重试单次退避上限：5 分钟。 */
    const val DOWNLOAD_AUTO_RETRY_MAX_DELAY_MS = 300_000L

    /**
     * 默认下载镜像前缀（按顺序回退，全部为公共 GitHub 代理，前缀 + 完整 GitHub URL）。
     *
     * 选型只取「支持 Range 断点续传、HTTPS、无二次跳转」的公共代理，便于大陆用户
     * 在直连超时时回退；可用性会波动，宿主可整体替换或传 `emptyList()` 关闭。
     * 镜像只影响下载，不参与版本检查与信任判定。
     */
    val DEFAULT_DOWNLOAD_MIRRORS: List<String> = listOf(
        // 2026-12 实测：Range 206、无跳转；写入顺序即回退优先级
        "https://ghfast.top/",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
    )

    /** Beta 通道列表每页条数（`releases?per_page=N`）。 */
    const val RELEASES_PER_PAGE = 10

    /** 后台周期检查的最小间隔（WorkManager PeriodicWorkRequest 下限，单位分钟）。 */
    const val MIN_PERIODIC_CHECK_INTERVAL_MINUTES = 15L

    /** Release 列表/详情响应体上限（beta 列表包含多个 release body）。 */
    const val MAX_RELEASE_BODY_BYTES = 1_024 * 1_024

    /** `update.json` 元数据响应体上限。 */
    const val MAX_META_BODY_BYTES = 64 * 1024

    /** `.sha256` 资产响应体上限。 */
    const val MAX_SHA_FILE_BYTES = 4 * 1024

    /** 重定向最大跳数（下载与元数据一致）。 */
    const val MAX_REDIRECTS = 5
}
