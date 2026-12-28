package io.github.releasekite.core

import io.github.releasekite.core.internal.GITHUB_HOSTS
import io.github.releasekite.core.internal.SafeHttpClient
import io.github.releasekite.core.internal.readLimited
import io.github.releasekite.core.internal.withDisconnectOnCancel
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * GitHub Release 查询抽象（便于 manager 单测注入 fake）。
 *
 * 移植自 ZhiBox `UpdateApi.kt` 的 `UpdateApi` 接口。
 */
interface UpdateSource {
    /**
     * 查询最新版本。
     * - [UpdateChannel.STABLE]：`releases/latest`；
     * - [UpdateChannel.BETA]：`releases?per_page=N` 中取最高 semver（含 prerelease）。
     */
    suspend fun fetchLatest(channel: UpdateChannel = UpdateChannel.STABLE): Result<UpdateInfo>
}

/**
 * 匿名 GitHub API 客户端（逐段移植 ZhiBox `HttpUpdateApi`）。
 *
 * 设计约束（见 ZhiBox `docs/product/APP_UPDATE_SPEC.md` 与 ReleaseKite 契约 §1.5）：
 * - 只允许 HTTPS + 固定 api.github.com 地址（测试可注入 base URL / 连接工厂）；
 * - 响应体上限 1MB（beta 通道的 releases 列表包含多个 release body）；
 * - 403/429 区分「限流」与普通错误；404 = 无 Release；
 * - 阻塞 IO 全部在 [Dispatchers.IO]，取消时在关键点 `ensureActive()`；
 * - `update.json` 元数据：cache-buster + `Cache-Control: no-cache`、手动重定向 ≤5 跳、
 *   每跳 https + host 白名单、直连失败走镜像、单线路坏 JSON 继续尝试、
 *   最终失败回退默认值（不阻断更新）。相关回归提交：9a8fbea（缓存绕过）、
 *   68d06f0（重定向修复）、992e614（镜像回退）、5f598bb（逐跳 host 校验+坏 JSON 换路）。
 */
