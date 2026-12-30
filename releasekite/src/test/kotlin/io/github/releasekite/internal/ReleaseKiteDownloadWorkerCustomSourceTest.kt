package io.github.releasekite.internal

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.releasekite.core.DownloadNetworkPolicy
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * 0.9.0 Worker 预检回归：计量网络策略与自定义下载 host 白名单在真实 Worker 路径中生效。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseKiteDownloadWorkerCustomSourceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Shadows.shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            versionName = "1.0.0"
            versionCode = 1
        }
        setActiveNetwork(unmetered = false)
    }

    private fun setActiveNetwork(unmetered: Boolean) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val shadow = Shadows.shadowOf(manager)
        shadow.setDefaultNetworkActive(true)
        val network = requireNotNull(manager.activeNetwork) { "Robolectric active network missing" }
        val capabilities = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(capabilities).apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (unmetered) {
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } else {
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }
        shadow.setNetworkCapabilities(network, capabilities)
    }

    private fun request(
        policy: DownloadNetworkPolicy,
        allowlist: Set<String> = setOf("127.0.0.1"),
    ) = DownloadRequest(
        info = UpdateInfo(
            versionName = "2.0.0",
            tagName = "v2.0.0",
            title = "Custom source update",
            notes = "",
            publishedAt = null,
            htmlUrl = "https://files.example.com/releases/v2.0.0",
            apkUrl = "https://127.0.0.1:1/custom/app.apk",
            apkSizeBytes = 1L,
            sha256 = "a".repeat(64),
            sha256Url = null,
        ),
        repository = "releasekite/ReleaseKite",
        filePrefix = "releasekite",
        userAgent = "test",
        mirrors = emptyList(),
        requireChecksum = true,
        timeoutMs = 2_000L,
        segments = 1,
        networkPolicy = policy,
        downloadHostAllowlist = allowlist,
    )

    @Test
    fun meteredNetworkPolicyBlocksBeforeDownload() = runBlocking {
        val worker = TestListenableWorkerBuilder<ReleaseKiteDownloadWorker>(context)
            .setInputData(UpdateDownloadContract.inputData(request(DownloadNetworkPolicy.UNMETERED_ONLY)))
            .build()

        val result = worker.doWork()

        assertEquals(
            UpdateDownloadContract.encodeUpdateFailure(UpdateFailure.Network),
            result.outputData.getString(UpdateDownloadContract.OUT_FAILURE),
        )
        assertTrue(
            "Worker 必须输出网络策略拦截标记",
            result.outputData.getBoolean(UpdateDownloadContract.OUT_NETWORK_POLICY_BLOCKED, false),
        )
    }

    @Test
    fun customHostAllowlistIsForwardedToWorkerDownloader() = runBlocking {
        setActiveNetwork(unmetered = true)
        val worker = TestListenableWorkerBuilder<ReleaseKiteDownloadWorker>(context)
            .setInputData(UpdateDownloadContract.inputData(request(DownloadNetworkPolicy.ANY)))
            .build()

        val result = worker.doWork()

        // 若 Worker 未把 downloadHostAllowlist 传给下载器，127.0.0.1 会在 host/path 校验阶段
        // 直接得到 IncompleteRelease；正确接线应放行并进入连接尝试，最终为 Network/Timeout。
        val failure = UpdateDownloadContract.decodeUpdateFailure(
            result.outputData.getString(UpdateDownloadContract.OUT_FAILURE),
        )
        assertTrue("应进入实际连接尝试并返回 Network/Timeout：$failure", failure is UpdateFailure.Network || failure is UpdateFailure.Timeout)
        assertFalse(result.outputData.getBoolean(UpdateDownloadContract.OUT_NETWORK_POLICY_BLOCKED, false))
    }

    @Test
    fun missingNetworkStatePermissionLogsWarningAndFallsBackConservatively() {
        val throwingContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.CONNECTIVITY_SERVICE) {
                    throw SecurityException("missing ACCESS_NETWORK_STATE")
                }
                return super.getSystemService(name)
            }
        }
        val logs = mutableListOf<String>()

        val status = networkStatus(throwingContext) { message, _ -> logs += message }

        assertTrue("权限读取失败时仍应允许联网尝试，最终由真实请求返回 Network", status.hasInternet)
        assertFalse("无法判断计量网络时应保守按计量网络处理", status.isUnmetered)
        assertTrue(
            "缺少 ACCESS_NETWORK_STATE 必须输出提示日志：$logs",
            logs.any { it.contains("ACCESS_NETWORK_STATE") },
        )
    }
}
