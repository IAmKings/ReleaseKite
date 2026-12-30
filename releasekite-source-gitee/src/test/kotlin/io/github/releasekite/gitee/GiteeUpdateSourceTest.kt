package io.github.releasekite.gitee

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

class GiteeUpdateSourceTest {

    private val config = ReleaseKiteConfig(repository = "owner/repo")

    private fun failureOf(result: Result<*>): UpdateFailure {
        val error = result.exceptionOrNull()
        assertTrue("应返回 UpdateException，实际：$error", error is UpdateException)
        return (error as UpdateException).failure
    }

    private fun releaseJson(
        id: Long = 101,
        tag: String = "v1.2.3",
        prerelease: Boolean = false,
        draft: Boolean = false,
        name: String = "Gitee $tag",
        body: String = "## Notes\n- fix",
        createdAt: String = "2026-12-30T00:00:00Z",
        assets: String = """[{"name":"$tag.zip","browser_download_url":"https://gitee.com/owner/repo/archive/refs/tags/$tag.zip"}]""",
    ): String = """
        {
          "id": $id,
          "tag_name": "$tag",
          "target_commitish": "main",
          "name": "$name",
          "body": "$body",
          "prerelease": $prerelease,
          "draft": $draft,
          "created_at": "$createdAt",
          "assets": $assets
        }
    """.trimIndent()

