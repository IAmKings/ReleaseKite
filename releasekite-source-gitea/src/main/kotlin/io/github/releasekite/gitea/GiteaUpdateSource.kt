package io.github.releasekite.gitea

import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateMetaParser
import io.github.releasekite.core.UpdateSource
import io.github.releasekite.core.parseVersion
import io.github.releasekite.core.plainTextFromMarkdown
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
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
 * 0.10.0 可选 Gitea Release 发现源（实现 core [UpdateSource]）。
 *
 * 端点（Gitea API v1）：
 * - stable：`{baseUrl}/api/v1/repos/{owner}/{repo}/releases/latest`
 * - beta：`{baseUrl}/api/v1/repos/{owner}/{repo}/releases?limit=N`，取非 draft 的最高 SemVer（含 prerelease）
 *
 * 鉴权：可选 [tokenProvider] 返回的 token 以 `Authorization: token <token>` 仅在首跳发送，
 * 重定向不转发；不落盘、不日志。资产下载仍需宿主在 [ReleaseKiteConfig.downloadHostAllowlist] 配置
 * Gitea/资产 host，或为私有资产注入自定义 `downloadScheduler` + 鉴权下载器。
 *
 * 解析规则与 GitHub 源对齐：只接受单一 APK、优先 Attachment `digest`（`sha256:` 格式），
 * 回退同前缀 `.sha256` 资产；默认要求校验值；可选 `-update.json`（受信任 host）在源内拉取并合并。
 */