class GitHubUpdateSource(
    private val config: ReleaseKiteConfig,
    private val releasesApiBase: String =
        "https://api.github.com/repos/${config.repository}/releases",
    private val userAgent: String = config.userAgent,
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    /**
     * 可选持久化存储：提供 ETag 与缓存信息后，检查会携带 `If-None-Match`，304 时复用缓存。
     * 不传时不做条件请求（保持 0.4.0 行为）。
     */
    private val store: UpdateStore? = null,
) : UpdateSource {

    private val httpClient = SafeHttpClient(userAgent, openConnection)
    private val mirrorPrefixes: List<String> = config.downloadMirrors.filter {
        it.startsWith("https://") && it.endsWith("/")
    }
    private val mirrorHosts: Set<String> = httpClient.mirrorHosts(mirrorPrefixes)
    private val apiAllowedHosts: Set<String> = runCatching {
        URL(releasesApiBase).host?.lowercase(Locale.ROOT)
    }.getOrNull()?.let { host -> setOf(host) + GITHUB_HOSTS } ?: GITHUB_HOSTS
    private val pendingEtags = ConcurrentHashMap<UpdateChannel, PendingEtag>()

    private data class PendingEtag(val info: UpdateInfo, val etag: String?)

    /**
     * 上次检查抓到的新 ETag 只有在 Manager 已把对应 info 写入缓存后才提升为条件请求 ETag。
     * 这样检查被取消/被新任务取代时不会出现“新 ETag + 旧缓存”，避免后续 304 长期返回旧信息。
     */
    private fun promotePendingEtag(channel: UpdateChannel) {
        val updateStore = store ?: return
        val pending = pendingEtags[channel] ?: return
        if (updateStore.cachedInfo() == pending.info) {
            updateStore.saveCachedEtag(channel, pending.etag)
            pendingEtags.remove(channel, pending)
        }
    }

    private fun commitEtag(channel: UpdateChannel, info: UpdateInfo, etag: String?) {
        val updateStore = store ?: return
        val cached = updateStore.cachedInfo()
        if (cached == null || cached == info) {
            updateStore.saveCachedEtag(channel, etag)
            pendingEtags.remove(channel)
        } else {
            pendingEtags[channel] = PendingEtag(info, etag)
        }
    }

    override suspend fun fetchLatest(
        channel: UpdateChannel,
    ): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        val endpoint = when (channel) {
            UpdateChannel.STABLE -> "$releasesApiBase/latest"
            UpdateChannel.BETA -> "$releasesApiBase?per_page=${UpdateDefaults.RELEASES_PER_PAGE}"
        }
        // 上一次检查捕获的 ETag 若已随缓存被 Manager 接受，则先提升，再参与本次条件请求。
        promotePendingEtag(channel)
        // 只有同时存在缓存信息与 ETag 才发条件请求：304 时才有可返回的元数据。
        val conditionalEtag = store?.let { updateStore ->
            if (updateStore.cachedInfo() != null) {
                updateStore.cachedEtag(channel)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        }
        var connection: HttpURLConnection? = null
        try {
            connection = httpClient.openFollowingRedirects(
                url = URL(endpoint),
                initialAllowedHosts = apiAllowedHosts,
                redirectAllowedHosts = apiAllowedHosts,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                initialRequestHeaders = if (conditionalEtag != null) {
                    mapOf("If-None-Match" to conditionalEtag)
                } else {
                    emptyMap()
                },
                configure = { connection ->
                    connection.setRequestProperty("Accept", "application/vnd.github+json")
                    connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                },
            )
            val code = connection.responseCode
            currentCoroutineContext().ensureActive()
            when {
                code == HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    val cached = store?.cachedInfo()
                    if (cached == null) {
                        Result.failure(UpdateException(UpdateFailure.Parse, "304 但缺少缓存信息"))
                    } else {
                        // 304 只省略 Release 响应体；-update.json 仍需按 0.4.0 语义重新拉取，
                        // 且元数据失败时必须回退默认 100%/非强制，不能沿用旧缓存里的灰度/强制。
                        val base = cached.copy(rolloutPercent = 100, minSupportedVersion = null)
                        val refreshed = applyReleaseMeta(base)
                        connection.getHeaderField("ETag")?.takeIf { it.isNotBlank() }?.let { etag ->
                            commitEtag(channel, refreshed, etag)
                        }
                        Result.success(refreshed)
                    }
                }

                code == HttpURLConnection.HTTP_NOT_FOUND ->
                    Result.failure(UpdateException(UpdateFailure.NoRelease, "release 404"))

                code == 403 || code == 429 -> {
                    val remaining = connection.getHeaderField("X-RateLimit-Remaining")
                    val rateLimited = remaining == "0" || code == 429
                    Result.failure(UpdateException(UpdateFailure.Http(code, rateLimited)))
                }

                code !in 200..299 ->
                    Result.failure(UpdateException(UpdateFailure.Http(code)))

                else -> {
                    val activeConnection = connection
                    val body = activeConnection.withDisconnectOnCancel {
                        activeConnection.inputStream.use {
                            readLimited(it, UpdateDefaults.MAX_RELEASE_BODY_BYTES)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    val parsed = when (channel) {
                        UpdateChannel.STABLE -> GitHubReleaseParser.parseLatestRelease(body, config)
                        UpdateChannel.BETA -> GitHubReleaseParser.parseReleaseList(body, config)
                    }
                    // 元数据应用成功后才提交 ETag；没有 ETag 时清除旧值。若 Manager 尚未接受新缓存，
                    // 先挂起 ETag，等 cachedInfo == info 后再持久化（避免新 ETag 配旧缓存）。
                    val info = applyReleaseMeta(parsed)
                    commitEtag(channel, info, activeConnection.getHeaderField("ETag"))
                    Result.success(info)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateException) {
            Result.failure(e)
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            Result.failure(UpdateException(UpdateFailure.Timeout))
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            Result.failure(UpdateException(UpdateFailure.Network))
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(
                (e as? UpdateException) ?: UpdateException(UpdateFailure.Parse, e.message),
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * 读取 Release 资产中的 `*-update.json`（灰度/强制元数据）。
     * 失败时不阻断更新：保持 100% / 非强制默认值。
     */
    private suspend fun applyReleaseMeta(info: UpdateInfo): UpdateInfo {
        val metaUrl = info.metaUrl ?: return info
        val direct = runCatching { URL(metaUrl) }.getOrNull() ?: return info
        if (!direct.protocol.equals("https", ignoreCase = true)) return info
        // 与 APK 下载一致：直连（GitHub 资产 CDN）不可达时按镜像前缀回退。
        // 每条线路都加 cache-buster + no-cache，保证灰度/强制元数据调整后立即生效（9a8fbea）。
        val candidates = buildList {
            add(metaUrl to false)
            mirrorPrefixes.forEach { prefix -> add(prefix + metaUrl to true) }
        }
        for ((candidate, mirrored) in candidates) {
            val url = runCatching { URL(candidate) }.getOrNull() ?: continue
            if (!url.protocol.equals("https", ignoreCase = true)) continue
            val host = url.host?.lowercase(Locale.ROOT)
            if (mirrored) {
                if (host == null || host !in mirrorHosts) continue
            } else {
                if (host == null || host !in GITHUB_HOSTS) continue
            }
            val cacheBusted = runCatching {
                URL(
                    candidate + (if ('?' in candidate) "&" else "?") +
                        "t=" + System.currentTimeMillis(),
                )
            }.getOrNull() ?: url
            val body = fetchMetaFollowingRedirects(
                start = cacheBusted,
                initialMirrored = mirrored,
            ) ?: continue
            // 单条线路 200 但 JSON/内容损坏时继续尝试镜像，不能一条坏节点阻断检查。
            val parsed = try {
                UpdateMetaParser.parse(body)
            } catch (e: Exception) {
                continue
            }
            return UpdateMetaParser.apply(info, parsed)
        }
        return info
    }

    /**
     * 读取元数据（`-update.json`）响应体：走 [SafeHttpClient] 的同址重定向/逐跳白名单规则，
     * 失败/非 2xx/坏 redirect 返回 null，由调用方继续尝试镜像（68d06f0）。
     */
    private suspend fun fetchMetaFollowingRedirects(start: URL, initialMirrored: Boolean): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = httpClient.openFollowingRedirects(
                url = start,
                initialAllowedHosts = if (initialMirrored) mirrorHosts else GITHUB_HOSTS,
                redirectAllowedHosts = GITHUB_HOSTS + mirrorHosts,
                connectTimeoutMs = if (initialMirrored) MIRROR_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS,
                readTimeoutMs = if (initialMirrored) MIRROR_READ_TIMEOUT_MS else READ_TIMEOUT_MS,
                configure = { conn ->
                    conn.setRequestProperty("Accept", "application/json")
                    conn.setRequestProperty("Cache-Control", "no-cache")
                },
            )
            val code = connection.responseCode
            if (code in 200..299) {
                connection.withDisconnectOnCancel {
                    connection.inputStream.use { readLimited(it, UpdateDefaults.MAX_META_BODY_BYTES) }
                }
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 取消/超时触发的断连读失败必须还原为 CancellationException，不能吞成元数据默认值。
            currentCoroutineContext().ensureActive()
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 15_000
        const val MIRROR_CONNECT_TIMEOUT_MS = 8_000
        const val MIRROR_READ_TIMEOUT_MS = 10_000
    }
}
