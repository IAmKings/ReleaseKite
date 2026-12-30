package io.github.releasekite.core.internal

import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateMetaParser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * 同仓库可选 Release 源（Gitea/Gitee）共用的解析/HTTP/metadata 支持。
 *
 * 位于 core `.internal` 包，公开给同仓库可选源模块复用；不属于宿主稳定 API 契约。
 */
object ReleaseSourceJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseObject(body: String, errorMessage: String): JsonObject = try {
        json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
        throw UpdateException(UpdateFailure.Parse, errorMessage)
    }

    fun parseArray(body: String, errorMessage: String): List<JsonObject> = try {
        json.parseToJsonElement(body).jsonArray.map { it.jsonObject }
    } catch (e: Exception) {
        throw UpdateException(UpdateFailure.Parse, errorMessage)
    }

    fun arrayOfObjects(element: JsonElement?, errorMessage: String): List<JsonObject> = try {
        element?.jsonArray?.map { it.jsonObject } ?: emptyList()
    } catch (e: Exception) {
        throw UpdateException(UpdateFailure.Parse, errorMessage)
    }

    fun str(node: JsonObject, key: String): String? =
        (node[key] as? JsonPrimitive)?.contentOrNull

    fun long(node: JsonObject, key: String): Long? {
        val primitive = node[key] as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    fun bool(node: JsonObject, key: String): Boolean =
        str(node, key)?.toBooleanStrictOrNull() ?: false
}

/** 单个 Release 选中后的 APK/校验值/元数据资产地址。 */
data class SelectedReleaseAssets(
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256: String?,
    val sha256Url: String?,
    val metaUrl: String?,
)

/** Gitea/Gitee 共用的单 APK 资产选择与校验值回退规则。 */
object ReleaseAssetSelector {
    private val sha256Regex = Regex("^[a-f0-9]{64}$")

    fun select(
        assets: List<JsonObject>,
        config: ReleaseKiteConfig,
        sourceName: String,
    ): SelectedReleaseAssets {
        fun assetName(asset: JsonObject): String = ReleaseSourceJson.str(asset, "name").orEmpty()
        fun httpsUrl(asset: JsonObject): String? =
            ReleaseSourceJson.str(asset, "browser_download_url")?.takeIf { it.startsWith("https://") }

        val apkAssets = assets.filter { config.apkAssetPattern.matches(assetName(it)) }
        if (apkAssets.isEmpty()) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "$sourceName release 缺少匹配 APK 资产")
        }
        if (apkAssets.size > 1) {
            throw UpdateException(
                UpdateFailure.IncompleteRelease,
                "$sourceName release 含多个 APK 资产，无法确定目标",
            )
        }
        val apkAsset = apkAssets.first()
        val apkName = assetName(apkAsset)
        val apkUrl = ReleaseSourceJson.str(apkAsset, "browser_download_url").orEmpty()
        if (!apkUrl.startsWith("https://")) {
            throw UpdateException(
                UpdateFailure.IncompleteRelease,
                "$sourceName APK 下载地址必须是 HTTPS：$apkUrl",
            )
        }
        val apkSize = ReleaseSourceJson.long(apkAsset, "size") ?: 0L
        val digest = ReleaseSourceJson.str(apkAsset, "digest")
            ?.removePrefix("sha256:")
            ?.lowercase(Locale.ROOT)
            ?.takeIf { sha256Regex.matches(it) }

        val metaSuffix = config.metadataAssetSuffix
        val metaAsset = if (metaSuffix == null) {
            null
        } else {
            assets.firstOrNull { assetName(it).endsWith(metaSuffix) }
        }
        val metaUrl = metaAsset?.let(::httpsUrl)

        val shaAsset = assets.firstOrNull { assetName(it) == apkName + config.checksumAssetSuffix }
        val shaUrl = shaAsset?.let(::httpsUrl)
        if (config.requireChecksum && digest == null && shaUrl == null) {
            throw UpdateException(UpdateFailure.NoChecksum, "$sourceName release 缺少 SHA-256 校验值")
        }
        return SelectedReleaseAssets(
            apkUrl = apkUrl,
            apkSizeBytes = apkSize,
            sha256 = digest,
            sha256Url = shaUrl,
            metaUrl = metaUrl,
        )
    }
}

/** 可选源 API/metadata 的统一 HTTP 读取：SafeHttpClient 重定向/白名单/取消 + 状态码映射。 */
object ReleaseHttpReader {
    suspend fun readText(
        httpClient: SafeHttpClient,
        url: URL,
        allowedHosts: Set<String>,
        initialRequestHeaders: Map<String, String>,
        maxBytes: Int,
        sourceName: String,
        isRateLimited: (code: Int, remaining: String?) -> Boolean,
    ): String {
        var connection: HttpURLConnection? = null
        try {
            connection = httpClient.openFollowingRedirects(
                url = url,
                initialAllowedHosts = allowedHosts,
                redirectAllowedHosts = allowedHosts,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                initialRequestHeaders = initialRequestHeaders,
            )
            val active = connection
            val code = active.responseCode
            when {
                code == 404 -> throw UpdateException(UpdateFailure.NoRelease, "$sourceName release 404")
                code == 403 || code == 429 -> {
                    val remaining = active.getHeaderField("X-RateLimit-Remaining")
                    throw UpdateException(
                        UpdateFailure.Http(code, rateLimited = isRateLimited(code, remaining)),
                    )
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

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 20_000
}

/**
 * 拉取可选 `-update.json` 并合并；仅受信 host 生效、同 base host 附带鉴权、失败回退 100%/非强制。
 */
suspend fun applyTrustedReleaseMetadata(
    info: UpdateInfo,
    allowedMetaHosts: Set<String>,
    apiHost: String,
    fetch: suspend (url: URL, includeAuth: Boolean) -> String,
): UpdateInfo {
    val metaUrl = info.metaUrl ?: return info
    val url = runCatching { URL(metaUrl) }.getOrNull() ?: return info
    if (!url.protocol.equals("https", ignoreCase = true)) return info
    val host = url.host?.lowercase(Locale.ROOT) ?: return info
    if (host !in allowedMetaHosts) return info
    val body = try {
        fetch(url, host == apiHost)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        return info
    }
    val meta = runCatching { UpdateMetaParser.parse(body) }.getOrNull() ?: return info
    return UpdateMetaParser.apply(info, meta)
}
