package io.github.releasekite.gitea

import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateSource
import io.github.releasekite.core.internal.SafeHttpClient
import io.github.releasekite.core.internal.ReleaseAssetSelector
import io.github.releasekite.core.internal.ReleaseHttpReader
import io.github.releasekite.core.internal.ReleaseSourceJson
import io.github.releasekite.core.internal.applyTrustedReleaseMetadata
import io.github.releasekite.core.parseVersion
import io.github.releasekite.core.plainTextFromMarkdown
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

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

    private val httpClient = SafeHttpClient(config.userAgent, openConnection)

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
        } catch (e: Exception) {
            Result.failure(UpdateException(UpdateFailure.Parse, e.message))
        }
    }

    private fun parseLatestRelease(body: String): UpdateInfo {
        val root = ReleaseSourceJson.parseObject(body, "Gitea release JSON 解析失败")
        if (ReleaseSourceJson.bool(root, "draft") || ReleaseSourceJson.bool(root, "prerelease")) {
            throw UpdateException(UpdateFailure.NoRelease, "Gitea latest release 是 draft/prerelease")
        }
        return parseReleaseObject(root, UpdateChannel.STABLE)
    }

    private fun parseReleaseList(body: String): UpdateInfo {
        val array = ReleaseSourceJson.parseArray(body, "Gitea release 列表 JSON 解析失败")
        val candidates = array.filter { !ReleaseSourceJson.bool(it, "draft") }
        if (candidates.isEmpty()) {
            throw UpdateException(UpdateFailure.NoRelease, "Gitea release 列表没有非 draft 版本")
        }
        val parsed = candidates
            .mapNotNull { root ->
                parseVersion(ReleaseSourceJson.str(root, "tag_name").orEmpty())?.let { root to it }
            }
        val best = parsed
            .maxByOrNull { it.second }
            ?.first
            ?: throw UpdateException(UpdateFailure.Parse, "Gitea release 列表 tag_name 均不可解析")
        val channel = if (ReleaseSourceJson.bool(best, "prerelease")) {
            UpdateChannel.BETA
        } else {
            UpdateChannel.STABLE
        }
        return parseReleaseObject(best, channel)
    }

    private fun parseReleaseObject(root: JsonObject, channel: UpdateChannel): UpdateInfo {
        val tagName = ReleaseSourceJson.str(root, "tag_name")?.trim().orEmpty()
        parseVersion(tagName) ?: throw UpdateException(UpdateFailure.Parse, "tag_name 不可解析：$tagName")
        val versionName = tagName.removePrefix("v").removePrefix("V")

        val assets = ReleaseSourceJson.arrayOfObjects(root["assets"], "Gitea assets 解析失败")
        val selected = ReleaseAssetSelector.select(assets, config, "Gitea")

        return UpdateInfo(
            versionName = versionName,
            tagName = tagName,
            title = ReleaseSourceJson.str(root, "name")?.trim().orEmpty().ifBlank { tagName },
            notes = plainTextFromMarkdown(ReleaseSourceJson.str(root, "body").orEmpty()),
            publishedAt = ReleaseSourceJson.str(root, "published_at")
                ?: ReleaseSourceJson.str(root, "created_at"),
            htmlUrl = ReleaseSourceJson.str(root, "html_url").orEmpty(),
            apkUrl = selected.apkUrl,
            apkSizeBytes = selected.apkSizeBytes,
            sha256 = selected.sha256,
            sha256Url = selected.sha256Url,
            channel = channel,
            metaUrl = selected.metaUrl,
        )
    }

    /** 拉取可选 `-update.json`；失败/JSON 损坏时按默认 100%/非强制回退，不阻断更新。 */
    private suspend fun applyMetadata(info: UpdateInfo): UpdateInfo =
        applyTrustedReleaseMetadata(info, allowedMetaHosts, apiHost) { url, includeAuth ->
            readText(
                url = url,
                allowedHosts = allowedMetaHosts,
                includeAuth = includeAuth,
                maxBytes = UpdateDefaults.MAX_META_BODY_BYTES,
            )
        }

    private suspend fun readText(
        url: URL,
        allowedHosts: Set<String>,
        includeAuth: Boolean,
        maxBytes: Int,
        accept: String = "application/json",
    ): String {
        val headers = buildMap {
            put("Accept", accept)
            if (includeAuth) {
                tokenProviderHeader()?.let { put("Authorization", it) }
            }
        }
        return ReleaseHttpReader.readText(
            httpClient = httpClient,
            url = url,
            allowedHosts = allowedHosts,
            initialRequestHeaders = headers,
            maxBytes = maxBytes,
            sourceName = "Gitea",
            isRateLimited = { code, remaining -> code == 429 || remaining == "0" },
        )
    }

    private fun tokenProviderHeader(): String? =
        runCatching { tokenProvider?.invoke() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { "token $it" }

}
