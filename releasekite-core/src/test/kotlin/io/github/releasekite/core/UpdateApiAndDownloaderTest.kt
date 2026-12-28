package io.github.releasekite.core

import io.github.releasekite.core.testing.MockHttpsServer
import io.github.releasekite.core.testing.MockResponse
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun createTempDir(prefix: String): File =
        java.nio.file.Files.createTempDirectory(prefix).toFile()
}
