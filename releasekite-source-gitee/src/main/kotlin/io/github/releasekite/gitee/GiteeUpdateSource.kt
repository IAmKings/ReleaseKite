package io.github.releasekite.gitee

import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateMetaParser
import io.github.releasekite.core.UpdateSource
import io.github.releasekite.core.internal.SafeHttpClient
import io.github.releasekite.core.parseVersion
import io.github.releasekite.core.plainTextFromMarkdown
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * 0.12.0 可选 Gitee Release 发现源（实现 core [UpdateSource]，基于 Gitee API v5）。
 *
 * 端点（baseUrl 为 Gitee 站点根，如 `https://gitee.com`；若误传 `/api/v5` 末尾会自动归一化）：
 * - 内部 API：`{baseUrl}/api/v5/repos/{owner}/{repo}/...`
 * - Stable：`releases/latest`；若最新 Release 是 prerelease，则回退到
 *   `releases?page=1&per_page=N&direction=desc` 中最高 SemVer 的非 prerelease Release；
 * - Beta：`releases?page=1&per_page=N&direction=desc` 取非 draft 的最高 SemVer（含 prerelease）；
 * - 附件：`releases/{id}/attach_files?page=1&per_page=100`（Gitee 附件接口独立于 Release，
 *   返回 name/size/browser_download_url；当前 API 无 digest，校验值回退同名 `.sha256` 附件）。
 *
 * 鉴权：公开仓库无需 token；私有仓库可通过 [tokenProvider] 提供 Gitee `access_token`，
 * 仅作为 API/同 host metadata 请求的 query 参数发送（不落盘/不日志/不写入资产 URL）；provider
 * 抛出异常、返回空白或未提供均按无 token 处理。私有资产下载仍需宿主注入自定义
 * `downloadScheduler`（或在 `downloadHostAllowlist` 配合鉴权网关）。
 *
 * 下载：Gitee 附件 `browser_download_url` 通常位于 `gitee.com` 并重定向到
 * `foruda.gitee.com`；使用内置下载器时 `downloadHostAllowlist` 应同时包含这两个 host。
 * Gitee 附件 CDN 当前不保证支持 Range/多段续传，下载器会自动回退单流。
 */