    private fun attachmentJson(
        name: String,
        url: String,
        size: Long = 123L,
        digest: String? = null,
    ): String {
        val digestField = digest?.let { ""","digest":"$it"""" } ?: ""
        return """{"id":1,"name":"$name","size":$size,"browser_download_url":"$url"$digestField}"""
    }

    private fun attachmentsJson(vararg attachments: String): String = attachments.joinToString(",", "[", "]")

    private fun apiPath(suffix: String): String = "/api/v5/repos/owner/repo$suffix"

    @Test
    fun stableFetchesLatestAttachmentsMetadataAndUsesTokenQuery() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "$baseUrl/attachments/app-1.2.3.apk"),
                        attachmentJson(
                            "app-1.2.3.apk.sha256",
                            "$baseUrl/attachments/app-1.2.3.apk.sha256",
                            size = 64,
                        ),
                        attachmentJson(
                            "app-1.2.3-update.json",
                            "$baseUrl/attachments/update.json",
                            size = 50,
                        ),
                    ),
                )
                "/attachments/update.json" ->
                    MockResponse(200, """{"schema":1,"rolloutPercent":25,"minSupportedVersion":"1.0.0"}""")
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            latestJson = releaseJson()
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config,
                tokenProvider = { "secret-token" },
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals("1.2.3", info.versionName)
            assertEquals("v1.2.3", info.tagName)
            assertEquals("Gitee v1.2.3", info.title)
            assertTrue("markdown 应纯文本化：${info.notes}", info.notes.contains("Notes"))
            assertEquals("2026-12-30T00:00:00Z", info.publishedAt)
            assertEquals("$baseUrl/owner/repo/releases/tag/v1.2.3", info.htmlUrl)
            assertEquals("$baseUrl/attachments/app-1.2.3.apk", info.apkUrl)
            assertEquals(123L, info.apkSizeBytes)
            assertNull("Gitee v5 无 digest 时使用 .sha256 回退", info.sha256)
            assertEquals("$baseUrl/attachments/app-1.2.3.apk.sha256", info.sha256Url)
            assertEquals("$baseUrl/attachments/update.json", info.metaUrl)
            assertEquals(UpdateChannel.STABLE, info.channel)
            assertEquals(25, info.rolloutPercent)
            assertEquals("1.0.0", info.minSupportedVersion)

            val latestRequest = server.requests.first { it.path.startsWith(apiPath("/releases/latest")) }
            assertTrue("token 必须在 API query 中：${latestRequest.path}", latestRequest.path.contains("access_token=secret-token"))
            val attachmentsRequest = server.requests.first { it.path.startsWith(apiPath("/releases/101/attach_files")) }
            assertTrue(attachmentsRequest.path.contains("access_token=secret-token"))
            assertTrue(attachmentsRequest.path.contains("per_page=100"))
            val metadataRequest = server.requests.first { it.path.startsWith("/attachments/update.json") }
            assertTrue("同 host metadata 也应携带 token query", metadataRequest.path.contains("access_token=secret-token"))
            assertTrue("token 不得写入 UpdateInfo URL", !info.apkUrl.contains("access_token") && !info.htmlUrl.contains("access_token"))
        }
    }

    @Test
    fun stableLatestPrereleaseFallsBackToHighestStableInList() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases") -> MockResponse(200, listJson)
                apiPath("/releases/202/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-2.0.0.apk", "$baseUrl/attachments/app-2.0.0.apk"),
                        attachmentJson("app-2.0.0.apk.sha256", "$baseUrl/attachments/app-2.0.0.apk.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            latestJson = releaseJson(id = 103, tag = "v3.0.0-beta.1", prerelease = true)
            listJson = """
                [
                  ${releaseJson(id = 103, tag = "v3.0.0-beta.1", prerelease = true)},
                  ${releaseJson(id = 202, tag = "v2.0.0")},
                  ${releaseJson(id = 201, tag = "v1.9.0")}
                ]
            """.trimIndent()
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
                perPage = 5,
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals("2.0.0", info.versionName)
            assertEquals(UpdateChannel.STABLE, info.channel)
            val listRequest = server.requests.first { it.path.startsWith(apiPath("/releases?")) }
            assertTrue(
                "列表应显式 desc/perPage/limit 参数：${listRequest.path}",
                listRequest.path.contains("direction=desc") &&
                    listRequest.path.contains("per_page=5") &&
                    listRequest.path.contains("page=1"),
            )
            assertTrue(
                "latest 为 prerelease 时不应请求其附件",
                server.requests.none { it.path.startsWith(apiPath("/releases/103/attach_files")) },
            )
            assertTrue("必须请求回退 stable 版本的附件", server.requests.any { it.path.startsWith(apiPath("/releases/202/attach_files")) })
        }
    }

    @Test
    fun betaPicksHighestSemverIncludingPrereleaseAndReturnsBetaChannel() = runBlocking {
        var baseUrl = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases") -> MockResponse(200, listJson)
                apiPath("/releases/301/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-2.0.0-beta.1.apk", "$baseUrl/attachments/app-beta.apk"),
                        attachmentJson("app-2.0.0-beta.1.apk.sha256", "$baseUrl/attachments/app-beta.apk.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            listJson = """
                [
                  ${releaseJson(id = 302, tag = "v1.5.0")},
                  ${releaseJson(id = 301, tag = "v2.0.0-beta.1", prerelease = true)},
                  ${releaseJson(id = 303, tag = "not-a-version")}
                ]
            """.trimIndent()
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
                perPage = 7,
            )

            val info = source.fetchLatest(UpdateChannel.BETA).getOrThrow()

            assertEquals("2.0.0-beta.1", info.versionName)
            assertEquals(UpdateChannel.BETA, info.channel)
            val listRequest = server.requests.first { it.path.startsWith(apiPath("/releases?")) }
            assertTrue(listRequest.path.contains("direction=desc") && listRequest.path.contains("per_page=7"))
        }
    }

    @Test
    fun betaListWithHighestStableReturnsStableChannel() = runBlocking {
        var baseUrl = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases") -> MockResponse(200, listJson)
                apiPath("/releases/401/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-2.0.0.apk", "$baseUrl/attachments/app.apk"),
                        attachmentJson("app-2.0.0.apk.sha256", "$baseUrl/attachments/app.apk.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            listJson = """
                [
                  ${releaseJson(id = 402, tag = "v1.5.0-beta.1", prerelease = true)},
                  ${releaseJson(id = 401, tag = "v2.0.0")}
                ]
            """.trimIndent()
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )

            val info = source.fetchLatest(UpdateChannel.BETA).getOrThrow()

            assertEquals("2.0.0", info.versionName)
            assertEquals(UpdateChannel.STABLE, info.channel)
        }
    }

    @Test
    fun stableWithPrereleaseLatestAndNoStableInListFailsNoRelease() = runBlocking {
        var latestJson = ""
        var listJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases") -> MockResponse(200, listJson)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson(tag = "v2.0.0-beta.1", prerelease = true)
            listJson = "[${releaseJson(tag = "v2.0.0-beta.1", prerelease = true)}]"
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.NoRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
        }
    }

    @Test
    fun betaEmptyOrOnlyInvalidTagsMapsNoReleaseAndParse() = runBlocking {
        var body = "[]"
        MockHttpsServer { MockResponse(200, body) }.use { server ->
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.NoRelease, failureOf(source.fetchLatest(UpdateChannel.BETA)))
            body = "[${releaseJson(id = 1, tag = "not-a-version")}]"
            assertEquals(UpdateFailure.Parse, failureOf(source.fetchLatest(UpdateChannel.BETA)))
        }
    }

    @Test
    fun latestStableMissingOrMultipleApkFailsIncompleteRelease() = runBlocking {
        var latestJson = releaseJson()
        var attachmentsBody = "[]"
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(200, attachmentsBody)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val baseUrl = server.baseUrl("")
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.IncompleteRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))

            attachmentsBody = attachmentsJson(
                attachmentJson("a.apk", "$baseUrl/a.apk"),
                attachmentJson("a.apk.sha256", "$baseUrl/a.apk.sha256"),
                attachmentJson("b.apk", "$baseUrl/b.apk"),
                attachmentJson("b.apk.sha256", "$baseUrl/b.apk.sha256"),
            )
            assertEquals(UpdateFailure.IncompleteRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
        }
    }

    @Test
    fun missingChecksumFailsNoChecksumAndDigestIsPreferred() = runBlocking {
        var latestJson = releaseJson()
        var attachmentsBody = attachmentsJson(
            attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
        )
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(200, attachmentsBody)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val baseUrl = server.baseUrl("")
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.NoChecksum, failureOf(source.fetchLatest(UpdateChannel.STABLE)))

            attachmentsBody = attachmentsJson(
                attachmentJson(
                    "app-1.2.3.apk",
                    "$baseUrl/app.apk",
                    digest = "sha256:${"b".repeat(64)}",
                ),
            )
            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
            assertEquals("b".repeat(64), info.sha256)
        }
    }

    @Test
    fun metadataFailureFallsBackToDefaults() = runBlocking {
        var latestJson = ""
        var metadataUrl = ""
        val metaRequests = AtomicInteger(0)
        val metadataResponses = listOf(MockResponse(404, "{}"), MockResponse(200, "not-json"))
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "$metadataUrl/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "$metadataUrl/app.sha256"),
                        attachmentJson("app-1.2.3-update.json", "$metadataUrl/update.json"),
                    ),
                )
                "/update.json" -> metadataResponses[metaRequests.getAndIncrement().coerceAtMost(metadataResponses.lastIndex)]
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val baseUrl = server.baseUrl("")
            metadataUrl = baseUrl
            latestJson = releaseJson()
            val source = GiteeUpdateSource(baseUrl = baseUrl, config = config)
            repeat(2) {
                val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
                assertEquals(100, info.rolloutPercent)
                assertNull(info.minSupportedVersion)
            }
            assertEquals(2, metaRequests.get())
        }
    }

    @Test
    fun metadataOutsideAllowlistSkipsRequest() = runBlocking {
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "https://127.0.0.1:1/app.sha256"),
                        attachmentJson("app-1.2.3-update.json", "https://evil.example/update.json"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson()
            val source = GiteeUpdateSource(baseUrl = server.baseUrl(""), config = config)
            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
            assertEquals(100, info.rolloutPercent)
            assertNull(info.minSupportedVersion)
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun tokenProviderExceptionBlankAndAbsentAreTreatedAsNoToken() = runBlocking {
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "https://127.0.0.1:1/app.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson()
            val providers = listOf<(() -> String?)?>(
                { error("token store unavailable") },
                { "   " },
                null,
            )
            for (provider in providers) {
                val source = GiteeUpdateSource(
                    baseUrl = server.baseUrl(""),
                    config = config.copy(metadataAssetSuffix = null),
                    tokenProvider = provider,
                )
                source.fetchLatest(UpdateChannel.STABLE).getOrThrow()
            }
            assertTrue(
                "异常/空白/未提供 token 均不得发送 access_token",
                server.requests.all { !it.path.contains("access_token") },
            )
        }
    }

    @Test
    fun httpErrorsMapStatusCodeAndRateLimit() = runBlocking {
        val cases = listOf(
            Triple("403", 403, emptyMap<String, String>()),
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
                val source = GiteeUpdateSource(
                    baseUrl = "$root/$prefix",
                    config = config.copy(metadataAssetSuffix = null),
                )
                val expected = UpdateFailure.Http(status, status == 403 || status == 429)
                assertEquals(expected, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
            }
        }
    }

    @Test
    fun invalidJsonAndAttachmentJsonFailsParse() = runBlocking {
        var latestBody = "not-json"
        var attachmentsBody = "[]"
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestBody)
                apiPath("/releases/101/attach_files") -> MockResponse(200, attachmentsBody)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.Parse, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
            latestBody = releaseJson()
            attachmentsBody = "not-json"
            assertEquals(UpdateFailure.Parse, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
        }
    }

    @Test
    fun redirectToHostOutsideAllowlistFailsIncompleteRelease() = runBlocking {
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to "https://evil.example/release"),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            assertEquals(UpdateFailure.IncompleteRelease, failureOf(source.fetchLatest(UpdateChannel.STABLE)))
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun cancellationDuringSlowLatestBodyDisconnectsPromptly() = runBlocking {
        var body = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(
                    200,
                    body.repeat(2),
                    chunkSize = 1,
                    chunkDelayMs = 50L,
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            body = releaseJson()
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            val deferred = async(Dispatchers.Default) { source.fetchLatest(UpdateChannel.STABLE) }
            withTimeout(5_000L) { while (server.requests.isEmpty()) delay(10L) }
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
    fun cancellationDuringSlowLatestHeadersDisconnectsPromptly() = runBlocking {
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, "{}", headerDelayMs = 5_000L)
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
            )
            val deferred = async(Dispatchers.Default) { source.fetchLatest(UpdateChannel.STABLE) }
            withTimeout(5_000L) { while (server.requests.isEmpty()) delay(10L) }
            val cancelAt = System.nanoTime()
            deferred.cancel()
            withTimeout(2_000L) { deferred.join() }
            val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000
            assertTrue(deferred.isCancelled)
            assertTrue("取消等待响应头应迅速断连，实际 ${elapsedMs}ms", elapsedMs < 1_500)
        }
    }

    @Test
    fun accessTokenIsUrlEncodedInQuery() = runBlocking {
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "https://127.0.0.1:1/app.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson()
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
                tokenProvider = { "a b&c" },
            )

            source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            val latestRequest = server.requests.first { it.path.startsWith(apiPath("/releases/latest")) }
            assertTrue(
                "token 必须 URL 编码：${latestRequest.path}",
                latestRequest.path.contains("access_token=a+b%26c"),
            )
        }
    }

    @Test
    fun sameHostRedirectDoesNotForwardAccessTokenQuery() = runBlocking {
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(
                    302,
                    "",
                    headers = mapOf("Location" to apiPath("/releases/latest-moved")),
                )
                apiPath("/releases/latest-moved") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "https://127.0.0.1:1/app.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson()
            val source = GiteeUpdateSource(
                baseUrl = server.baseUrl(""),
                config = config.copy(metadataAssetSuffix = null),
                tokenProvider = { "secret-token" },
            )

            source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            val initial = server.requests.first { it.path.startsWith(apiPath("/releases/latest")) }
            val redirected = server.requests.first { it.path.startsWith(apiPath("/releases/latest-moved")) }
            assertTrue(initial.path.contains("access_token=secret-token"))
            assertTrue("重定向目标不得携带 access_token：${redirected.path}", !redirected.path.contains("access_token"))
        }
    }

    @Test
    fun metadataOnAllowedExternalHostOmitsToken() = runBlocking {
        var baseUrl = ""
        var latestJson = ""
        MockHttpsServer { request ->
            val port = baseUrl.substringAfterLast(':')
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "$baseUrl/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "$baseUrl/app.sha256"),
                        attachmentJson("app-1.2.3-update.json", "https://localhost:$port/update.json"),
                    ),
                )
                "/update.json" -> MockResponse(
                    200,
                    """{"schema":1,"rolloutPercent":40,"minSupportedVersion":"1.0.0"}""",
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            baseUrl = server.baseUrl("")
            latestJson = releaseJson()
            val source = GiteeUpdateSource(
                baseUrl = baseUrl,
                config = config.copy(downloadHostAllowlist = setOf("localhost")),
                tokenProvider = { "secret-token" },
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals(40, info.rolloutPercent)
            val apiRequest = server.requests.first { it.path.startsWith(apiPath("/releases/latest")) }
            val metadataRequest = server.requests.first { it.path.startsWith("/update.json") }
            assertTrue(apiRequest.path.contains("access_token=secret-token"))
            assertTrue(
                "非 base-host metadata 不得携带 access_token：${metadataRequest.path}",
                !metadataRequest.path.contains("access_token"),
            )
        }
    }

    @Test
    fun baseUrlEndingWithApiV5IsNormalized() = runBlocking {
        var latestJson = ""
        MockHttpsServer { request ->
            when (request.path.substringBefore('?')) {
                apiPath("/releases/latest") -> MockResponse(200, latestJson)
                apiPath("/releases/101/attach_files") -> MockResponse(
                    200,
                    attachmentsJson(
                        attachmentJson("app-1.2.3.apk", "https://127.0.0.1:1/app.apk"),
                        attachmentJson("app-1.2.3.apk.sha256", "https://127.0.0.1:1/app.sha256"),
                    ),
                )
                else -> MockResponse(404, "{}")
            }
        }.use { server ->
            latestJson = releaseJson()
            val root = server.baseUrl("")
            val source = GiteeUpdateSource(
                baseUrl = "$root/api/v5",
                config = config.copy(metadataAssetSuffix = null),
            )

            val info = source.fetchLatest(UpdateChannel.STABLE).getOrThrow()

            assertEquals("1.2.3", info.versionName)
            assertEquals("$root/owner/repo/releases/tag/v1.2.3", info.htmlUrl)
            assertTrue(server.requests.all { !it.path.startsWith("/api/v5/api/v5") })
        }
    }

    @Test
    fun invalidConfigurationIsRejected() {
        val invalidBases = listOf("http://gitee.com", "https://gitee.com?x=1", "https://gitee.com#frag")
        for (base in invalidBases) {
            try {
                GiteeUpdateSource(base, config)
                throw AssertionError("应拒绝非法 baseUrl：$base")
            } catch (_: IllegalArgumentException) {
            }
        }
        for (perPage in listOf(0, 101)) {
            try {
                GiteeUpdateSource("https://gitee.com", config, perPage = perPage)
                throw AssertionError("应拒绝非法 perPage：$perPage")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
