package io.github.releasekite.core

import io.github.releasekite.core.testing.MockHttpsServer
import io.github.releasekite.core.testing.MockResponse
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `UpdateSource` / `UpdateDownloader` 的本地 Mock HTTPS 端到端测试
 * （迁移自 ZhiBox `UpdateApiAndDownloaderTest`，14 个用例）。
 *
 * 覆盖：200 解析、update.json 元数据（直连/镜像回退/重定向/坏 JSON 降级）、404、403 限流、
 * 镜像回退、SHA 校验、`.sha256` 回退、域名白名单。全部走 127.0.0.1 自签 TLS
 * （复用 [io.github.releasekite.core.testing.TestTlsSupport]），不访问外网。
 */
class UpdateApiAndDownloaderTest {

    private val config = ReleaseKiteConfig(repository = "IAmKings/ZhiBox")

    private val releaseJson = """
        {
          "tag_name": "v0.1.7",
          "name": "ZhiBox v0.1.7",
          "draft": false,
          "prerelease": false,
          "published_at": "2026-10-27T00:00:00Z",
          "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.7",
          "body": "## 0. v0.1.7\n- 更新",
          "assets": [
            {"name": "zhibox-0.1.7-abc1234-release-signed.apk", "size": 9,
             "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/zhibox-0.1.7-abc1234-release-signed.apk",
             "digest": "sha256:${"a".repeat(64)}"}
          ]
        }
    """.trimIndent()

    private val payload = "test-apk!".toByteArray(Charsets.UTF_8)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun testInfo(
        apkUrl: String,
        size: Long = payload.size.toLong(),
        sha: String? = sha256(payload),
        shaUrl: String? = null,
    ) = UpdateInfo(
        versionName = "0.1.7",
        tagName = "v0.1.7",
        title = "ZhiBox v0.1.7",
        notes = "更新内容",
        publishedAt = "2026-10-27T00:00:00Z",
        htmlUrl = "https://github.com/IAmKings/ZhiBox/releases",
        apkUrl = apkUrl,
        apkSizeBytes = size,
        sha256 = sha,
        sha256Url = shaUrl,
    )

    /** 把任意 host 的 URL 映射到本地 Mock TLS 服务器（按 path），用于 github.com 元数据地址。 */
    private fun connectionFactory(server: MockHttpsServer): (URL) -> HttpURLConnection = { url ->
        URL(server.baseUrl(url.path)).openConnection() as HttpURLConnection
    }

    // ── API ─────────────────────────────────────────────────────

    @Test
    fun api_parsesLatestReleaseResponse() = runBlocking {
        MockHttpsServer { MockResponse(200, releaseJson) }.use { server ->
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val result = api.fetchLatest()
            assertTrue("应成功：$result", result.isSuccess)
            val info = result.getOrThrow()
            assertEquals("0.1.7", info.versionName)
            assertEquals(9L, info.apkSizeBytes)
            assertTrue("markdown 清洗后应保留正文：${info.notes}", info.notes.contains("更新"))
            assertEquals(1, server.requests.size)
            assertEquals("GET", server.requests.first().method)
        }
    }