class GiteeUpdateSource(
    baseUrl: String,
    private val config: ReleaseKiteConfig,
    private val tokenProvider: (() -> String?)? = null,
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    private val perPage: Int = DEFAULT_PER_PAGE,
) : UpdateSource {

    private val base: URL = runCatching { URL(baseUrl.trim().trimEnd('/')) }
        .getOrElse { throw IllegalArgumentException("Gitee baseUrl 非法：$baseUrl", it) }
    private val webBase: String
    private val apiBase: String
    private val apiHost: String
    private val allowedMetaHosts: Set<String>

    init {
        require(base.protocol.equals("https", ignoreCase = true) && !base.host.isNullOrBlank()) {
            "Gitee baseUrl 必须是 HTTPS 且包含合法 host：$baseUrl"
        }
        require(base.query == null && base.ref == null) {
            "Gitee baseUrl 不得包含 query/fragment：$baseUrl"
        }
        require(perPage in 1..100) { "Gitee perPage 必须在 1..100：$perPage" }
        apiHost = base.host.lowercase(Locale.ROOT)
        webBase = base.toString().trimEnd('/').removeSuffix("/api/v5")
        apiBase = "$webBase/api/v5/repos/${config.repository}"
        allowedMetaHosts = buildSet {
            add(apiHost)
            if (apiHost in OFFICIAL_HOSTS) add(FORUDA_HOST)
            config.downloadHostAllowlist.forEach { add(it.trim().lowercase(Locale.ROOT)) }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val sha256Regex = Regex("^[a-f0-9]{64}$")
    private val httpClient = SafeHttpClient(config.userAgent, openConnection)

    override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val info = when (channel) {
                UpdateChannel.STABLE -> fetchStable()
                UpdateChannel.BETA -> fetchBeta()
            }
            Result.success(applyMetadata(info))
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            Result.failure(e)
        } catch (e: SocketTimeoutException) {
            Result.failure(UpdateException(UpdateFailure.Timeout))
        } catch (e: IOException) {
            Result.failure(UpdateException(UpdateFailure.Network))
        } catch (e: Exception) {
            Result.failure(UpdateException(UpdateFailure.Parse, "Gitee 检查处理失败"))
        }
    }

    private suspend fun fetchStable(): UpdateInfo {
        val latestBody = readText(
            url = URL("$apiBase/releases/latest"),
            allowedHosts = setOf(apiHost),
            includeToken = true,
            maxBytes = UpdateDefaults.MAX_RELEASE_BODY_BYTES,
        )
        val latest = parseObject(latestBody)
        if (bool(latest, "draft") || bool(latest, "prerelease")) {
            // Gitee 的 releases/latest 会返回 prerelease（实测）；Stable 需从列表中回退找非预览版。
            return fetchList(includePrerelease = false)
        }
        return buildReleaseInfo(latest, UpdateChannel.STABLE)
    }

    private suspend fun fetchBeta(): UpdateInfo = fetchList(includePrerelease = true)

    private suspend fun fetchList(includePrerelease: Boolean): UpdateInfo {
        val body = readText(
            url = URL("$apiBase/releases?page=1&per_page=$perPage&direction=desc"),
            allowedHosts = setOf(apiHost),
            includeToken = true,
            maxBytes = UpdateDefaults.MAX_RELEASE_BODY_BYTES,
        )
        return parseReleaseList(body, includePrerelease)
    }

    private suspend fun parseReleaseList(body: String, includePrerelease: Boolean): UpdateInfo {
        val array = try {
            json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
        } catch (e: Exception) {
            throw UpdateException(UpdateFailure.Parse, "Gitee release 列表 JSON 解析失败")
        }
        val candidates = array.filter { root ->
            !bool(root, "draft") && (includePrerelease || !bool(root, "prerelease"))
        }
        if (candidates.isEmpty()) {
            throw UpdateException(UpdateFailure.NoRelease, "Gitee release 列表没有符合条件的版本")
        }
        val parsed = candidates.mapNotNull { root ->
            parseVersion(str(root, "tag_name").orEmpty())?.let { root to it }
        }
        val best = parsed.maxByOrNull { it.second }?.first
            ?: throw UpdateException(UpdateFailure.Parse, "Gitee release 列表 tag_name 均不可解析")
        val channel = if (bool(best, "prerelease")) UpdateChannel.BETA else UpdateChannel.STABLE
        return buildReleaseInfo(best, channel)
    }

    private suspend fun buildReleaseInfo(root: JsonObject, channel: UpdateChannel): UpdateInfo {
        val tagName = str(root, "tag_name")?.trim().orEmpty()
        parseVersion(tagName) ?: throw UpdateException(UpdateFailure.Parse, "tag_name 不可解析：$tagName")
        val versionName = tagName.removePrefix("v").removePrefix("V")
        val releaseId = long(root, "id")
            ?: throw UpdateException(UpdateFailure.Parse, "Gitee release 缺少 id")
        val attachments = fetchAttachments(releaseId)

        fun assetName(asset: JsonObject): String = str(asset, "name").orEmpty()
        fun httpsUrl(asset: JsonObject): String? =
            str(asset, "browser_download_url")?.takeIf { it.startsWith("https://") }

        val apkAssets = attachments.filter { config.apkAssetPattern.matches(assetName(it)) }
        if (apkAssets.isEmpty()) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitee release 缺少匹配 APK 资产")
        }
        if (apkAssets.size > 1) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitee release 含多个 APK 资产，无法确定目标")
        }
        val apkAsset = apkAssets.first()
        val apkName = assetName(apkAsset)
        val apkUrl = str(apkAsset, "browser_download_url").orEmpty()
        if (!apkUrl.startsWith("https://")) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitee APK 下载地址必须是 HTTPS：$apkUrl")
        }
        val apkSize = long(apkAsset, "size") ?: 0L

        val digest = str(apkAsset, "digest")
            ?.removePrefix("sha256:")
            ?.lowercase(Locale.ROOT)
            ?.takeIf { sha256Regex.matches(it) }

        val metaSuffix = config.metadataAssetSuffix
        val metaAsset = if (metaSuffix == null) {
            null
        } else {
            attachments.firstOrNull { assetName(it).endsWith(metaSuffix) }
        }
        val metaUrl = metaAsset?.let(::httpsUrl)

        val shaAsset = attachments.firstOrNull { assetName(it) == apkName + config.checksumAssetSuffix }
        val shaUrl = shaAsset?.let(::httpsUrl)
        if (config.requireChecksum && digest == null && shaUrl == null) {
            throw UpdateException(UpdateFailure.NoChecksum, "Gitee release 缺少 SHA-256 校验值")
        }

        return UpdateInfo(
            versionName = versionName,
            tagName = tagName,
            title = str(root, "name")?.trim().orEmpty().ifBlank { tagName },
            notes = plainTextFromMarkdown(str(root, "body").orEmpty()),
            publishedAt = str(root, "created_at") ?: str(root, "published_at"),
            htmlUrl = "$webBase/${config.repository}/releases/tag/$tagName",
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            sha256 = digest,
            sha256Url = shaUrl,
            channel = channel,
            metaUrl = metaUrl,
        )
    }

    private suspend fun fetchAttachments(releaseId: Long): List<JsonObject> {
        val body = readText(
            url = URL("$apiBase/releases/$releaseId/attach_files?page=1&per_page=$ATTACHMENTS_PER_PAGE"),
            allowedHosts = setOf(apiHost),
            includeToken = true,
            maxBytes = UpdateDefaults.MAX_RELEASE_BODY_BYTES,
        )
        return try {
            json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
        } catch (e: Exception) {
            throw UpdateException(UpdateFailure.Parse, "Gitee attach_files 解析失败")
        }
    }

    /** 拉取可选 `-update.json`；失败/JSON 损坏时按默认 100%/非强制回退，不阻断更新。 */
    private suspend fun applyMetadata(info: UpdateInfo): UpdateInfo {
        val metaUrl = info.metaUrl ?: return info
        val url = runCatching { URL(metaUrl) }.getOrNull() ?: return info
        if (!url.protocol.equals("https", ignoreCase = true)) return info
        val host = url.host?.lowercase(Locale.ROOT) ?: return info
        if (host !in allowedMetaHosts) return info
        val body = try {
            readText(
                url = url,
                allowedHosts = allowedMetaHosts,
                includeToken = host == apiHost,
                maxBytes = UpdateDefaults.MAX_META_BODY_BYTES,
                accept = "application/json",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return info
        }
        val meta = runCatching { UpdateMetaParser.parse(body) }.getOrNull() ?: return info
        return UpdateMetaParser.apply(info, meta)
    }

    private suspend fun readText(
        url: URL,
        allowedHosts: Set<String>,
        includeToken: Boolean,
        maxBytes: Int,
        accept: String = "application/json",
    ): String {
        var connection: HttpURLConnection? = null
        try {
            val requestUrl = withAccessToken(url, includeToken)
            connection = httpClient.openFollowingRedirects(
                url = requestUrl,
                initialAllowedHosts = allowedHosts,
                redirectAllowedHosts = allowedHosts,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                initialRequestHeaders = mapOf("Accept" to accept),
            )
            val active = connection
            val code = active.responseCode
            when {
                code == 404 -> throw UpdateException(UpdateFailure.NoRelease, "Gitee release 404")
                code == 403 || code == 429 -> {
                    // Gitee 实测匿名限额返回 403 且不带 X-RateLimit-Remaining；403/429 统一按限流分类。
                    throw UpdateException(UpdateFailure.Http(code, rateLimited = true))
                }
                code !in 200..299 -> throw UpdateException(UpdateFailure.Http(code))
                else -> return httpClient.readBody(active, maxBytes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            throw e
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            throw UpdateException(UpdateFailure.Timeout)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw UpdateException(UpdateFailure.Network)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** 仅把 access_token 加到 Gitee API / 同源 metadata 请求的 query；异常/空白/未提供按无 token。 */
    private fun withAccessToken(url: URL, includeToken: Boolean): URL {
        if (!includeToken) return url
        val token = runCatching { tokenProvider?.invoke() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return url
        val separator = if (url.query == null) "?" else "&"
        val encoded = URLEncoder.encode(token, Charsets.UTF_8.name())
        return URL(url.toString() + separator + "access_token=" + encoded)
    }

    private fun parseObject(body: String): JsonObject = try {
        json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw UpdateException(UpdateFailure.Parse, "Gitee release JSON 解析失败")
    }

    private fun str(node: JsonObject, key: String): String? =
        (node[key] as? JsonPrimitive)?.contentOrNull

    private fun long(node: JsonObject, key: String): Long? {
        val primitive = node[key] as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    private fun bool(node: JsonObject, key: String): Boolean =
        str(node, key)?.toBooleanStrictOrNull() ?: false

    private companion object {
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 20_000
        const val DEFAULT_PER_PAGE = 20
        const val ATTACHMENTS_PER_PAGE = 100
        const val FORUDA_HOST = "foruda.gitee.com"
        val OFFICIAL_HOSTS: Set<String> = setOf("gitee.com", "www.gitee.com")
    }
}
