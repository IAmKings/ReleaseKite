package io.github.releasekite.core.internal

import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 统一的安全 HTTP 客户端：手动跟随重定向（≤ [UpdateDefaults.MAX_REDIRECTS] 跳）、逐跳 HTTPS +
 * host 白名单校验，并可统一注入 Range / Accept 等请求头。
 *
 * 供下载器、GitHub API 与 `-update.json` 元数据抓取共用，避免同一套重定向/白名单逻辑多处漂移。
 * 调用方负责按场景传入初始跳与后续跳允许的 host 集合，以及可选的初始 URL 路径校验。
 */
// 公开供同仓库可选源模块（releasekite-source-gitea / releasekite-source-gitee）复用统一重定向/白名单/取消语义；
// 位于 .internal 包，不属于面向宿主的稳定 API 契约。
class SafeHttpClient(
    private val userAgent: String,
    private val openConnection: (URL) -> HttpURLConnection,
) {

    fun hostOf(url: String): String? =
        runCatching { URL(url).host?.lowercase(Locale.ROOT) }.getOrNull()

    fun mirrorHosts(mirrorPrefixes: List<String>): Set<String> =
        mirrorPrefixes.mapNotNull { hostOf(it) }.toSet()

    suspend fun openFollowingRedirects(
        url: URL,
        initialAllowedHosts: Set<String>,
        redirectAllowedHosts: Set<String>,
        rangeHeader: String? = null,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        initialValidator: ((URL) -> Unit)? = null,
        initialRequestHeaders: Map<String, String> = emptyMap(),
        configure: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var current = url
        repeat(UpdateDefaults.MAX_REDIRECTS + 1) { hop ->
            currentCoroutineContext().ensureActive()
            val initial = hop == 0
            validate(current, if (initial) initialAllowedHosts else redirectAllowedHosts)
            if (initial && initialValidator != null) initialValidator(current)
            val connection = openConnection(current).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", userAgent)
                if (rangeHeader != null) setRequestProperty("Range", rangeHeader)
                // 初始请求专属头（如 API ETag）只随首跳发送，绝不分发到重定向目标。
                if (initial) {
                    initialRequestHeaders.forEach { (name, value) -> setRequestProperty(name, value) }
                }
                configure(this)
            }
            // 建连/等响应头阶段同样监听取消；取消/超时会立即 disconnect，而不是等 readTimeout。
            val code = try {
                connection.responseCodeCancellable()
            } catch (t: Throwable) {
                runCatching { connection.disconnect() }
                throw t
            }
            if (isRedirect(code)) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw UpdateException(UpdateFailure.IncompleteRelease, "重定向缺少 Location")
                }
                current = URL(current, location)
            } else {
                return connection
            }
        }
        throw UpdateException(UpdateFailure.IncompleteRelease, "重定向次数过多")
    }

    /**
     * 读取响应体并强制 [maxBytes] 上限；逐块检查协程取消，取消/超时时立即断连以打断阻塞读。
     */
    suspend fun readBody(connection: HttpURLConnection, maxBytes: Int): String =
        connection.withDisconnectOnCancel {
            connection.inputStream.use { input -> readLimited(input, maxBytes) }
        }

    private fun isRedirect(code: Int): Boolean =
        code == 301 || code == 302 || code == 303 || code == 307 || code == 308

    private fun validate(url: URL, allowedHosts: Set<String>) {
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "拒绝非 https 下载地址")
        }
        val host = url.host?.lowercase(Locale.ROOT)
        if (host == null || host !in allowedHosts) {
            throw UpdateException(UpdateFailure.IncompleteRelease, "下载域名不在白名单：${url.host}")
        }
    }
}
