package io.github.releasekite.sample

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import io.github.releasekite.core.DownloadNetworkPolicy
import io.github.releasekite.core.DownloadRequest
import io.github.releasekite.core.DownloadWorkState
import io.github.releasekite.core.HttpUpdateDownloader
import io.github.releasekite.core.ReleaseKiteConfig
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateDownloadScheduler
import io.github.releasekite.core.UpdateException
import io.github.releasekite.core.UpdateFailure
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.isNewerVersion
import io.github.releasekite.internal.AndroidUpdateEnvironment
import io.github.releasekite.internal.AndroidUpdateNotifier
import io.github.releasekite.internal.ReleaseKitePaths
import io.github.releasekite.internal.SharedPrefsUpdateStore
import io.github.releasekite.internal.UpdateDownloadContract
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * 参考实现（可编译骨架）：0.9.0 私有/鉴权更新源的自定义调度器 + Worker。
 *
 * 用法（宿主 App）：
 * ```
 * ReleaseKite.initialize(
 *     context = this,
 *     config = ReleaseKiteConfig(
 *         repository = "your-name/your-app",
 *         downloadHostAllowlist = setOf("files.example.com"),
 *     ),
 *     updateSource = myAuthenticatedJsonSource,
 *     downloadScheduler = CustomSourceDownloadScheduler(this),
 * )
 * ```
 * 生产使用前请按宿主需要补全前台服务/进度通知/重试与凭据刷新；token 不应写入
 * DownloadRequest、WorkManager InputData 或日志。内置 ReleaseKiteDownloadWorker 可作为完整参考。
 */
class CustomSourceDownloadScheduler(context: Context) : UpdateDownloadScheduler {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    override suspend fun enqueue(request: DownloadRequest, onRequestId: (String) -> Unit) {
        val work = OneTimeWorkRequestBuilder<CustomSourceDownloadWorker>()
            .setInputData(UpdateDownloadContract.inputData(request))
            .addTag(TAG)
            .build()
        val workId = work.id.toString()
        onRequestId(workId)
        mutex.withLock {
            prefs.edit()
                .putString(KEY_WORK_ID, workId)
                .putString(KEY_TARGET, encodeInfo(request.info))
                .commit()
            workManager.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, work).await()
        }
    }

    override fun observe(): Flow<DownloadWorkState> =
        workManager.getWorkInfosForUniqueWorkFlow(UNIQUE_WORK).map { infos ->
            val boundId = prefs.getString(KEY_WORK_ID, null)
            val work = infos.firstOrNull { it.id.toString() == boundId } ?: infos.firstOrNull()
                ?: return@map DownloadWorkState()
            val target = decodeInfo(prefs.getString(KEY_TARGET, null))
            work.toState(target)
        }

    override fun cancel(workId: String?) {
        if (workId == null) {
            workManager.cancelUniqueWork(UNIQUE_WORK)
        } else {
            runCatching { workManager.cancelWorkById(UUID.fromString(workId)) }
                .onFailure { workManager.cancelUniqueWork(UNIQUE_WORK) }
        }
    }

    private fun WorkInfo.toState(target: UpdateInfo?): DownloadWorkState = when (state) {
        WorkInfo.State.RUNNING -> DownloadWorkState(
            workId = id.toString(),
            status = DownloadWorkState.Status.RUNNING,
            downloadedBytes = progress.getLong(UpdateDownloadContract.KEY_DOWNLOADED, 0L),
            totalBytes = progress.getLong(UpdateDownloadContract.KEY_TOTAL, -1L),
            bytesPerSecond = progress.getLong(UpdateDownloadContract.KEY_BYTES_PER_SECOND, 0L),
            etaSeconds = progress.getLong(UpdateDownloadContract.KEY_ETA_SECONDS, -1L),
            info = target,
        )
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> DownloadWorkState(
            workId = id.toString(),
            status = DownloadWorkState.Status.WAITING,
            info = target,
        )
        WorkInfo.State.SUCCEEDED -> DownloadWorkState(
            workId = id.toString(),
            status = DownloadWorkState.Status.SUCCEEDED,
            apkPath = outputData.getString(UpdateDownloadContract.OUT_APK_PATH),
            info = target,
        )
        WorkInfo.State.FAILED -> DownloadWorkState(
            workId = id.toString(),
            status = DownloadWorkState.Status.FAILED,
            failure = UpdateDownloadContract.decodeUpdateFailure(
                outputData.getString(UpdateDownloadContract.OUT_FAILURE),
            ),
            info = target,
            networkPolicyBlocked = outputData.getBoolean(
                UpdateDownloadContract.OUT_NETWORK_POLICY_BLOCKED,
                false,
            ),
        )
        WorkInfo.State.CANCELLED -> DownloadWorkState(
            workId = id.toString(),
            status = DownloadWorkState.Status.CANCELLED,
            failure = UpdateFailure.Cancelled,
            info = target,
        )
    }

    private companion object {
        const val PREFS_NAME = "releasekite_custom_source_example"
        const val UNIQUE_WORK = "releasekite-custom-example-download"
        const val TAG = "releasekite-custom-example"
        const val KEY_WORK_ID = "work_id"
        const val KEY_TARGET = "target"
    }
}

/** 示例凭据源：生产代码应从安全存储/刷新逻辑读取，不要写入持久化任务配置或日志。 */
object ExampleCredentialStore {
    @Volatile
    var token: String = ""
}

class CustomSourceDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val request = UpdateDownloadContract.parseRequest(inputData)
            ?: return Result.failure(failureData(UpdateFailure.Parse))
        if (request.info.apkUrl.isBlank()) {
            return Result.failure(failureData(UpdateFailure.IncompleteRelease))
        }
        val environment = AndroidUpdateEnvironment(applicationContext)
        if (!isNewerVersion(request.info.versionName, environment.currentVersionName)) {
            return Result.success()
        }
        val network = networkStatus(applicationContext)
        if (!network.hasInternet) {
            return Result.failure(failureData(UpdateFailure.Network))
        }
        if (request.networkPolicy == DownloadNetworkPolicy.UNMETERED_ONLY && !network.isUnmetered) {
            return Result.failure(failureData(UpdateFailure.Network, networkPolicyBlocked = true))
        }

        val store = SharedPrefsUpdateStore(applicationContext)
        val notifier = AndroidUpdateNotifier(applicationContext)
        val downloader = HttpUpdateDownloader(
            config = ReleaseKiteConfig(
                repository = request.repository,
                downloadMirrors = emptyList(),
                requireChecksum = request.requireChecksum,
                userAgent = request.userAgent,
                downloadSegments = request.segments,
                adaptiveSegmentsUnmeteredOnly = request.adaptiveSegmentsUnmeteredOnly,
                downloadMaxBytesPerSecond = request.maxBytesPerSecond,
                downloadNetworkPolicy = request.networkPolicy,
                downloadHostAllowlist = request.downloadHostAllowlist,
            ),
            allowedDownloadHosts = request.downloadHostAllowlist,
            requestHeadersProvider = { url ->
                if (url.host.equals("files.example.com", ignoreCase = true)) {
                    mapOf("Authorization" to "Bearer ${ExampleCredentialStore.token}")
                } else {
                    emptyMap()
                }
            },
        )
        return try {
            val download = suspend {
                downloader.download(
                    info = request.info,
                    targetDir = ReleaseKitePaths.updatesDir(applicationContext),
                    filePrefix = request.filePrefix,
                    routeHealth = store.routeHealth(),
                    onRouteResult = {},
                    onProgress = { _, _ -> },
                )
            }
            val file = if (request.timeoutMs > 0L) {
                withTimeout(request.timeoutMs) { download() }
            } else {
                download()
            }
            store.downloadedVersion = request.info.versionName
            store.downloadedApkPath = file.absolutePath
            if (!environment.isAppForeground) notifier.notifyDownloadComplete(request.info)
            Result.success(workDataOf(UpdateDownloadContract.OUT_APK_PATH to file.absolutePath))
        } catch (e: TimeoutCancellationException) {
            Result.failure(failureData(UpdateFailure.Timeout))
        } catch (e: UpdateException) {
            Result.failure(failureData(e.failure))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(failureData(UpdateFailure.Network))
        }
    }

    private fun failureData(failure: UpdateFailure, networkPolicyBlocked: Boolean = false) = workDataOf(
        UpdateDownloadContract.OUT_FAILURE to UpdateDownloadContract.encodeUpdateFailure(failure),
        UpdateDownloadContract.OUT_NETWORK_POLICY_BLOCKED to networkPolicyBlocked,
    )

    private data class NetworkStatus(
        val hasInternet: Boolean,
        val isUnmetered: Boolean,
    )

    private fun networkStatus(context: Context): NetworkStatus {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return NetworkStatus(hasInternet = true, isUnmetered = true)
        val network = manager.activeNetwork ?: return NetworkStatus(hasInternet = false, isUnmetered = false)
        val capabilities = manager.getNetworkCapabilities(network)
            ?: return NetworkStatus(hasInternet = false, isUnmetered = false)
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isUnmetered = hasInternet &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return NetworkStatus(hasInternet, isUnmetered)
    }
}

private fun encodeInfo(info: UpdateInfo): String = JSONObject().apply {
    put("versionName", info.versionName)
    put("tagName", info.tagName)
    put("title", info.title)
    put("notes", info.notes)
    put("publishedAt", info.publishedAt ?: JSONObject.NULL)
    put("htmlUrl", info.htmlUrl)
    put("apkUrl", info.apkUrl)
    put("apkSizeBytes", info.apkSizeBytes)
    put("sha256", info.sha256 ?: JSONObject.NULL)
    put("sha256Url", info.sha256Url ?: JSONObject.NULL)
    put("channel", info.channel.name)
    put("rolloutPercent", info.rolloutPercent)
    put("minSupportedVersion", info.minSupportedVersion ?: JSONObject.NULL)
    put("metaUrl", info.metaUrl ?: JSONObject.NULL)
}.toString()

private fun decodeInfo(raw: String?): UpdateInfo? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val json = JSONObject(raw)
        fun nullable(key: String): String? =
            if (!json.has(key) || json.isNull(key)) null else json.optString(key)
        UpdateInfo(
            versionName = json.getString("versionName"),
            tagName = json.optString("tagName"),
            title = json.optString("title"),
            notes = json.optString("notes"),
            publishedAt = nullable("publishedAt"),
            htmlUrl = json.optString("htmlUrl"),
            apkUrl = json.optString("apkUrl"),
            apkSizeBytes = json.optLong("apkSizeBytes", 0L),
            sha256 = nullable("sha256"),
            sha256Url = nullable("sha256Url"),
            channel = runCatching { UpdateChannel.valueOf(json.optString("channel")) }
                .getOrDefault(UpdateChannel.STABLE),
            rolloutPercent = json.optInt("rolloutPercent", 100).coerceIn(0, 100),
            minSupportedVersion = nullable("minSupportedVersion"),
            metaUrl = nullable("metaUrl"),
        )
    }.getOrNull()
}
