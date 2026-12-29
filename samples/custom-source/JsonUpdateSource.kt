package io.github.releasekite.sample.customsource

import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/**
 * 参考实现：从自定义 HTTPS JSON manifest 读取版本信息（需复制到宿主 App 适配）。
 *
 * - 对应 release.example.json 的字段；可在 `scripts/validate-custom-source.py` 中先校验 manifest；
 * - 本文件不参与 ReleaseKite Gradle 构建（示例代码，使用 Android 平台自带的 org.json）；
 * - 安全：只接受 HTTPS manifest，响应体上限 256KB；APK 下载由 ReleaseKite 的
 *   downloadHostAllowlist + 内置下载器完成，安装前仍走 SHA/签名/包名校验；
 * - 宿主可在 `fetchLatest` 中附加 token header（这里故意不把 token 放进 URL/manifest）；
 *   若 APK 资产也需要鉴权，请使用 README 中“私有/鉴权源”路径（注入 downloadScheduler）。
 */
class JsonUpdateSource(
    private val manifestUrl: String,
    private val userAgent: String = "ReleaseKite-CustomSource-Example",
    private val allowedManifestHost: String? = runCatching { URL(manifestUrl).host.lowercase() }.getOrNull(),
    private val authorizationProvider: (() -> String?)? = null,
) : UpdateSource {

    override suspend fun fetchLatest(channel: UpdateChannel): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL(manifestUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw UpdateException(UpdateFailure.IncompleteRelease, "manifestUrl must be HTTPS")
            }
            if (allowedManifestHost != null && url.host.lowercase() != allowedManifestHost) {
                throw UpdateException(UpdateFailure.IncompleteRelease, "manifest host rejected")
            }
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 8_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", userAgent)
                connection.setRequestProperty("Accept", "application/json")
                authorizationProvider?.invoke()?.takeIf { it.isNotBlank() }?.let {
                    connection.setRequestProperty("Authorization", it)
                }
                val code = connection.responseCode
                if (code !in 200..299) throw UpdateException(UpdateFailure.Http(code))
                val bytes = connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (out.size() + read > MAX_MANIFEST_BYTES) {
                            throw UpdateException(UpdateFailure.Parse, "manifest too large")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                val json = JSONObject(bytes.toString(Charsets.UTF_8))
                fun text(name: String): String? =
                    if (!json.has(name) || json.isNull(name)) null else json.optString(name).takeIf { it.isNotBlank() }
                val version = text("versionName")
                    ?: throw UpdateException(UpdateFailure.Parse, "missing versionName")
                val apkUrl = text("apkUrl")
                    ?: throw UpdateException(UpdateFailure.Parse, "missing apkUrl")
                val htmlUrl = text("htmlUrl")
                    ?: throw UpdateException(UpdateFailure.Parse, "missing htmlUrl")
                val size = if (json.has("apkSizeBytes") && !json.isNull("apkSizeBytes")) json.getLong("apkSizeBytes") else 0L
                val sha = text("sha256")
                val shaUrl = text("sha256Url")
                if (sha == null && shaUrl == null) throw UpdateException(UpdateFailure.NoChecksum)
                val manifestChannel = if (text("channel") == "BETA") UpdateChannel.BETA else UpdateChannel.STABLE
                // 与 GitHub 源一致：Beta 通道允许 stable 版本参与；仅 stable 请求不得返回 beta。
                if (channel == UpdateChannel.STABLE && manifestChannel == UpdateChannel.BETA) {
                    throw UpdateException(UpdateFailure.NoRelease, "beta release is not visible on STABLE channel")
                }
                UpdateInfo(
                    versionName = version,
                    tagName = text("tagName") ?: "v$version",
                    title = text("title").orEmpty(),
                    notes = text("notes").orEmpty(),
                    publishedAt = text("publishedAt"),
                    htmlUrl = htmlUrl,
                    apkUrl = apkUrl,
                    apkSizeBytes = size,
                    sha256 = sha,
                    sha256Url = shaUrl,
                    channel = manifestChannel,
                    rolloutPercent = json.optInt("rolloutPercent", 100).coerceIn(0, 100),
                    minSupportedVersion = text("minSupportedVersion"),
                    metaUrl = text("metaUrl"),
                )
            } catch (e: JSONException) {
                throw UpdateException(UpdateFailure.Parse, e.message)
            } catch (e: IOException) {
                throw UpdateException(UpdateFailure.Network, e.message)
            } finally {
                connection.disconnect()
            }
        }
    }

    private companion object {
        const val MAX_MANIFEST_BYTES = 256 * 1024
    }
}
