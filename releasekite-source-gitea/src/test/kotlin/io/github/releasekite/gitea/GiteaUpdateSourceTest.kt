package io.github.releasekite.gitea

import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.testing.MockHttpsServer
import io.github.releasekite.core.testing.MockResponse
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GiteaUpdateSourceTest {

    private val config = ReleaseKiteConfig(repository = "owner/repo")

    private fun failureOf(result: Result<* >): UpdateFailure {
        val error = result.exceptionOrNull()
        assertTrue("应返回 UpdateException，实际：$error", error is UpdateException)
        return (error as UpdateException).failure
    }

    private fun releaseJson(
        baseUrl: String,
        tag: String = "v1.2.3",
        prerelease: Boolean = false,
        draft: Boolean = false,
        digest: String? = "sha256:${"a".repeat(64)}",
        assets: String? = null,
    ): String {
        val digestField = digest?.let { ""","digest":"$it"""" } ?: ""
        val assetJson = assets ?: """
            [
              {"id":10,"name":"app-1.2.3.apk","size":123$digestField,
               "browser_download_url":"$baseUrl/attachments/app-1.2.3.apk"},
              {"id":11,"name":"app-1.2.3.apk.sha256","size":64,
               "browser_download_url":"$baseUrl/attachments/app-1.2.3.apk.sha256"},
              {"id":12,"name":"app-1.2.3-update.json","size":50,
               "browser_download_url":"$baseUrl/attachments/update.json"}
            ]
        """.trimIndent()
        return """
            {
              "id": 1,
              "tag_name": "$tag",
              "target_commitish": "main",
              "name": "Gitea ${tag}",
              "body": "## Notes\n- fix",
              "draft": $draft,
              "prerelease": $prerelease,
              "created_at": "2026-12-29T00:00:00Z",
              "published_at": "2026-12-29T01:00:00Z",
              "html_url": "$baseUrl/owner/repo/releases/tag/$tag",
              "assets": $assetJson
            }
        """.trimIndent()
    }

    @Test
    fun stableFetchesReleaseWithDigestTokenRedirectAndMetadata() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to "/api/v1/repos/owner/repo/releases/latest-moved"),
                )
                "/api/v1/repos/owner/repo/releases/latest-moved" ->
                    MockResponse(200, releaseJson(baseUrl))
                "/attachments/update.json" ->
                    MockResponse(200, """{"schema":1,"rolloutPercent":25,"minSupportedVersion":"1.0.0"}""")
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config,
                tokenProvider = { "secret-token" },
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals("1.2.3", info.versionName)
            assertEquals("v1.2.3", info.tagName)
            assertEquals("Gitea v1.2.3", info.title)
            assertTrue("markdown 应被纯文本化：${info.notes}", info.notes.contains("Notes"))
            assertEquals("2026-12-29T01:00:00Z", info.publishedAt)
            assertEquals("$baseUrl/attachments/app-1.2.3.apk", info.apkUrl)
            assertEquals(123L, info.apkSizeBytes)
            assertEquals("a".repeat(64), info.sha256)
            assertEquals("$baseUrl/attachments/app-1.2.3.apk.sha256", info.sha256Url)
            assertEquals("$baseUrl/attachments/update.json", info.metaUrl)
            assertEquals(UpdateChannel.STABLE, info.channel)
            assertEquals("元数据应合并 rollout", 25, info.rolloutPercent)
            assertEquals("元数据应合并 minSupportedVersion", "1.0.0", info.minSupportedVersion)

            val initial = server.requests.first { it.path.startsWith("/api/v1/repos/owner/repo/releases/latest") }
            assertEquals("token secret-token", initial.headers["authorization"])
            val redirected = server.requests.first { it.path == "/api/v1/repos/owner/repo/releases/latest-moved" }
            assertNull("重定向不得转发鉴权 token", redirected.headers["authorization"])
            val metadata = server.requests.first { it.path == "/attachments/update.json" }
            assertEquals("token secret-token", metadata.headers["authorization"])
        }
    }

    @Test
    fun stableFallsBackToSha256AssetWhenDigestMissing() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" ->
                    MockResponse(200, releaseJson(baseUrl, digest = null))
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
            assertNull("无 digest 时 sha256 应为空", info.sha256)
            assertEquals("$baseUrl/attachments/app-1.2.3.apk.sha256", info.sha256Url)
        }
    }

    @Test
    fun betaPicksHighestSemverAndSkipsDraft() = runBlocking {
        var baseUrl = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases" -> MockResponse(200, listJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            listJson = """
                [
                  ${releaseJson(baseUrl, tag = "v3.0.0", draft = true)},
                  ${releaseJson(baseUrl, tag = "v1.5.0")},
                  ${releaseJson(baseUrl, tag = "v2.0.0-beta.1", prerelease = true)},
                  ${releaseJson(baseUrl, tag = "not-a-version")}
                ]
            """.trimIndent()
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            val info = source.fetchLatest(UpdateChannel.BETA).getOrThrow()

            assertEquals("2.0.0-beta.1", info.versionName)
            assertEquals(UpdateChannel.BETA, info.channel)
            assertTrue(
                "beta 列表请求应携带 limit",
                server.requests.any { it.path.startsWith("/api/v1/repos/owner/repo/releases?limit=10") },
            )
        }
    }

    @Test
    fun missingChecksumFailsWithNoChecksum() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    200,
                    releaseJson(
                        baseUrl,
                        digest = null,
                        assets = """[{"id":1,"name":"a.apk","size":1,"browser_download_url":"$baseUrl/a.apk"}]""",
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            val error = source.fetchLatest(UpdateChannel.STABLE).exceptionOrNull()
            assertTrue(error is UpdateException)
            assertEquals(UpdateFailure.NoChecksum, (error as UpdateException).failure)
        }
    }

    @Test
    fun multipleApkFailsWithIncompleteRelease() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    200,
                    releaseJson(
                        baseUrl,
                        assets = """
                            [
                              {"id":1,"name":"a.apk","size":1,"digest":"sha256:${"a".repeat(64)}",
                               "browser_download_url":"$baseUrl/a.apk"},
                              {"id":2,"name":"b.apk","size":1,"digest":"sha256:${"b".repeat(64)}",
                               "browser_download_url":"$baseUrl/b.apk"}
                            ]
                        """.trimIndent(),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            val error = source.fetchLatest(UpdateChannel.STABLE).exceptionOrNull()
            assertTrue(error is UpdateException)
            assertEquals(UpdateFailure.IncompleteRelease, (error as UpdateException).failure)
        }
    }

    @Test
    fun notFoundFailsWithNoRelease() = runBlocking {
        MockHttpsServer { MockResponse(404, "{}") }.use { server ->
            val source = GiteaUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            val error = source.fetchLatest(UpdateChannel.STABLE).exceptionOrNull()
            assertTrue(error is UpdateException)
            assertEquals(UpdateFailure.NoRelease, (error as UpdateException).failure)
        }
    }

    @Test
    fun tokenProviderExceptionIsTreatedAsNoToken() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, releaseJson(baseUrl))
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
                tokenProvider = { error("token store unavailable") },
            )

            source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertNull(
                "tokenProvider 抛异常时不得发送 Authorization",
                server.requests.single().headers["authorization"],
            )
        }
    }

    @Test
    fun tokenProviderBlankIsTreatedAsNoToken() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, releaseJson(baseUrl))
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
                tokenProvider = { "   " },
            )

            source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertNull(
                "tokenProvider 返回空白时不得发送 Authorization",
                server.requests.single().headers["authorization"],
            )
        }
    }

    @Test
    fun absentTokenProviderSendsNoAuthorization() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, releaseJson(baseUrl))
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertNull(server.requests.single().headers["authorization"])
        }
    }

    @Test
    fun betaWithAllUnparseableNonDraftTagsFailsWithParse() = runBlocking {
        var baseUrl = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases" -> MockResponse(200, listJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            listJson = """
                [
                  ${releaseJson(baseUrl, tag = "not-a-version")},
                  ${releaseJson(baseUrl, tag = "release-notes")}
                ]
            """.trimIndent()
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            assertEquals(
                UpdateFailure.Parse,
                failureOf(source.fetchLatest(UpdateChannel.BETA)),
            )
        }
    }

    @Test
    fun betaWithOnlyDraftsFailsWithNoRelease() = runBlocking {
        var baseUrl = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases" -> MockResponse(200, listJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            listJson = "[${releaseJson(baseUrl, tag = "v2.0.0", draft = true)}]"
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            assertEquals(
                UpdateFailure.NoRelease,
                failureOf(source.fetchLatest(UpdateChannel.BETA)),
            )
        }
    }

    @Test
    fun stableLatestRejectsDraftAndPrereleaseAsNoRelease() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, latestJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            latestJson = releaseJson(baseUrl, draft = true)
            assertEquals(UpdateFailure.NoRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))

            latestJson = releaseJson(baseUrl, prerelease = true)
            assertEquals(UpdateFailure.NoRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
        }
    }

    @Test
    fun httpErrorsMapStatusCodeAndRateLimit() = runBlocking {
        val cases = listOf(
            Triple("403-no-limit", 403, emptyMap<String, String>()),
            Triple("403-rate-limit", 403, mapOf("X-RateLimit-Remaining" to "0")),
            Triple("429", 429, emptyMap()),
            Triple("500", 500, emptyMap()),
        )
        MockHttpsServer { request ->
            val prefix = request.path.substringBefore("/api/").removePrefix("/")
            val case = cases.firstOrNull { it.first == prefix }
            if (case == null) MockResponse(404, "{}") else MockResponse(case.second, "{}", headers = case.third)
        }.use { server ->
            val root = server.baseUrl("")
            for ((prefix, status, headers) in cases) {
                val source = GiteaUpdateSource(
                    baseUrl = "$root/$prefix",
                    config = config.copy(metadataAssetSuffix = null),
                )
                val failure = failureOf(source.fetchLatest(UpdateChannel.STABLE))
                val expectedRateLimited = status == 429 || headers["X-RateLimit-Remaining"] == "0"
                assertEquals(UpdateFailure.Http(status, expectedRateLimited), failure)
            }
        }
    }

    @Test
    fun invalidJsonOrTagFailsWithParse() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when {
                request.path.startsWith("/bad-json/") -> MockResponse(200, "not-json")
                request.path.startsWith("/bad-tag/") ->
                    MockResponse(200, releaseJson(baseUrl, tag = "not-a-version"))
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val root = server.baseUrl("")
            baseUrl = root
            val badJson = GiteaUpdateSource(
                baseUrl = "$root/bad-json",
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(
                UpdateFailure.Parse,
                failureOf(badJson.fetchLatest(UpdateChannel.STABLE)),
            )

            val badTag = GiteaUpdateSource(
                baseUrl = "$root/bad-tag",
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(
                UpdateFailure.Parse,
                failureOf(badTag.fetchLatest(UpdateChannel.STABLE)),
            )
        }
    }

    @Test
    fun missingApkFailsWithIncompleteRelease() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    200,
                    releaseJson(baseUrl, assets = """[{"id":1,"name":"notes.txt","size":1}]"""),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            assertEquals(
                UpdateFailure.IncompleteRelease,
                failureOf(source.fetchLatest(UpdateChannel.STABLE)),
            )
        }
    }

    @Test
    fun redirectToHostOutsideAllowlistFailsWithIncompleteRelease() = runBlocking {
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to "https://evil.example/release"),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val source = GiteaUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )

            assertEquals(
                UpdateFailure.IncompleteRelease,
                failureOf(source.fetchLatest(UpdateChannel.STABLE)),
            )
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun metadataHostOutsideAllowlistIsNotFetched() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, latestJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            latestJson = releaseJson(baseUrl).replace(
                "$baseUrl/attachments/update.json",
                "https://evil.example/update.json",
            )
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config,
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals(100, info.rolloutPercent)
            assertNull(info.minSupportedVersion)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun metadataFailureFallsBackToDefaults() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        val metaRequest = AtomicInteger(0)
        val metaResponses = listOf(
            MockResponse(404, "{}"),
            MockResponse(200, "not-json"),
        )
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, latestJson)
                "/attachments/update.json" ->
                    metaResponses[metaRequest.getAndIncrement().coerceAtMost(metaResponses.lastIndex)]
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            latestJson = releaseJson(baseUrl)
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config,
            )

            repeat(2) {
                val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
                assertEquals(100, info.rolloutPercent)
                assertNull(info.minSupportedVersion)
            }
            assertEquals(2, metaRequest.get())
        }
    }

    @Test
    fun metadataFromAllowedExternalHostOmitsToken() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(200, latestJson)
                "/attachments/update.json" ->
                    MockResponse(200, """{"schema":1,"rolloutPercent":40,"minSupportedVersion":"1.0.0"}""")
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val port = baseUrl.substringAfterLast(':')
            latestJson = releaseJson(baseUrl).replace(
                "$baseUrl/attachments/update.json",
                "https://localhost:$port/attachments/update.json",
            )
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(downloadHostAllowlist = setOf("localhost")),
                tokenProvider = { "secret-token" },
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals(40, info.rolloutPercent)
            val apiRequest = server.requests.first { it.path.startsWith("/api/") }
            val metadataRequest = server.requests.first { it.path == "/attachments/update.json" }
            assertEquals("token secret-token", apiRequest.headers["authorization"])
            assertNull("外部 metadata host 不得携带 token", metadataRequest.headers["authorization"])
        }
    }

    @Test
    fun cancellationDuringSlowBodyDisconnectsPromptly() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    200,
                    releaseJson(baseUrl).repeat(2),
                    chunkSize = 1,
                    chunkDelayMs = 50L,
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            val deferred = async(Dispatchers.Default) { source.fetchLatest(UpdateChannel.STABLE) }
            withTimeout(5_000L) {
                while (server.requests.isEmpty()) delay(10L)
            }
            delay(200L)
            val cancelAt = System.nanoTime()
            deferred.cancel()
            withTimeout(2_000L) { deferred.join() }
            val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000

            assertTrue(deferred.isCancelled)
            assertTrue("取消慢响应体应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
        }
    }

    @Test
    fun cancellationDuringSlowResponseHeadersDisconnectsPromptly() = runBlocking {
        var baseUrl = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                "/api/v1/repos/owner/repo/releases/latest" -> MockResponse(
                    200,
                    "{}",
                    headerDelayMs = 5_000L,
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            val source = GiteaUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            val deferred = async(Dispatchers.Default) { source.fetchLatest(UpdateChannel.STABLE) }
            withTimeout(5_000L) {
                while (server.requests.isEmpty()) delay(10L)
            }
            val cancelAt = System.nanoTime()
            deferred.cancel()
            withTimeout(2_000L) { deferred.join() }
            val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000

            assertTrue(deferred.isCancelled)
            assertTrue("取消等响应头应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
        }
    }
}