    @Test
    fun api_appliesUpdateMetaFromReleaseAsset() = runBlocking {
        val server = MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> {
                    val metaUrl = "https://github.com/meta/update.json"
                    val json = """
                        {
                          "tag_name": "v0.1.9",
                          "name": "ZhiBox v0.1.9",
                          "draft": false,
                          "prerelease": false,
                          "published_at": "2026-10-28T00:00:00Z",
                          "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.9",
                          "body": "- 更新",
                          "assets": [
                            {"name": "zhibox-0.1.9-abc1234-release-signed.apk", "size": 9,
                             "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.9/zhibox-0.1.9-abc1234-release-signed.apk",
                             "digest": "sha256:${"a".repeat(64)}"},
                            {"name": "zhibox-0.1.9-abc1234-update.json", "size": 100,
                             "browser_download_url": "$metaUrl"}
                          ]
                        }
                    """.trimIndent()
                    MockResponse(200, json)
                }

                request.path.startsWith("/meta/") -> MockResponse(
                    200,
                    """{"schema":1,"rolloutPercent":25,"minSupportedVersion":"0.1.5"}""",
                )

                else -> MockResponse(404, "{}")
            }
        }
        server.use {
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val info = api.fetchLatest().getOrThrow()
            assertEquals(25, info.rolloutPercent)
            assertEquals("0.1.5", info.minSupportedVersion)
            assertTrue(server.requests.any { it.path.startsWith("/meta/") })
        }
    }

    @Test
    fun api_fallsBackToMirrorWhenMetaDirectUnreachable() = runBlocking {
        lateinit var server: MockHttpsServer
        server = MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> {
                    val metaUrl = "https://github.com/meta/direct/update.json"
                    val json = """
                        {
                          "tag_name": "v0.1.12", "name": "v0.1.12", "draft": false,
                          "prerelease": true, "body": "- 更新",
                          "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.12",
                          "assets": [
                            {"name": "zhibox-0.1.12-abc-release-signed.apk", "size": 9,
                             "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.12/zhibox-0.1.12-abc-release-signed.apk",
                             "digest": "sha256:${"a".repeat(64)}"},
                            {"name": "zhibox-0.1.12-abc-update.json", "size": 100,
                             "browser_download_url": "$metaUrl"}
                          ]
                        }
                    """.trimIndent()
                    MockResponse(200, "[$json]")
                }

                request.path.startsWith("/meta/direct/") -> MockResponse(502, "{}")
                request.path.startsWith("/mirror/") -> MockResponse(
                    200,
                    """{"schema":1,"rolloutPercent":100,"minSupportedVersion":"0.1.11"}""",
                )

                else -> MockResponse(404, "{}")
            }
        }
        server.use {
            val mirrorConfig = config.copy(downloadMirrors = listOf(server.baseUrl("/mirror/")))
            val api = GitHubUpdateSource(
                config = mirrorConfig,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val info = api.fetchLatest(UpdateChannel.BETA).getOrThrow()
            assertEquals("0.1.12", info.versionName)
            assertEquals("0.1.11", info.minSupportedVersion)
            assertTrue(server.requests.any { it.path.startsWith("/mirror/") })
        }
    }

    @Test
    fun api_metaRedirectIsFollowedWithHostValidation() = runBlocking {
        val server = MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> {
                    val metaUrl = "https://github.com/meta/start"
                    val json = """
                        {
                          "tag_name": "v0.1.17", "name": "v0.1.17", "draft": false,
                          "prerelease": false, "body": "- 更新",
                          "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.17",
                          "assets": [
                            {"name": "zhibox-0.1.17-abc-release-signed.apk", "size": 9,
                             "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.17/zhibox-0.1.17-abc-release-signed.apk",
                             "digest": "sha256:${"a".repeat(64)}"},
                            {"name": "zhibox-0.1.17-abc-update.json", "size": 100,
                             "browser_download_url": "$metaUrl"}
                          ]
                        }
                    """.trimIndent()
                    MockResponse(200, json)
                }

                request.path.startsWith("/meta/start") -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to "/meta/final"),
                )

                request.path.startsWith("/meta/final") -> MockResponse(
                    200,
                    """{"schema":1,"rolloutPercent":10,"minSupportedVersion":"0.1.5"}""",
                )

                else -> MockResponse(404, "{}")
            }
        }
        server.use {
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val info = api.fetchLatest().getOrThrow()
            assertEquals(10, info.rolloutPercent)
            assertEquals("0.1.5", info.minSupportedVersion)
            assertTrue(server.requests.any { it.path == "/meta/final" })
        }
    }

    @Test
    fun api_sendsIfNoneMatchAndReusesCachedInfoOn304() = runBlocking {
        MockHttpsServer { request ->
            if (request.headers["if-none-match"] == "\"v1\"") {
                MockResponse(304, "")
            } else {
                MockResponse(200, releaseJson, headers = mapOf("ETag" to "\"v1\""))
            }
        }.use { server ->
            val store = InMemoryUpdateStore()
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
                store = store,
            )
            val first = api.fetchLatest().getOrThrow()
            assertEquals("0.1.7", first.versionName)
            assertTrue(server.requests.first().headers["if-none-match"] == null)
            assertEquals("\"v1\"", store.cachedEtag(UpdateChannel.STABLE))
            assertNull(store.cachedInfo())

            // 模拟 Manager 将成功结果写入缓存后再检查：应带 If-None-Match，304 返回缓存信息。
            store.saveCached(first)
            val second = api.fetchLatest().getOrThrow()
            assertEquals(first, second)
            assertEquals(2, server.requests.size)
            assertEquals("\"v1\"", server.requests[1].headers["if-none-match"])
        }
    }

    @Test
    fun api_304StillRefreshesMetadataAsset() = runBlocking {
        var rollout = 10
        val releaseWithMeta = """
            {
              "tag_name": "v0.1.7", "name": "ZhiBox v0.1.7", "draft": false,
              "prerelease": false, "published_at": "2026-10-27T00:00:00Z",
              "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.7",
              "body": "- 更新",
              "assets": [
                {"name": "zhibox-0.1.7-abc-release-signed.apk", "size": 9,
                 "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/zhibox-0.1.7-abc-release-signed.apk",
                 "digest": "sha256:${"a".repeat(64)}"},
                {"name": "zhibox-0.1.7-abc-update.json", "size": 100,
                 "browser_download_url": "https://github.com/meta/update.json"}
              ]
            }
        """.trimIndent()
        MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> {
                    if (request.headers["if-none-match"] == "\"v1\"") {
                        MockResponse(304, "")
                    } else {
                        MockResponse(200, releaseWithMeta, headers = mapOf("ETag" to "\"v1\""))
                    }
                }
                request.path.startsWith("/meta/update.json") ->
                    MockResponse(200, """{"schema":1,"rolloutPercent":$rollout}""")
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val store = InMemoryUpdateStore()
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
                store = store,
            )
            val first = api.fetchLatest().getOrThrow()
            assertEquals(10, first.rolloutPercent)
            store.saveCached(first)

            rollout = 80
            val second = api.fetchLatest().getOrThrow()
            assertEquals("0.1.7", second.versionName)
            assertEquals(
                "304 后仍应重新拉取 -update.json 并应用新灰度",
                80,
                second.rolloutPercent,
            )
            assertEquals(1, server.requests.count { it.headers["if-none-match"] == "\"v1\"" })
            assertEquals(2, server.requests.count { it.path.startsWith("/meta/update.json") })
        }
    }

    @Test
    fun api_cancellationDuringReleaseBodyDisconnectsPromptly() = runBlocking {
        MockHttpsServer {
            MockResponse(200, releaseJson, chunkSize = 16, chunkDelayMs = 50L)
        }.use { server ->
            val captured = AtomicReference<Throwable?>()
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val job = launch(Dispatchers.Default) {
                try {
                    api.fetchLatest().getOrThrow()
                } catch (t: Throwable) {
                    captured.set(t)
                }
            }
            try {
                withTimeout(5_000L) {
                    while (server.requests.isEmpty()) delay(5)
                }
                delay(60)
                val cancelAt = System.nanoTime()
                job.cancel()
                withTimeout(2_000L) { job.join() }
                val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                assertTrue("Release 响应体读取阶段取消应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
            } finally {
                job.cancel()
            }
            assertTrue("取消应原样抛出而不是 Network：${captured.get()}", captured.get() is CancellationException)
        }
    }

    @Test
    fun api_cancellationDuringMetadataBodyPropagatesCancellation() = runBlocking {
        val releaseWithMeta = """
            {
              "tag_name": "v0.1.7", "name": "ZhiBox v0.1.7", "draft": false,
              "prerelease": false, "published_at": "2026-10-27T00:00:00Z",
              "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.7",
              "body": "- 更新",
              "assets": [
                {"name": "zhibox-0.1.7-abc-release-signed.apk", "size": 9,
                 "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/zhibox-0.1.7-abc-release-signed.apk",
                 "digest": "sha256:${"a".repeat(64)}"},
                {"name": "zhibox-0.1.7-abc-update.json", "size": 100,
                 "browser_download_url": "https://github.com/meta/update.json"}
              ]
            }
        """.trimIndent()
        val slowMeta = """{"schema":1,"rolloutPercent":50${" ".repeat(4_000)}}"""
        MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> MockResponse(200, releaseWithMeta)
                request.path.startsWith("/meta/update.json") ->
                    MockResponse(200, slowMeta, chunkSize = 16, chunkDelayMs = 20L)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val captured = AtomicReference<Throwable?>()
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val job = launch(Dispatchers.Default) {
                try {
                    api.fetchLatest().getOrThrow()
                } catch (t: Throwable) {
                    captured.set(t)
                }
            }
            try {
                withTimeout(5_000L) {
                    while (server.requests.none { it.path.startsWith("/meta/update.json") }) delay(5)
                }
                delay(60)
                val cancelAt = System.nanoTime()
                job.cancel()
                withTimeout(2_000L) { job.join() }
                val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                assertTrue("元数据响应体读取阶段取消应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
            } finally {
                job.cancel()
            }
            assertTrue(
                "元数据读取取消不得吞成默认值或 success：${captured.get()}",
                captured.get() is CancellationException,
            )
        }
    }

    @Test
    fun api_304MetadataFailureFallsBackToDefaultRolloutAndNotForced() = runBlocking {
        val cached = testInfo(
            apkUrl = "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/zhibox-0.1.7-abc-release-signed.apk",
        ).copy(
            rolloutPercent = 50,
            minSupportedVersion = "0.1.7",
            metaUrl = "https://github.com/meta/update.json",
        )
        MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> MockResponse(304, "")
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val store = InMemoryUpdateStore().apply {
                saveCached(cached)
                saveCachedEtag(UpdateChannel.STABLE, "\"v1\"")
            }
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
                store = store,
            )
            val info = api.fetchLatest().getOrThrow()
            assertEquals("元数据失败应回退默认 100% 灰度", 100, info.rolloutPercent)
            assertNull("元数据失败应回退非强制", info.minSupportedVersion)
        }
    }

    @Test
    fun api_etagAdvancesOnlyAfterCacheAcceptsNewInfo() = runBlocking {
        val releaseJsonV2 = """
            {
              "tag_name": "v0.1.8", "name": "ZhiBox v0.1.8", "draft": false,
              "prerelease": false, "published_at": "2026-10-27T00:00:00Z",
              "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.8",
              "body": "- 更新",
              "assets": [
                {"name": "zhibox-0.1.8-abc-release-signed.apk", "size": 9,
                 "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.8/zhibox-0.1.8-abc-release-signed.apk",
                 "digest": "sha256:${"a".repeat(64)}"}
              ]
            }
        """.trimIndent()
        MockHttpsServer { request ->
            when (request.headers["if-none-match"]) {
                "\"e2\"" -> MockResponse(304, "")
                "\"e1\"" -> MockResponse(200, releaseJsonV2, headers = mapOf("ETag" to "\"e2\""))
                else -> MockResponse(200, releaseJson, headers = mapOf("ETag" to "\"e1\""))
            }
        }.use { server ->
            val store = InMemoryUpdateStore()
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
                store = store,
            )
            val first = api.fetchLatest().getOrThrow()
            assertEquals("0.1.7", first.versionName)
            assertEquals("\"e1\"", store.cachedEtag(UpdateChannel.STABLE))
            store.saveCached(first)

            val second = api.fetchLatest().getOrThrow()
            assertEquals("0.1.8", second.versionName)
            assertEquals(
                "Manager 接受新缓存前不得提前持久化新 ETag",
                "\"e1\"",
                store.cachedEtag(UpdateChannel.STABLE),
            )
            store.saveCached(second)

            val third = api.fetchLatest().getOrThrow()
            assertEquals("0.1.8", third.versionName)
            assertEquals("\"e2\"", store.cachedEtag(UpdateChannel.STABLE))
            assertEquals("\"e2\"", server.requests.last().headers["if-none-match"])
        }
    }

    @Test
    fun api_withoutCachedInfoDoesNotSendConditionalRequestAndHandles304AsParseFailure() = runBlocking {
        MockHttpsServer { MockResponse(304, "") }.use { server ->
            val store = InMemoryUpdateStore().apply { saveCachedEtag(UpdateChannel.STABLE, "\"stale\"") }
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
                store = store,
            )
            // 只有 ETag 没有缓存信息时不发条件请求。
            val error = api.fetchLatest().exceptionOrNull()
            assertTrue("304 且无缓存应为 Parse 失败：$error", error is UpdateException)
            assertEquals(UpdateFailure.Parse, (error as UpdateException).failure)
            assertNull(server.requests.first().headers["if-none-match"])
        }
    }

    @Test
    fun api_badMetaJsonFallsBackToMirror() = runBlocking {
        lateinit var server: MockHttpsServer
        server = MockHttpsServer { request ->
            when {
                request.path.startsWith("/repos/") -> {
                    val metaUrl = "https://github.com/meta/direct/update.json"
                    val json = """
                        {
                          "tag_name": "v0.1.17", "name": "v0.1.17", "draft": false,
                          "prerelease": false, "body": "- 更新",
                          "html_url": "https://github.com/IAmKings/ZhiBox/releases/tag/v0.1.17",
                          "assets": [
                            {"name": "zhibox-0.1.17-abc-release-signed.apk", "size": 9,
                             "browser_download_url": "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.17/zhibox-0.1.17-abc-release-signed.apk",
                             "digest": "sha256:${"a".repeat(64)}"},
                            {"name": "zhibox-0.1.17-abc-update.json", "size": 100,
                             "browser_download_url": "$metaUrl"}
                          ]
                        }
                    """.trimIndent()
                    MockResponse(200, json)
                }

                request.path.startsWith("/meta/direct/") ->
                    MockResponse(200, "<html>bad gateway</html>", contentType = "text/html")

                request.path.startsWith("/mirror/") -> MockResponse(
                    200,
                    """{"schema":1,"rolloutPercent":30,"minSupportedVersion":"0.1.6"}""",
                )

                else -> MockResponse(404, "{}")
            }
        }
        server.use {
            val mirrorConfig = config.copy(downloadMirrors = listOf(server.baseUrl("/mirror/")))
            val api = GitHubUpdateSource(
                config = mirrorConfig,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val info = api.fetchLatest().getOrThrow()
            assertEquals(30, info.rolloutPercent)
            assertEquals("0.1.6", info.minSupportedVersion)
        }
    }

    @Test
    fun api_404MapsToNoRelease() = runBlocking {
        MockHttpsServer { MockResponse(404, "{}") }.use { server ->
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val error = api.fetchLatest().exceptionOrNull() as UpdateException
            assertEquals(UpdateFailure.NoRelease, error.failure)
        }
    }

    @Test
    fun api_403WithRateLimitHeaderMapsToRateLimited() = runBlocking {
        MockHttpsServer {
            MockResponse(
                403,
                "{}",
                headers = mapOf("X-RateLimit-Remaining" to "0"),
            )
        }.use { server ->
            val api = GitHubUpdateSource(
                config = config,
                releasesApiBase = server.baseUrl("/repos/IAmKings/ZhiBox/releases"),
                openConnection = connectionFactory(server),
            )
            val error = api.fetchLatest().exceptionOrNull() as UpdateException
            val http = error.failure as UpdateFailure.Http
            assertTrue(http.rateLimited)
        }
    }

    // ── 下载 ─────────────────────────────────────────────────────

    private fun newDownloader() = HttpUpdateDownloader(
        config = config,
        testAllowedHosts = setOf("127.0.0.1"),
        freeBytes = { Long.MAX_VALUE },
    )

    @Test
    fun downloader_triesRemainingRouteWhenFirstIs404() = runBlocking {
        val dir = createTempDir("update-dl-route-ok")
        val payloadText = payload.toString(Charsets.UTF_8)
        try {
            MockHttpsServer { request ->
                if (request.path.startsWith("/https://github.com/")) {
                    MockResponse(200, payloadText)
                } else {
                    MockResponse(404, "not found")
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config,
                    mirrorPrefixes = listOf("https://gh-proxy.test/"),
                    openConnection = connectionFactory(server),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    testInfo(
                        apkUrl = "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/x-release-signed.apk",
                    ),
                    dir,
                    "releasekite",
                )
                assertArrayEquals(payload, file.readBytes())
                assertTrue(server.requests.any { it.path.startsWith("/https://github.com/") })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_allRoutes404MapsToReleaseUnavailable() = runBlocking {
        val dir = createTempDir("update-dl-all-gone")
        try {
            MockHttpsServer { MockResponse(404, "not found") }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config,
                    mirrorPrefixes = listOf("https://gh-proxy.test/"),
                    openConnection = connectionFactory(server),
                    freeBytes = { Long.MAX_VALUE },
                )
                val error = try {
                    downloader.download(
                        testInfo(
                            apkUrl = "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/x-release-signed.apk",
                        ),
                        dir,
                        "releasekite",
                    )
                    null
                } catch (e: UpdateException) {
                    e
                }
                assertEquals(UpdateFailure.ReleaseUnavailable, error?.failure)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_404MapsToReleaseUnavailable() = runBlocking {
        val dir = createTempDir("update-dl-gone")
        try {
            MockHttpsServer { MockResponse(404, "not found") }.use { server ->
                val error = try {
                    newDownloader().download(
                        testInfo(apkUrl = server.baseUrl("/gone.apk")),
                        dir,
                        "releasekite",
                    )
                    null
                } catch (e: UpdateException) {
                    e
                }
                assertEquals(UpdateFailure.ReleaseUnavailable, error?.failure)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_downloadsVerifiesAndRenames() = runBlocking {
        val dir = createTempDir("update-dl-ok")
        try {
            MockHttpsServer {
                MockResponse(200, String(payload, Charsets.ISO_8859_1), "application/octet-stream")
            }.use { server ->
                val info = testInfo(server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"))
                var progress = 0
                val file = newDownloader().download(info, dir, "releasekite") { _, _ -> progress++ }
                assertTrue(file.isFile)
                assertArrayEquals(payload, file.readBytes())
                assertTrue("应至少回调一次进度", progress >= 1)
                assertEquals("releasekite-0.1.7.apk", file.name)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_rejectsShaMismatchAndDeletesPart() = runBlocking {
        val dir = createTempDir("update-dl-bad-sha")
        try {
            MockHttpsServer {
                MockResponse(200, String(payload, Charsets.ISO_8859_1), "application/octet-stream")
            }.use { server ->
                val info = testInfo(
                    apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                    sha = "b".repeat(64),
                )
                val error = runCatching { newDownloader().download(info, dir, "releasekite") }
                    .exceptionOrNull() as UpdateException
                assertEquals(UpdateFailure.ChecksumMismatch, error.failure)
                assertFalse(File(dir, "releasekite-0.1.7.apk.part").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_refusesWithoutAnyChecksum() = runBlocking {
        val dir = createTempDir("update-dl-no-sha")
        try {
            val error = runCatching {
                newDownloader().download(
                    testInfo(
                        apkUrl = "https://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/x.apk",
                        sha = null,
                        shaUrl = null,
                    ),
                    dir,
                    "releasekite",
                )
            }.exceptionOrNull() as UpdateException
            assertEquals(UpdateFailure.NoChecksum, error.failure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_parsesContentRangeStart() {
        assertEquals(123L, HttpUpdateDownloader.contentRangeStart("bytes 123-456/789"))
        assertEquals(0L, HttpUpdateDownloader.contentRangeStart("bytes 0-10/*"))
        assertTrue(HttpUpdateDownloader.contentRangeStart("garbage") == null)
    }

    // ── 安全链负向用例（2026-10-30 深审） ──────────────────────
    // 下载 URL 必须同时满足：https + GITHUB_HOSTS 白名单 + 本仓库 release 资产路径；
    // 任一不满足都必须在 validateAllowedUrl 阶段抛 IncompleteRelease，且不得发起连接。

    /** 只要校验阶段被绕过就会立刻失败的连接工厂（断言“拒绝发生在建连之前”）。 */
    private fun securityRejectDownloader() = HttpUpdateDownloader(
        config = config,
        openConnection = { url -> throw AssertionError("安全链校验通过前不得发起连接：$url") },
        freeBytes = { Long.MAX_VALUE },
    )

    private fun securityInfo(apkUrl: String) = UpdateInfo(
        versionName = "0.1.7",
        tagName = "v0.1.7",
        title = "ZhiBox v0.1.7",
        notes = "",
        publishedAt = null,
        htmlUrl = "https://github.com/IAmKings/ZhiBox/releases",
        apkUrl = apkUrl,
        apkSizeBytes = payload.size.toLong(),
        sha256 = "a".repeat(64),
        sha256Url = null,
    )

    private suspend fun assertRejectedBeforeConnecting(apkUrl: String, dir: File) {
        val error = runCatching {
            securityRejectDownloader().download(securityInfo(apkUrl), dir, "releasekite")
        }.exceptionOrNull() as UpdateException
        assertEquals(UpdateFailure.IncompleteRelease, error.failure)
    }

    @Test
    fun downloader_rejectsNonHttpsApkUrl() = runBlocking {
        val dir = createTempDir("update-dl-http")
        try {
            assertRejectedBeforeConnecting(
                "http://github.com/IAmKings/ZhiBox/releases/download/v0.1.7/x-release-signed.apk",
                dir,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_rejectsNonWhitelistedHost() = runBlocking {
        val dir = createTempDir("update-dl-bad-host")
        try {
            assertRejectedBeforeConnecting(
                "https://evil.example.com/IAmKings/ZhiBox/releases/download/v0.1.7/x-release-signed.apk",
                dir,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_rejectsForeignRepositoryReleasePath() = runBlocking {
        val dir = createTempDir("update-dl-bad-path")
        try {
            assertRejectedBeforeConnecting(
                "https://github.com/OtherOwner/OtherRepo/releases/download/v0.1.7/x-release-signed.apk",
                dir,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun api_propagatesCancellationInsteadOfParseFailure() = runBlocking {
        val api = GitHubUpdateSource(
            config = config,
            releasesApiBase = "https://127.0.0.1/repos/IAmKings/ZhiBox/releases",
            openConnection = { throw CancellationException("cancelled") },
        )
        val error = runCatching { api.fetchLatest() }.exceptionOrNull()
        assertTrue("取消应原样抛出，不应变成 Parse 失败：$error", error is CancellationException)
    }

    @Test
    fun downloader_recordsRouteFailureWhenOverallTimeoutCancels() = runBlocking {
        val dir = createTempDir("update-dl-overall-timeout")
        try {
            // TimeoutCancellationException 的构造器是 internal，用真实的 withTimeout 生成实例。
            val overallTimeout = runCatching {
                withTimeout(1L) { delay(10L) }
            }.exceptionOrNull()
            assertTrue("先准备一个整体超时异常：$overallTimeout", overallTimeout is TimeoutCancellationException)

            val recorded = mutableListOf<RouteHealth>()
            val downloader = HttpUpdateDownloader(
                config = config,
                testAllowedHosts = setOf("127.0.0.1"),
                // 宿主 withTimeout 到点会以 TimeoutCancellationException 取消下载协程；
                // 逐线路必须记成一次 Timeout 失败，否则连续失败永不累计、冷却不生效（#2）。
                openConnection = { throw checkNotNull(overallTimeout) },
                freeBytes = { Long.MAX_VALUE },
            )
            val error = runCatching {
                downloader.download(
                    info = testInfo(apkUrl = "https://127.0.0.1/releases/download/v0.1.7/x.apk"),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onRouteResult = { recorded += it },
                )
            }.exceptionOrNull()

            assertTrue("取消语义必须保留：$error", error is TimeoutCancellationException)
            val direct = recorded.single()
            assertEquals(UpdateRouteSelector.DIRECT_ID, direct.id)
            assertEquals(1, direct.consecutiveFailures)
            assertEquals("首失败还未到冷却阈值", 0L, direct.cooldownUntil)
        } finally {
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun downloader_scopeCancellationDoesNotRecordRouteFailure() = runBlocking {
        val dir = createTempDir("update-dl-scope-cancel")
        try {
            val recorded = mutableListOf<RouteHealth>()
            val downloader = HttpUpdateDownloader(
                config = config,
                testAllowedHosts = setOf("127.0.0.1"),
                // 普通的 scope 取消不是线路故障，不能污染线路健康。
                openConnection = { throw CancellationException("work cancelled") },
                freeBytes = { Long.MAX_VALUE },
            )
            val error = runCatching {
                downloader.download(
                    info = testInfo(apkUrl = "https://127.0.0.1/releases/download/v0.1.7/x.apk"),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onRouteResult = { recorded += it },
                )
            }.exceptionOrNull()

            assertTrue("取消应原样上抛：$error", error is CancellationException)
            assertTrue("取消不应记为线路失败", recorded.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_rateLimitUsesSingleSharedThrottleAcrossSingleAndMultiSegments() = runBlocking {
        val payload = largePayload
        rangeAwareServer(payload).use { server ->
            listOf(1, 2, 4).forEach { segmentCount ->
                val dir = createTempDir("update-dl-ratelimit-$segmentCount")
                try {
                    val acquired = AtomicLong(0L)
                    val calls = AtomicInteger(0)
                    val throttle = object : TransferThrottle {
                        override suspend fun acquire(bytes: Long) {
                            calls.incrementAndGet()
                            acquired.addAndGet(bytes)
                        }
                    }
                    var factoryCalls = 0
                    var configuredRate = -1L
                    val downloader = HttpUpdateDownloader(
                        config = config.copy(
                            downloadSegments = segmentCount,
                            downloadMaxBytesPerSecond = 262_144L,
                        ),
                        testAllowedHosts = setOf("127.0.0.1"),
                        freeBytes = { Long.MAX_VALUE },
                    )
                    downloader.throttleFactory = { rate ->
                        factoryCalls++
                        configuredRate = rate
                        throttle
                    }
                    val progress = mutableListOf<Pair<Long, Long>>()
                    val file = downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = payload.size.toLong(),
                            sha = sha256(payload),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                        onProgress = { downloaded, total -> progress += downloaded to total },
                    )
                    assertArrayEquals(payload, file.readBytes())
                    assertEquals("segments=$segmentCount 只创建一次限速器", 1, factoryCalls)
                    assertEquals(262_144L, configuredRate)
                    assertEquals(
                        "segments=$segmentCount 合计读取字节应全部经过共享限速器",
                        payload.size.toLong(),
                        acquired.get(),
                    )
                    assertTrue("segments=$segmentCount 应分块读取并逐个申请配额", calls.get() > 1)
                    assertEquals(payload.size.toLong(), progress.last().first)
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun downloader_zeroRateLimitNeverCreatesThrottle() = runBlocking {
        val payload = largePayload
        val dir = createTempDir("update-dl-nolimit")
        try {
            rangeAwareServer(payload).use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 1, downloadMaxBytesPerSecond = 0L),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                downloader.throttleFactory = { error("0=不限速时不得创建限速器") }
                val progress = mutableListOf<Pair<Long, Long>>()
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = payload.size.toLong(),
                        sha = sha256(payload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onProgress = { downloaded, total -> progress += downloaded to total },
                )
                assertArrayEquals(payload, file.readBytes())
                assertEquals(payload.size.toLong(), progress.last().first)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_sharedRateLimitPacesSingleAndMultiSegmentsWithVirtualClock() = runBlocking {
        val payload = largePayload
        val rate = 262_144L
        rangeAwareServer(payload).use { server ->
            listOf(1, 2, 4).forEach { segmentCount ->
                val dir = createTempDir("update-dl-vclock-$segmentCount")
                try {
                    val virtualNanos = AtomicLong(0L)
                    val downloader = HttpUpdateDownloader(
                        config = config.copy(
                            downloadSegments = segmentCount,
                            downloadMaxBytesPerSecond = rate,
                        ),
                        testAllowedHosts = setOf("127.0.0.1"),
                        freeBytes = { Long.MAX_VALUE },
                    )
                    downloader.throttleFactory = { configuredRate ->
                        assertEquals(rate, configuredRate)
                        TokenBucketRateLimiter(
                            bytesPerSecond = configuredRate,
                            clockNanos = { virtualNanos.get() },
                            sleepNanos = { nanos -> virtualNanos.addAndGet(nanos) },
                        )
                    }
                    val file = downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = payload.size.toLong(),
                            sha = sha256(payload),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                    assertArrayEquals(payload, file.readBytes())
                    // 初始桶容量 = 1 秒配额；其余字节按 rate 补充，虚拟时间下界为理论最小耗时。
                    val minimumNanos = (payload.size - rate) * 1_000_000_000L / rate
                    val elapsed = virtualNanos.get()
                    assertTrue(
                        "segments=$segmentCount 合计吞吐不得超过上限：elapsed=$elapsed min=$minimumNanos",
                        elapsed >= minimumNanos,
                    )
                    assertTrue(
                        "segments=$segmentCount 不应过度限速：elapsed=$elapsed min=$minimumNanos",
                        elapsed <= minimumNanos + 2_000_000_000L,
                    )
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun downloader_customHostAllowlistAllowsCustomPathAndHeadersOnlyOnInitialHop() = runBlocking {
        val payload = "custom-source-apk-payload".toByteArray(Charsets.UTF_8)
        val payloadSha = sha256(payload)
        MockHttpsServer { request ->
            when (request.path) {
                "/custom/app.apk.sha256" -> MockResponse(200, payloadSha, "text/plain")
                "/custom/app.apk" -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to "/custom/final.apk"),
                )
                "/custom/final.apk" -> MockResponse(
                    200,
                    String(payload, Charsets.ISO_8859_1),
                    "application/octet-stream",
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val dir = createTempDir("update-dl-custom-host")
            try {
                val downloader = HttpUpdateDownloader(
                    config = config.copy(requireChecksum = true),
                    freeBytes = { Long.MAX_VALUE },
                    allowedDownloadHosts = setOf("127.0.0.1"),
                    requestHeadersProvider = {
                        mapOf("Authorization" to "Bearer secret", "X-Custom-Header" to "1")
                    },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/custom/app.apk"),
                        size = payload.size.toLong(),
                        sha = null,
                        shaUrl = server.baseUrl("/custom/app.apk.sha256"),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(payload, file.readBytes())

                val shaRequest = server.requests.first { it.path == "/custom/app.apk.sha256" }
                assertEquals("Bearer secret", shaRequest.headers["authorization"])
                val initial = server.requests.first { it.path == "/custom/app.apk" }
                assertEquals("Bearer secret", initial.headers["authorization"])
                assertEquals("1", initial.headers["x-custom-header"])
                val redirected = server.requests.first { it.path == "/custom/final.apk" }
                assertNull("重定向请求不得携带认证头", redirected.headers["authorization"])
                assertNull(redirected.headers["x-custom-header"])
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun downloader_customHostAllowlistRejectsUnlistedHost() = runBlocking {
        MockHttpsServer { MockResponse(404, "{}") }.use { server ->
            val dir = createTempDir("update-dl-custom-deny")
            try {
                val downloader = HttpUpdateDownloader(
                    config = config,
                    allowedDownloadHosts = setOf("files.example.com"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/custom/app.apk"),
                            sha = "a".repeat(64),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue("未列入白名单的 host 必须拒绝：$error", error is UpdateException)
                assertEquals(UpdateFailure.IncompleteRelease, (error as UpdateException).failure)
                assertEquals("应在建立连接前拒绝", 0, server.requests.size)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun downloader_customHostAllowlistRejectsRedirectToUnlistedHost() = runBlocking {
        MockHttpsServer { request ->
            if (request.path == "/custom/app.apk") {
                MockResponse(302, "", headers = mapOf("Location" to "https://evil.example/app.apk"))
            } else {
                MockResponse(404, "{}")
            }
        }.use { server ->
            val dir = createTempDir("update-dl-custom-redirect-deny")
            try {
                val downloader = HttpUpdateDownloader(
                    config = config,
                    allowedDownloadHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/custom/app.apk"),
                            sha = "a".repeat(64),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue("重定向到白名单外 host 必须拒绝：$error", error is UpdateException)
                assertEquals(UpdateFailure.IncompleteRelease, (error as UpdateException).failure)
                assertEquals("只应请求初始白名单 host", 1, server.requests.size)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun downloader_customHostModeDoesNotFallbackToConfiguredGitHubMirrors() = runBlocking {
        MockHttpsServer { MockResponse(500, "{}") }.use { server ->
            val dir = createTempDir("update-dl-custom-no-mirror")
            try {
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadMirrors = listOf("https://mirror.example/")),
                    allowedDownloadHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/custom/app.apk"),
                            sha = "a".repeat(64),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue(error is UpdateException)
                assertEquals(
                    "自定义源模式不应尝试内置 GitHub 镜像（否则会因镜像 host 不在自定义白名单而变成 IncompleteRelease）",
                    UpdateFailure.Http(500),
                    (error as UpdateException).failure,
                )
                assertEquals(1, server.requests.size)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private val largePayload = ByteArray(1_100_000) { (97 + (it % 26)).toByte() }

    /** Range 服务器：解析 `bytes=start-end` 返回 206 切片；无 Range 返回 200 整包。 */
    private fun rangeAwareServer(payload: ByteArray): MockHttpsServer = MockHttpsServer { request ->
        val range = request.headers["range"]
        if (range == null) {
            MockResponse(200, String(payload, Charsets.ISO_8859_1), "application/octet-stream")
        } else {
            val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)
                ?: error("unexpected Range header: $range")
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            MockResponse(
                206,
                String(payload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                "application/octet-stream",
                headers = mapOf("Content-Range" to "bytes $start-$end/${payload.size}"),
            )
        }
    }

    @Test
    fun downloader_splitsLargeFileIntoSegmentsAndAssembles() = runBlocking {
        val dir = createTempDir("update-dl-segments")
        try {
            rangeAwareServer(largePayload).use { server ->
                val recorded = mutableListOf<RouteHealth>()
                val progress = mutableListOf<Pair<Long, Long>>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onRouteResult = { recorded += it },
                    onProgress = { downloaded, total -> progress += downloaded to total },
                )

                assertArrayEquals(largePayload, file.readBytes())
                assertEquals("应发出 4 个分片请求", 4, server.requests.size)
                assertEquals(4, server.requests.mapNotNull { it.headers["range"] }.size)
                val parsed = server.requests
                    .mapNotNull { it.headers["range"] }
                    .map { r ->
                        val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(r)!!
                        m.groupValues[1].toLong() to m.groupValues[2].toLong()
                    }
                    .sortedBy { it.first }
                assertEquals(0L, parsed.first().first)
                assertEquals(largePayload.size - 1L, parsed.last().second)
                for (i in 1 until parsed.size) {
                    assertEquals("分段应连续不重叠", parsed[i - 1].second + 1, parsed[i].first)
                }
                assertEquals(1, recorded.size)
                assertTrue(progress.isNotEmpty())
                assertEquals(largePayload.size.toLong(), progress.last().first)
                assertTrue(progress.all { it.second == largePayload.size.toLong() })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_adaptiveSegmentsUseRangeOnFastUnmeteredNetwork() = runBlocking {
        val dir = createTempDir("update-dl-adaptive-unmetered")
        try {
            rangeAwareServer(largePayload).use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(
                        downloadSegments = 0,
                        adaptiveSegmentsUnmeteredOnly = true,
                    ),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                    isUnmeteredNetwork = true,
                    throughputHintBytesPerSecond = 4L * 1024 * 1024,
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                // 1.1 MiB 自适应 → 2 片；不应按固定 4 片请求。
                assertEquals(2, server.requests.size)
                assertTrue(server.requests.all { it.headers["range"] != null })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_adaptiveSegmentsFallBackToSingleStreamOnMeteredNetwork() = runBlocking {
        val dir = createTempDir("update-dl-adaptive-metered")
        try {
            rangeAwareServer(largePayload).use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(
                        downloadSegments = 0,
                        adaptiveSegmentsUnmeteredOnly = true,
                    ),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                    isUnmeteredNetwork = false,
                    throughputHintBytesPerSecond = 4L * 1024 * 1024,
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertEquals(1, server.requests.size)
                assertTrue(server.requests.single().headers["range"] == null)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_adaptiveSegmentsRetryTransientFailurePerSegment() = runBlocking {
        val dir = createTempDir("update-dl-adaptive-retry")
        try {
            val seenEnds = mutableSetOf<Int>()
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val firstForSegment = synchronized(seenEnds) { seenEnds.add(end) }
                if (firstForSegment) {
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, start + 100), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    )
                } else {
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    )
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 0),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                    isUnmeteredNetwork = true,
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("自适应分片下瞬时失败应逐段重试", server.requests.size > 2)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_adaptiveSegmentsRetryCapsAtTwoAndRecordsRouteCooldown() = runBlocking {
        val dir = createTempDir("update-dl-adaptive-retry-cap")
        val now = 1_700_000_000_000L
        try {
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                // 所有尝试都只返回 100 字节（Content-Range 声称完整区间），必然耗尽每片重试。
                MockResponse(
                    206,
                    String(largePayload.copyOfRange(start, start + 100), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                )
            }.use { server ->
                val recorded = mutableListOf<RouteHealth>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 0),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                    nowMillis = { now },
                    isUnmeteredNetwork = true,
                )
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = largePayload.size.toLong(),
                            sha = sha256(largePayload),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                        routeHealth = mapOf(
                            UpdateRouteSelector.DIRECT_ID to RouteHealth(
                                id = UpdateRouteSelector.DIRECT_ID,
                                consecutiveFailures = 1,
                                lastFailureAt = now,
                            ),
                        ),
                        onRouteResult = { recorded += it },
                    )
                }.exceptionOrNull()
                assertTrue("应抛出 Network：$error", error is UpdateException)
                assertEquals(UpdateFailure.Network, (error as UpdateException).failure)
                // 1.1 MiB 自适应 = 2 片；每片 1 次初试 + 最多 2 次重试（3 请求/片）。
                // 两个分片并发：先失败的分片抛错后会取消仍在退避的兄弟分片，因此总请求数不固定；
                // 按 Range 的 end（每个分片固定不变）分组，验证每片不超过 3 次且至少一片耗尽重试。
                val requestsBySegmentEnd = server.requests.groupBy { req ->
                    val range = req.headers["range"] ?: error("expected range request")
                    Regex("""bytes=\d+-(\d+)""").matchEntire(range)!!.groupValues[1].toInt()
                }
                val counts = requestsBySegmentEnd.mapValues { it.value.size }
                assertTrue("每个分片最多 3 次请求（1 初试 + 2 重试）：$counts", counts.values.all { it <= 3 })
                assertTrue("至少一个分片应耗尽 2 次重试：$counts", counts.values.any { it == 3 })
                val health = recorded.single()
                assertEquals(UpdateRouteSelector.DIRECT_ID, health.id)
                assertEquals(2, health.consecutiveFailures)
                assertTrue("连续失败达到阈值应进入 6h 冷却：${health.cooldownUntil}", health.cooldownUntil > now)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_resumesPartialSegmentsAfterFailure() = runBlocking {
        val dir = createTempDir("update-dl-segments-resume")
        try {
            // 第一轮：每片只返回 100 字节（Content-Range 声称完整区间），触发失败但保留分片进度。
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val take = minOf(100, end - start + 1)
                MockResponse(
                    206,
                    String(largePayload.copyOfRange(start, start + take), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                )
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val first = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = largePayload.size.toLong(),
                            sha = sha256(largePayload),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue("首轮应因分片不完整失败：$first", first is UpdateException)
            }

            rangeAwareServer(largePayload).use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                // 续传验证：第二轮发出的 Range 请求总长度必须小于整包（已有分片被复用）。
                val requestedBytes = server.requests
                    .mapNotNull { it.headers["range"] }
                    .sumOf { r ->
                        val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(r)!!
                        m.groupValues[2].toLong() - m.groupValues[1].toLong() + 1
                    }
                assertTrue(
                    "第二轮应续传而不是重下全部（实际请求 $requestedBytes / ${largePayload.size}）",
                    requestedBytes < largePayload.size.toLong(),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_fallsBackToSingleStreamWhenServerIgnoresRange() = runBlocking {
        val dir = createTempDir("update-dl-segments-fallback")
        try {
            MockHttpsServer {
                MockResponse(200, String(largePayload, Charsets.ISO_8859_1), "application/octet-stream")
            }.use { server ->
                val progress = mutableListOf<Long>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onProgress = { downloaded, _ -> progress += downloaded },
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("应先尝试分片", server.requests.any { it.headers["range"] != null })
                assertTrue("回退后应走无 Range 的单流", server.requests.any { it.headers["range"] == null })
                assertTrue(
                    "回退重下时进度不得倒退：$progress",
                    progress.zipWithNext().all { (a, b) -> b >= a },
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_invalidatesSegmentsWhenAssetIdentityChanges() = runBlocking {
        val dir = createTempDir("update-dl-segments-identity")
        val payloadA = ByteArray(largePayload.size) { 'a'.code.toByte() }
        val payloadB = ByteArray(largePayload.size) { 'b'.code.toByte() }
        try {
            // 第一轮：payloadA 每片只给 100 字节，留下部分分段状态。
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val take = minOf(100, end - start + 1)
                MockResponse(
                    206,
                    String(payloadA.copyOfRange(start, start + take), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${payloadA.size}"),
                )
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val first = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = payloadA.size.toLong(),
                            sha = sha256(payloadA),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue("首轮应失败：$first", first is UpdateException)
            }

            // 第二轮：同样大小/URL，但资产内容与 digest 变化；不得复用第一轮分片。
            val requestedBytes = java.util.concurrent.atomic.AtomicLong(0L)
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                requestedBytes.addAndGet((end - start + 1).toLong())
                MockResponse(
                    206,
                    String(payloadB.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${payloadB.size}"),
                )
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = payloadB.size.toLong(),
                        sha = sha256(payloadB),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(payloadB, file.readBytes())
                assertEquals(
                    "资产身份变化必须整包重下，不复用旧分片",
                    payloadB.size.toLong(),
                    requestedBytes.get(),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_retriesTransientSegmentFailureBeforeGivingUp() = runBlocking {
        val dir = createTempDir("update-dl-segments-retry")
        try {
            val seenEnds = mutableSetOf<Int>()
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val firstForSegment = synchronized(seenEnds) { seenEnds.add(end) }
                if (firstForSegment) {
                    // 每个分段首次只给 100 字节，制造一次可重试的短包。
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, start + 100), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    )
                } else {
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    )
                }
            }.use { server ->
                val recorded = mutableListOf<RouteHealth>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                    onRouteResult = { recorded += it },
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("分段重试后应成功且只记一次线路成功", recorded.size == 1)
                assertTrue("发生过重试（请求数应 > 4）", server.requests.size > 4)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_reportsFileUnavailableWhenSegmentStateCannotBeCreated() = runBlocking {
        val dir = createTempDir("update-dl-segments-readonly")
        try {
            MockHttpsServer {
                error("分段目录不可创建时不应发起下载请求")
            }.use { server ->
                assertTrue("测试需要可写的临时目录被改为只读", dir.setWritable(false))
                try {
                    val downloader = HttpUpdateDownloader(
                        config = config.copy(downloadSegments = 4),
                        testAllowedHosts = setOf("127.0.0.1"),
                        freeBytes = { Long.MAX_VALUE },
                    )
                    val error = runCatching {
                        downloader.download(
                            info = testInfo(
                                apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                                size = largePayload.size.toLong(),
                                sha = sha256(largePayload),
                            ),
                            targetDir = dir,
                            filePrefix = "releasekite",
                        )
                    }.exceptionOrNull()
                    assertTrue("应分类为 FileUnavailable：$error", error is UpdateException)
                    assertEquals(UpdateFailure.FileUnavailable, (error as UpdateException).failure)
                } finally {
                    dir.setWritable(true)
                }
            }
        } finally {
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_reportsInsufficientSpaceBeforeAnyRequest() = runBlocking {
        val dir = createTempDir("update-dl-no-space")
        try {
            MockHttpsServer {
                error("磁盘不足时不应发起下载请求")
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { 0L },
                )
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = largePayload.size.toLong(),
                            sha = sha256(largePayload),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull() as UpdateException
                assertEquals(UpdateFailure.InsufficientSpace, error.failure)
                assertTrue(server.requests.isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_cleansStaleSegmentDirectoryWhenSingleStreamDownloads() = runBlocking {
        val dir = createTempDir("update-dl-segments-cleanup")
        try {
            val stale = File(dir, "releasekite-0.1.7.apk.part.segments")
            stale.mkdirs()
            File(stale, "plan").writeText("old-plan")
            MockHttpsServer {
                MockResponse(200, String(payload, Charsets.ISO_8859_1), "application/octet-stream")
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config,
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk")),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(payload, file.readBytes())
                assertTrue("单流下载应清理遗留的 .segments 目录", !stale.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_keepsSingleStreamWhenFileTooSmallForSegments() = runBlocking {
        val dir = createTempDir("update-dl-segments-small")
        try {
            MockHttpsServer {
                MockResponse(200, String(payload, Charsets.ISO_8859_1), "application/octet-stream")
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk")),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(payload, file.readBytes())
                assertEquals(1, server.requests.size)
                assertTrue(server.requests.single().headers["range"] == null)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // ── M2/R3：并发、边界与取消（S1/S2/S3） ─────────────────────

    @Test
    fun downloader_downloadsSegmentsInParallel() = runBlocking {
        val dir = createTempDir("update-dl-segments-parallel")
        try {
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val firstTwoArrived = CountDownLatch(2)
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                val current = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, current) }
                firstTwoArrived.countDown()
                // 并行时两个分片会同时停留在 handler 里；串行实现会在这里超时后逐个通过。
                firstTwoArrived.await(2, TimeUnit.SECONDS)
                try {
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    )
                } finally {
                    inFlight.decrementAndGet()
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue(
                    "分片应真正并行执行（maxInFlight=${maxInFlight.get()}）",
                    maxInFlight.get() >= 2,
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_fallsBackToSingleStreamOn416() = runBlocking {
        val dir = createTempDir("update-dl-segments-416")
        try {
            MockHttpsServer { request ->
                if (request.headers["range"] != null) {
                    MockResponse(416, "")
                } else {
                    MockResponse(200, String(largePayload, Charsets.ISO_8859_1), "application/octet-stream")
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("应先尝试分片", server.requests.any { it.headers["range"] != null })
                assertTrue("416 后应回退无 Range 单流", server.requests.any { it.headers["range"] == null })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_fallsBackToSingleStreamWhenContentRangeMissing() = runBlocking {
        val dir = createTempDir("update-dl-segments-no-content-range")
        try {
            MockHttpsServer { request ->
                val range = request.headers["range"]
                if (range != null) {
                    val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                    val start = m.groupValues[1].toInt()
                    val end = m.groupValues[2].toInt()
                    // 206 但缺少 Content-Range：不得按 Range 使用，必须回退单流。
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                        "application/octet-stream",
                    )
                } else {
                    MockResponse(200, String(largePayload, Charsets.ISO_8859_1), "application/octet-stream")
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("应先尝试分片", server.requests.any { it.headers["range"] != null })
                assertTrue("缺失 Content-Range 后应回退单流", server.requests.any { it.headers["range"] == null })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_fallsBackToSingleStreamWhenContentRangeInvalid() = runBlocking {
        val dir = createTempDir("update-dl-segments-bad-content-range")
        try {
            MockHttpsServer { request ->
                val range = request.headers["range"]
                if (range != null) {
                    val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                    val start = m.groupValues[1].toInt()
                    val end = m.groupValues[2].toInt()
                    MockResponse(
                        206,
                        String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                        "application/octet-stream",
                        headers = mapOf(
                            // 起点与请求 Range 不一致，属于非法 Content-Range。
                            "Content-Range" to "bytes ${start + 1}-$end/${largePayload.size}",
                        ),
                    )
                } else {
                    MockResponse(200, String(largePayload, Charsets.ISO_8859_1), "application/octet-stream")
                }
            }.use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = testInfo(
                        apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                        size = largePayload.size.toLong(),
                        sha = sha256(largePayload),
                    ),
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                assertTrue("应先尝试分片", server.requests.any { it.headers["range"] != null })
                assertTrue("非法 Content-Range 后应回退单流", server.requests.any { it.headers["range"] == null })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_discardsOverlongSegmentFileAndRedownloads() = runBlocking {
        val dir = createTempDir("update-dl-segments-corrupt-length")
        try {
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                MockResponse(
                    206,
                    String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                )
            }.use { server ->
                val info = testInfo(
                    apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                    size = largePayload.size.toLong(),
                    sha = sha256(largePayload),
                )
                val part = File(dir, "releasekite-0.1.7.apk.part")
                val segDir = HttpUpdateDownloader.segmentDirFor(part)
                val segments = SegmentStore.planFor(largePayload.size.toLong(), 4)
                assertTrue(segDir.mkdirs())
                File(segDir, "plan").writeText(
                    "v1|${largePayload.size}|${segments.size}|${info.versionName}|${info.tagName}|" +
                        "/repos/x/releases/download/v0.1.7/x.apk|${info.sha256}",
                )
                // 分片 0 比应有长度多 1 字节：视为损坏，必须清空整组分段重下。
                File(segDir, "segment-0").writeBytes(ByteArray((segments.first().length + 1L).toInt()) { 1 })

                val requestedBytes = java.util.concurrent.atomic.AtomicLong(0L)
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val file = downloader.download(
                    info = info,
                    targetDir = dir,
                    filePrefix = "releasekite",
                )
                assertArrayEquals(largePayload, file.readBytes())
                server.requests.mapNotNull { it.headers["range"] }.forEach { r ->
                    val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(r)!!
                    requestedBytes.addAndGet(m.groupValues[2].toLong() - m.groupValues[1].toLong() + 1L)
                }
                assertEquals(
                    "损坏分片不得复用，应重新下载整包",
                    largePayload.size.toLong(),
                    requestedBytes.get(),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_clearsSegmentStateWhenAssembledFileFailsChecksum() = runBlocking {
        val dir = createTempDir("update-dl-segments-bad-sha")
        try {
            rangeAwareServer(largePayload).use { server ->
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val part = File(dir, "releasekite-0.1.7.apk.part")
                val segDir = HttpUpdateDownloader.segmentDirFor(part)
                val error = runCatching {
                    downloader.download(
                        info = testInfo(
                            apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                            size = largePayload.size.toLong(),
                            sha = sha256("different-content".toByteArray()),
                        ),
                        targetDir = dir,
                        filePrefix = "releasekite",
                    )
                }.exceptionOrNull()
                assertTrue("应因 SHA 不符失败：$error", error is UpdateException)
                assertEquals(UpdateFailure.ChecksumMismatch, (error as UpdateException).failure)
                assertFalse("不得留下目标 APK", File(dir, "releasekite-0.1.7.apk").exists())
                assertFalse("不得留下 .part", part.exists())
                assertFalse("校验失败后应清理分段目录", segDir.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_cancellationDisconnectsSlowSingleStream() = runBlocking {
        val dir = createTempDir("update-dl-cancel-single")
        try {
            MockHttpsServer {
                MockResponse(
                    200,
                    String(largePayload, Charsets.ISO_8859_1),
                    "application/octet-stream",
                    chunkSize = 1024,
                    chunkDelayMs = 20,
                )
            }.use { server ->
                val started = CompletableDeferred<Unit>()
                val captured = AtomicReference<Throwable?>()
                val downloader = HttpUpdateDownloader(
                    config = config,
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val job = launch(Dispatchers.Default) {
                    try {
                        downloader.download(
                            info = testInfo(
                                apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                                size = largePayload.size.toLong(),
                                sha = sha256(largePayload),
                            ),
                            targetDir = dir,
                            filePrefix = "releasekite",
                            onProgress = { downloaded, _ -> if (downloaded > 0L) started.complete(Unit) },
                        )
                    } catch (t: Throwable) {
                        captured.set(t)
                    }
                }
                try {
                    withTimeout(5_000) { started.await() }
                    val cancelAt = System.nanoTime()
                    job.cancel()
                    withTimeout(2_000) { job.join() }
                    val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                    assertTrue("取消应迅速打断阻塞读，实际 ${elapsedMs}ms", elapsedMs < 1_500)
                } finally {
                    job.cancel()
                }
                assertTrue("取消应原样抛出：${captured.get()}", captured.get() is CancellationException)
                val part = File(dir, "releasekite-0.1.7.apk.part")
                assertTrue("取消后应保留 .part 供续传", part.isFile && part.length() > 0L)
                assertFalse("取消后不得留下目标 APK", File(dir, "releasekite-0.1.7.apk").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_cancellationDuringRedirectResponseHeadersDisconnectsPromptly() = runBlocking {
        val dir = createTempDir("update-dl-cancel-headers-redirect")
        try {
            MockHttpsServer { request ->
                when (request.path) {
                    "/start" -> MockResponse(302, "", headers = mapOf("Location" to "/slow"))
                    "/slow" -> MockResponse(
                        200,
                        "late-body",
                        "application/octet-stream",
                        headerDelayMs = 5_000L,
                    )
                    else -> MockResponse(404, "")
                }
            }.use { server ->
                val captured = AtomicReference<Throwable?>()
                val downloader = HttpUpdateDownloader(
                    config = config,
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val job = launch(Dispatchers.Default) {
                    try {
                        downloader.download(
                            info = testInfo(
                                apkUrl = server.baseUrl("/start"),
                                size = "late-body".length.toLong(),
                                sha = sha256("late-body".toByteArray()),
                            ),
                            targetDir = dir,
                            filePrefix = "releasekite",
                        )
                    } catch (t: Throwable) {
                        captured.set(t)
                    }
                }
                try {
                    // /slow 已被服务端读取并进入 headerDelay：客户端此时阻塞在重定向后的 responseCode。
                    withTimeout(5_000L) {
                        while (server.requests.none { it.path == "/slow" }) delay(5)
                    }
                    val cancelAt = System.nanoTime()
                    job.cancel()
                    withTimeout(2_000L) { job.join() }
                    val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                    assertTrue("等待响应头阶段取消应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
                } finally {
                    job.cancel()
                }
                assertTrue("取消应原样抛出：${captured.get()}", captured.get() is CancellationException)
                assertFalse(File(dir, "releasekite-0.1.7.apk").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_cancellationDuringSegmentResponseHeadersDisconnectsPromptly() = runBlocking {
        val dir = createTempDir("update-dl-cancel-headers-segments")
        try {
            MockHttpsServer {
                MockResponse(
                    206,
                    "late",
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes 0-0/${largePayload.size}"),
                    headerDelayMs = 5_000L,
                )
            }.use { server ->
                val captured = AtomicReference<Throwable?>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val job = launch(Dispatchers.Default) {
                    try {
                        downloader.download(
                            info = testInfo(
                                apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                                size = largePayload.size.toLong(),
                                sha = sha256(largePayload),
                            ),
                            targetDir = dir,
                            filePrefix = "releasekite",
                        )
                    } catch (t: Throwable) {
                        captured.set(t)
                    }
                }
                try {
                    withTimeout(5_000L) {
                        while (server.requests.isEmpty()) delay(5)
                    }
                    val cancelAt = System.nanoTime()
                    job.cancel()
                    withTimeout(2_000L) { job.join() }
                    val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                    assertTrue("分片等待响应头阶段取消应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
                } finally {
                    job.cancel()
                }
                assertTrue("取消应原样抛出：${captured.get()}", captured.get() is CancellationException)
                assertFalse(File(dir, "releasekite-0.1.7.apk").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloader_cancellationDisconnectsSlowSegments() = runBlocking {
        val dir = createTempDir("update-dl-cancel-segments")
        try {
            MockHttpsServer { request ->
                val range = request.headers["range"] ?: error("expected range request")
                val m = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range)!!
                val start = m.groupValues[1].toInt()
                val end = m.groupValues[2].toInt()
                MockResponse(
                    206,
                    String(largePayload.copyOfRange(start, end + 1), Charsets.ISO_8859_1),
                    "application/octet-stream",
                    headers = mapOf("Content-Range" to "bytes $start-$end/${largePayload.size}"),
                    chunkSize = 512,
                    chunkDelayMs = 20,
                )
            }.use { server ->
                val started = CompletableDeferred<Unit>()
                val captured = AtomicReference<Throwable?>()
                val downloader = HttpUpdateDownloader(
                    config = config.copy(downloadSegments = 4),
                    testAllowedHosts = setOf("127.0.0.1"),
                    freeBytes = { Long.MAX_VALUE },
                )
                val job = launch(Dispatchers.Default) {
                    try {
                        downloader.download(
                            info = testInfo(
                                apkUrl = server.baseUrl("/repos/x/releases/download/v0.1.7/x.apk"),
                                size = largePayload.size.toLong(),
                                sha = sha256(largePayload),
                            ),
                            targetDir = dir,
                            filePrefix = "releasekite",
                            onProgress = { downloaded, _ -> if (downloaded > 0L) started.complete(Unit) },
                        )
                    } catch (t: Throwable) {
                        captured.set(t)
                    }
                }
                try {
                    withTimeout(5_000) { started.await() }
                    val cancelAt = System.nanoTime()
                    job.cancel()
                    withTimeout(2_000) { job.join() }
                    val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
                    assertTrue("取消应迅速打断所有分片阻塞读，实际 ${elapsedMs}ms", elapsedMs < 1_500)
                } finally {
                    job.cancel()
                }
                assertTrue("取消应原样抛出：${captured.get()}", captured.get() is CancellationException)
                val part = File(dir, "releasekite-0.1.7.apk.part")
                val segDir = HttpUpdateDownloader.segmentDirFor(part)
                assertTrue("取消后应保留分段目录供续传", segDir.isDirectory)
                assertTrue(
                    "取消后应保留已下载的分片字节",
                    segDir.listFiles().orEmpty().any { it.name.startsWith("segment-") && it.length() > 0L },
                )
                assertFalse("取消后不得留下目标 APK", File(dir, "releasekite-0.1.7.apk").exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createTempDir(prefix: String): File =
        java.nio.file.Files.createTempDirectory(prefix).toFile()
}