class GiteaUpdateSource(
    baseUrl: String,
    private val config: ReleaseKiteConfig,
    private val tokenProvider: (() -> String?)? = null,
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    private val perPage: Int = UpdateDefaults.RELEASES_PER_PAGE,
) : UpdateSource {

    private val base: URL = runCatching { URL(baseUrl.trimEnd('/')) }
        .getOrElse { throw IllegalArgumentException("Gitea baseUrl 非法：$baseUrl", it) }
    private val apiBase: String
    private val apiHost: String
    private val allowedMetaHosts: Set<String>

    init {
        require(base.protocol.equals("https", ignoreCase = true) && !base.host.isNullOrBlank()) {
            "Gitea baseUrl 必须是 HTTPS 且包含合法 host：$baseUrl"
        }
        require(base.query == null && base.ref == null) { "Gitea baseUrl 不得包含 query/fragment：$baseUrl" }
        require(perPage in 1..100) { "Gitea perPage 必须在 1..100：$perPage" }
        apiHost = base.host.lowercase(Locale.ROOT)
        apiBase = base.toString().trimEnd('/') + "/api/v1/repos/" + config.repository
        allowedMetaHosts = buildSet {
            add(apiHost)
            config.downloadHostAllowlist.forEach { add(it.trim().lowercase(Locale.ROOT)) }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val sha256Regex = Regex("^[a-f0-9]{64}$")

    override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        try {
            val info = when (channel) {
                UpdateChannel.STABLE -> {
                    val body = readText(
                        url = URL("$apiBase/releases/latest"),
                        allowedHosts = setOf(apiHost),
                        includeAuth = true,
                        maxBytes = UpdateDefaults.MAX_RELEASE_BODY_BYTES,
                    )
                    parseLatestRelease(body)
                }
                UpdateChannel.BETA -> {
                    val body = readText(
                        url = URL("$apiBase/releases?limit=$perPage"),
                        allowedHosts = setOf(apiHost),
                        includeAuth = true,
                        maxBytes = UpdateDefaults.MAX_RELEASE_BODY_BYTES,
                    )
                    parseReleaseList(body)
                }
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
            Result.failure(UpdateException(UpdateFailure.Parse, e.message))
        }
    }

    private fun parseLatestRelease(body: String): UpdateInfo {
        val root = parseObject(body)
        if (bool(root, "draft") || bool(root, "prerelease")) {
            throw UpdateException(UpdateFailure.NoRelease, "Gitea latest release 是 draft/prerelease")
        }
        return parseReleaseObject(root, UpdateChannel.STABLE)
    }

    private fun parseReleaseList(body: String): UpdateInfo {
        val array = try {
            json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
        } catch (e: Exception) {
            throw UpdateException(UpdateFailure.Parse, "Gitea release 列表 JSON 解析失败")
        }
        val candidates = array.filter { !bool(it, "draft") }
        val best = candidates
            .mapNotNull { root -> parseVersion(str(root, "tag_name").orEmpty())?.let { root to it } }
            .maxByOrNull { it.second }
            ?.first
            ?: throw UpdateException(UpdateFailure.NoRelease)
        val channel = if (bool(best, "prerelease")) UpdateChannel.BETA else UpdateChannel.STABLE
        return parseReleaseObject(best, channel)
    }

    private fun parseReleaseObject(root: JsonObject, channel: UpdateChannel): UpdateInfo {
        val tagName = str(root, "tag_name")?.trim().orEmpty()
        parseVersion(tagName) ?: throw UpdateException(UpdateFailure.Parse, "tag_name 不可解析：$tagName")
        val versionName = tagName.removePrefix("v").removePrefix("V")

        val assets = try {
            root["assets"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        } catch (e: Exception) {
            throw UpdateException(UpdateFailure.Parse, "Gitea assets 解析失败")
        }

        fun assetName(asset: JsonObject): String = str(asset, "name").orEmpty()

        val apkAssets = assets.filter { config.apkAssetPattern.matches(assetName(it)) }
        if (apkAssets.isEmpty()) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea release 缺少匹配 APK 资产")
        }
        if (apkAssets.size > 1) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea release 含多个 APK 资产，无法确定目标")
        }
        val apkAsset = apkAssets.first()
        val apkName = assetName(apkAsset)
        val apkUrl = str(apkAsset, "browser_download_url").orEmpty()
        if (!apkUrl.startsWith("https://")) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea APK 下载地址必须是 HTTPS：$apkUrl")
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
            assets.firstOrNull { assetName(it).endsWith(metaSuffix) }
        }
        val metaUrl = metaAsset?.let { str(it, "browser_download_url") }
            ?.takeIf { it.startsWith("https://") }

        val shaAsset = assets.firstOrNull { assetName(it) == apkName + config.checksumAssetSuffix }
        val shaUrl = shaAsset?.let { str(it, "browser_download_url") }
            ?.takeIf { it.startsWith("https://") }
        if (config.requireChecksum && digest == null && shaUrl == null) {
            throw UpdateException(UpdateFailure.NoChecksum, "Gitea release 缺少 SHA-256 校验值")
        }

        return UpdateInfo(
            versionName = versionName,
            tagName = tagName,
            title = str(root, "name")?.trim().orEmpty().ifBlank { tagName },
            notes = plainTextFromMarkdown(str(root, "body").orEmpty()),
            publishedAt = str(root, "published_at") ?: str(root, "created_at"),
            htmlUrl = str(root, "html_url").orEmpty(),
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            sha256 = digest,
            sha256Url = shaUrl,
            channel = channel,
            metaUrl = metaUrl,
        )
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
                includeAuth = host == apiHost,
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
        includeAuth: Boolean,
        maxBytes: Int,
        accept: String = "application/json",
    ): String {
        var current = url
        var connection: HttpURLConnection? = null
        try {
            for (hop in 0..MAX_REDIRECTS) {
                currentCoroutineContext().ensureActive()
                val host = current.host?.lowercase(Locale.ROOT)
                if (!current.protocol.equals("https", ignoreCase = true) || host == null || host !in allowedHosts) {
                    throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea URL host 未允许：${current.host}")
                }
                connection?.disconnect()
                val active = openConnection(current).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", config.userAgent)
                    setRequestProperty("Accept", accept)
                    if (hop == 0 && includeAuth) {
                        tokenProvider?.invoke()?.takeIf { it.isNotBlank() }?.let { token ->
                            setRequestProperty("Authorization", "token $token")
                        }
                    }
                }
                connection = active
                val code = active.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = active.getHeaderField("Location")
                        ?: throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea 重定向缺少 Location")
                    active.disconnect()
                    current = URL(current, location)
                    continue
                }
                when {
                    code == 404 -> throw UpdateException(UpdateFailure.NoRelease, "Gitea release 404")
                    code == 403 || code == 429 -> {
                        val remaining = active.getHeaderField("X-RateLimit-Remaining")
                        throw UpdateException(UpdateFailure.Http(code, remaining == "0" || code == 429))
                    }
                    code !in 200..299 -> throw UpdateException(UpdateFailure.Http(code))
                    else -> {
                        val text = active.inputStream.use { readLimited(it, maxBytes) }
                        currentCoroutineContext().ensureActive()
                        return text
                    }
                }
            }
            throw UpdateException(UpdateFailure.IncompleteRelease, "Gitea 重定向次数过多")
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

    private fun readLimited(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) {
                throw UpdateException(UpdateFailure.Parse, "Gitea 响应体过大")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    private fun parseObject(body: String): JsonObject = try {
        json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw UpdateException(UpdateFailure.Parse, "Gitea release JSON 解析失败")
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
        const val MAX_REDIRECTS = 5
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 20_000
    }
}
