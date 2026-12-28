package io.github.releasekite.core.internal

import io.github.releasekite.core.UpdateDefaults
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.testing.MockHttpsServer
import io.github.releasekite.core.testing.MockResponse
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R1：统一安全 HTTP 客户端（重定向、逐跳白名单、Range/头注入、镜像 host 提取）。 */
class SafeHttpClientTest {

    private fun client(server: MockHttpsServer) = SafeHttpClient("ReleaseKiteTest/1") { url ->
        URL(server.baseUrl(url.path)).openConnection() as HttpURLConnection
    }

    private suspend fun assertIncompleteRelease(block: suspend () -> Unit) {
        val error = try {
            block()
            null
        } catch (e: UpdateException) {
            e
        }
        assertNotNull("应抛出 UpdateException", error)
        assertEquals(UpdateFailure.IncompleteRelease, error!!.failure)
    }

    @Test
    fun followsRelativeRedirectAndInjectsHeadersOnEveryHop() = runBlocking {
        MockHttpsServer { request ->
            when (request.path) {
                "/start" -> MockResponse(302, "", headers = mapOf("Location" to "/final"))
                "/final" -> MockResponse(200, "ok")
                else -> MockResponse(404, "")
            }
        }.use { server ->
            val connection = client(server).openFollowingRedirects(
                url = URL("https://github.com/start"),
                initialAllowedHosts = setOf("github.com"),
                redirectAllowedHosts = setOf("github.com"),
                rangeHeader = "bytes=10-20",
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                configure = { it.setRequestProperty("Accept", "application/octet-stream") },
            )
            try {
                assertEquals(200, connection.responseCode)
                assertEquals("ok", connection.inputStream.bufferedReader().use { it.readText() })
            } finally {
                connection.disconnect()
            }
            assertEquals(listOf("/start", "/final"), server.requests.map { it.path })
            server.requests.forEach { request ->
                assertEquals("ReleaseKiteTest/1", request.headers["user-agent"])
                assertEquals("bytes=10-20", request.headers["range"])
                assertEquals("application/octet-stream", request.headers["accept"])
            }
        }
    }

    @Test
    fun rejectsNonHttpsAndHostOutsideWhitelistBeforeConnecting() = runBlocking {
        MockHttpsServer { MockResponse(200, "should-not-be-read") }.use { server ->
            val httpClient = client(server)
            assertIncompleteRelease {
                httpClient.openFollowingRedirects(
                    url = URL("http://github.com/start"),
                    initialAllowedHosts = setOf("github.com"),
                    redirectAllowedHosts = setOf("github.com"),
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 5_000,
                )
            }
            assertIncompleteRelease {
                httpClient.openFollowingRedirects(
                    url = URL("https://evil.example/start"),
                    initialAllowedHosts = setOf("github.com"),
                    redirectAllowedHosts = setOf("github.com"),
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 5_000,
                )
            }
            assertTrue("非 https / 非白名单地址不应建连", server.requests.isEmpty())
        }
    }

    @Test
    fun rejectsRedirectToHostOutsideRedirectWhitelist() = runBlocking {
        MockHttpsServer { request ->
            if (request.path == "/start") {
                MockResponse(302, "", headers = mapOf("Location" to "https://evil.example/next"))
            } else {
                MockResponse(200, "unexpected")
            }
        }.use { server ->
            assertIncompleteRelease {
                client(server).openFollowingRedirects(
                    url = URL("https://github.com/start"),
                    initialAllowedHosts = setOf("github.com"),
                    redirectAllowedHosts = setOf("github.com"),
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 5_000,
                )
            }
            assertEquals(listOf("/start"), server.requests.map { it.path })
        }
    }

    @Test
    fun returnsNotModifiedWithoutTreatingItAsRedirect() = runBlocking {
        MockHttpsServer { request ->
            if (request.headers["if-none-match"] == "\"v1\"") {
                MockResponse(304, "")
            } else {
                MockResponse(200, "body", headers = mapOf("ETag" to "\"v1\""))
            }
        }.use { server ->
            val httpClient = client(server)
            val first = httpClient.openFollowingRedirects(
                url = URL("https://github.com/resource"),
                initialAllowedHosts = setOf("github.com"),
                redirectAllowedHosts = setOf("github.com"),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
            )
            assertEquals(200, first.responseCode)
            first.disconnect()

            val second = httpClient.openFollowingRedirects(
                url = URL("https://github.com/resource"),
                initialAllowedHosts = setOf("github.com"),
                redirectAllowedHosts = setOf("github.com"),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                configure = { it.setRequestProperty("If-None-Match", "\"v1\"") },
            )
            try {
                assertEquals(304, second.responseCode)
            } finally {
                second.disconnect()
            }
        }
    }

    @Test
    fun initialRequestHeadersOnlyApplyToFirstHop() = runBlocking {
        MockHttpsServer { request ->
            if (request.path == "/start") {
                MockResponse(302, "", headers = mapOf("Location" to "/final"))
            } else {
                MockResponse(200, "ok")
            }
        }.use { server ->
            val connection = client(server).openFollowingRedirects(
                url = URL("https://github.com/start"),
                initialAllowedHosts = setOf("github.com"),
                redirectAllowedHosts = setOf("github.com"),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                initialRequestHeaders = mapOf("If-None-Match" to "\"v1\""),
                configure = { it.setRequestProperty("Accept", "application/json") },
            )
            try {
                assertEquals(200, connection.responseCode)
            } finally {
                connection.disconnect()
            }
            assertEquals("\"v1\"", server.requests[0].headers["if-none-match"])
            assertNull("ETag 条件头不得跟随重定向发送", server.requests[1].headers["if-none-match"])
            assertEquals("application/json", server.requests[1].headers["accept"])
        }
    }

    @Test
    fun rejectsRedirectLoopAfterMaxRedirects() = runBlocking {
        MockHttpsServer { MockResponse(302, "", headers = mapOf("Location" to "/loop")) }.use { server ->
            assertIncompleteRelease {
                client(server).openFollowingRedirects(
                    url = URL("https://github.com/loop"),
                    initialAllowedHosts = setOf("github.com"),
                    redirectAllowedHosts = setOf("github.com"),
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 5_000,
                )
            }
            assertEquals(UpdateDefaults.MAX_REDIRECTS + 1, server.requests.size)
        }
    }

    @Test
    fun initialValidatorOnlyAppliesToFirstHop() = runBlocking {
        val validated = mutableListOf<String>()
        MockHttpsServer { request ->
            if (request.path == "/start") {
                MockResponse(302, "", headers = mapOf("Location" to "/final"))
            } else {
                MockResponse(200, "ok")
            }
        }.use { server ->
            val connection = client(server).openFollowingRedirects(
                url = URL("https://github.com/start"),
                initialAllowedHosts = setOf("github.com"),
                redirectAllowedHosts = setOf("github.com"),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 5_000,
                initialValidator = { validated += it.path },
            )
            try {
                assertEquals(200, connection.responseCode)
            } finally {
                connection.disconnect()
            }
        }
        assertEquals(listOf("/start"), validated)
    }

    @Test
    fun mirrorHostsExtractsNormalizedHostsAndIgnoresInvalid() {
        val client = SafeHttpClient("UA") { throw UnsupportedOperationException() }
        assertEquals(
            setOf("mirror.example", "cdn.example"),
            client.mirrorHosts(
                listOf("https://Mirror.Example/gh/", "https://cdn.example/prefix/", "not-a-url"),
            ),
        )
        assertEquals("github.com", client.hostOf("https://GitHub.com/a"))
        assertEquals(null, client.hostOf("not-a-url"))
    }
}
