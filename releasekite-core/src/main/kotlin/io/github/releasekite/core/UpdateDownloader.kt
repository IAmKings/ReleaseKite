package io.github.releasekite.core

import io.github.releasekite.core.internal.GITHUB_HOSTS
import io.github.releasekite.core.internal.SafeHttpClient
import io.github.releasekite.core.internal.contentRangeStart
import io.github.releasekite.core.internal.downloadFileVersion
import io.github.releasekite.core.internal.readLimited
import io.github.releasekite.core.internal.responseCodeCancellable
import io.github.releasekite.core.internal.withDisconnectOnCancel
import io.github.releasekite.core.internal.sanitizeFilePrefix
import io.github.releasekite.core.internal.sha256Hex
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * APK 下载抽象（manager 单测可注入 fake）。
 *
 * 移植自 ZhiBox `UpdateDownloader.kt` 的 `UpdateDownloader` 接口；相对源多一个
 * [filePrefix] 参数（文件名前缀泛化，不再硬编码 `zhibox-`）。
 */
interface UpdateDownloader {
    /**
     * 下载并校验 SHA-256，成功返回最终 APK 文件；失败抛 [UpdateException]。
     * 直连 GitHub 资产失败（网络/超时）时会按镜像前缀依次回退。
     */
    suspend fun download(
        info: UpdateInfo,
        targetDir: File,
        filePrefix: String,
        routeHealth: Map<String, RouteHealth> = emptyMap(),
        onRouteResult: (RouteHealth) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File
}

/**
 * GitHub Release APK 下载器（逐段移植 ZhiBox `HttpUpdateDownloader`）。
 *
 * 安全/稳定性约束（APP_UPDATE_SPEC §4，全部保留）；host 白名单与
 * [`io.github.releasekite.core.internal.GITHUB_HOSTS`] 单一来源（深审 P2 去重，避免两处漂移）：
 * - 只允许 HTTPS；直连地址必须是本仓库 release 资产路径；
 * - 手动跟随重定向，**每一跳**都做 host 白名单校验；
 * - 直连 CDN 不可用时按配置的下载镜像前缀回退；完整性由 SHA-256 + 安装前校验共同保证；
 * - Range 续传要求 206 + Content-Range 起点一致，否则丢弃半包重下（回归提交 ac810ad）；
 * - 下载完整文件后流式 SHA-256 校验；失败删除 `.part`；
 * - 磁盘空间预检 + 原子 rename；
 * - 只有所有线路都明确 404/410 才判定 `ReleaseUnavailable`（混合网络错误时保留缓存，
 *   避免误清强制/灰度状态，回归提交 0ea927d）。
 *
 * 相对源的泛化点：
 * - 文件名 `"$filePrefix-<versionName>.apk"`（前缀与版本号都做非法字符清洗）；
 * - `expectedSha` 可为 null（`requireChecksum=false` 且无校验值）→ 跳过 SHA，仅做大小/安装校验；
 * - 仓库路径改为 `config.repository` 拆分，不再依赖 `UpdateConfig.repoOwner/repoName`。
 */
class HttpUpdateDownloader(
    private val config: ReleaseKiteConfig,
    private val userAgent: String = config.userAgent,
    private val openConnection: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    private val freeBytes: (File) -> Long = { dir -> dir.usableSpace },
    private val mirrorPrefixes: List<String> = config.downloadMirrors,
    /** 仅测试用：非空时把 host 白名单限制为该集合（MockHttpsServer 为 127.0.0.1）。 */
    private val testAllowedHosts: Set<String> = emptySet(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** 仅自适应分片（downloadSegments=0）使用：当前是否非计量网络（Wi‑Fi/以太网）。 */
    private val isUnmeteredNetwork: Boolean = true,
    /** 仅自适应分片使用：网络下行带宽估计（bytes/s）；0=未知，由 [AdaptiveSegmentPolicy] 用文件大小兜底。 */
    private val throughputHintBytesPerSecond: Long = 0L,
    /**
     * 0.9.0 自定义/私有源下载 host 白名单（仅 host，大小写不敏感）。
     * 非空时进入自定义源模式：只允许这些 HTTPS host，路径不再限定 GitHub release 布局，
     * 且不会自动尝试 GitHub 镜像前缀；空集合保持原 GitHub release 安全边界。
     */
    private val allowedDownloadHosts: Set<String> = emptySet(),
    /**
     * 0.9.0 自定义源请求头提供器（如 `Authorization`）。请求头只随每次尝试的首跳发送，
     * 重定向（即使同 host）不会转发，避免凭据泄漏到 CDN/第三方；默认不附加任何头。
     */
    private val requestHeadersProvider: (URL) -> Map<String, String> = { emptyMap() },
) : UpdateDownloader {

    /** 仅测试用：注入限速器工厂，验证单流/分片共享与限速接入；生产走 [TokenBucketRateLimiter]。 */
    internal var throttleFactory: ((Long) -> TransferThrottle)? = null

    private val httpClient = SafeHttpClient(userAgent, openConnection)

    private val mirrorHosts: Set<String> = mirrorPrefixes.mapNotNull { prefix ->
        runCatching { URL(prefix).host?.lowercase(Locale.ROOT) }.getOrNull()
    }.toSet()

    private val customHosts: Set<String> = allowedDownloadHosts.map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

    private val partVerifier = PartVerifier()

    private val segmentDownloader = SegmentDownloader(partVerifier) { attempt, rangeHeader, connectTimeoutMs, readTimeoutMs ->
        openDownloadConnection(attempt, rangeHeader, connectTimeoutMs, readTimeoutMs)
    }

    override suspend fun download(
        info: UpdateInfo,
        targetDir: File,
        filePrefix: String,
        routeHealth: Map<String, RouteHealth>,
        onRouteResult: (RouteHealth) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        targetDir.mkdirs()
        val prefix = sanitizeFilePrefix(filePrefix)
        val version = downloadFileVersion(info.versionName)
        val target = File(targetDir, "$prefix-$version.apk")
        val part = File(targetDir, target.name + ".part")
        // requireChecksum=false 且 Release 未提供 digest/.sha256 时允许无校验值下载。
        val expectedSha = resolveExpectedSha(info)

        val usesSegments = SegmentStore.planFor(info.apkSizeBytes, effectiveSegments(info.apkSizeBytes)).isNotEmpty()
        // 旧版本残留清理（不同版本的同名文件/半包不能复用）；只有启用分段时才保留当前版本的分段目录。
        val segmentsDir = SegmentStore.dirFor(part)
        if (!usesSegments) segmentsDir.deleteRecursively()
        targetDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("$prefix-") && file.absolutePath != part.absolutePath &&
                file.absolutePath != target.absolutePath && file.absolutePath != segmentsDir.absolutePath
            ) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }

        // 单流只需 .part；分段模式需要"各分片之和 + 重组 .part"共 2× 文件大小的额外可用空间。
        val apkSize = info.apkSizeBytes.takeIf { it > 0 } ?: DEFAULT_APK_BYTES
        val requiredBytes = apkSize * (if (usesSegments) 2L else 1L) + MIN_SPARE_BYTES
        if (freeBytes(targetDir) < requiredBytes) {
            throw UpdateException(UpdateFailure.InsufficientSpace)
        }
        val monotonicProgress = monotonicProgressCallback(onProgress)
        val throttle: TransferThrottle? = config.downloadMaxBytesPerSecond
            .takeIf { it > 0L }
            ?.let { limit ->
                (throttleFactory ?: { rate -> TokenBucketRateLimiter(rate) })(limit)
            }

        // 线路健康驱动的尝试顺序：直连未冷却时优先直连，否则优先健康镜像。
        val effectiveMirrors = if (testAllowedHosts.isNotEmpty() || customHosts.isNotEmpty()) {
            emptyList()
        } else {
            mirrorPrefixes
        }
        val mirrorAttempts = effectiveMirrors.mapNotNull { prefixValue ->
            val host = runCatching { URL(prefixValue).host?.lowercase(Locale.ROOT) }.getOrNull()
            if (host == null) {
                null
            } else {
                RouteAttempt(id = host, url = prefixValue + info.apkUrl, mirror = true)
            }
        }.distinctBy { it.id }
        val routeById = buildMap {
            put(
                UpdateRouteSelector.DIRECT_ID,
                RouteAttempt(id = UpdateRouteSelector.DIRECT_ID, url = info.apkUrl, mirror = false),
            )
            mirrorAttempts.forEach { put(it.id, it) }
        }
        val orderedRoutes = UpdateRouteSelector.plan(
            nowMillis = nowMillis(),
            mirrorIds = mirrorAttempts.map { it.id },
            health = routeHealth,
        )
        var lastFailure: UpdateException? = null
        var nonNotFoundFailure: UpdateException? = null
        var sawNotFound = false
        var sawNonNotFoundFailure = false
        orderedRoutes.forEachIndexed { index, routeId ->
            val attempt = routeById[routeId] ?: return@forEachIndexed
            val startedAt = nowMillis()
            try {
                val file = attemptDownload(
                    attempt = attempt,
                    info = info,
                    part = part,
                    target = target,
                    expectedSha = expectedSha,
                    allowResume = true,
                    onProgress = monotonicProgress,
                    throttle = throttle,
                )
                onRouteResult(
                    UpdateRouteSelector.record(
                        nowMillis = nowMillis(),
                        previous = routeHealth[routeId],
                        success = true,
                        latencyMs = (nowMillis() - startedAt).coerceAtLeast(0L),
                        id = routeId,
                    ),
                )
                return@withContext file
            } catch (e: UpdateException) {
                lastFailure = e
                when (val failure = e.failure) {
                    UpdateFailure.Network, UpdateFailure.Timeout -> {
                        sawNonNotFoundFailure = true
                        onRouteResult(
                            UpdateRouteSelector.record(
                                nowMillis = nowMillis(),
                                previous = routeHealth[routeId],
                                success = false,
                                latencyMs = 0L,
                                id = routeId,
                            ),
                        )
                        // 网络/读超时保留 .part：重试时继续 Range 续传，弱网可从断点恢复。
                    }

                    is UpdateFailure.Http -> {
                        if (failure.code == 404 || failure.code == 410) {
                            sawNotFound = true
                        } else {
                            nonNotFoundFailure = e
                            sawNonNotFoundFailure = true
                        }
                        part.delete()
                    }

                    UpdateFailure.ChecksumMismatch -> {
                        // 某条线路给的内容不对：换路重试，最终失败保留校验错误。
                        nonNotFoundFailure = e
                        sawNonNotFoundFailure = true
                        part.delete()
                    }

                    else -> throw e
                }
            } catch (e: TimeoutCancellationException) {
                // 整体超时（宿主 withTimeout 到点）在 IO 中途以取消形式落地，逐线路只会看到
                // CancellationException 而不是 UpdateException；不在这里记账的话连续失败永不累计、
                // 冷却不生效，镜像永远排不到直连前面（#2）。取消语义原样上抛，失败类型由调用方判定。
                onRouteResult(
                    UpdateRouteSelector.record(
                        nowMillis = nowMillis(),
                        previous = routeHealth[routeId],
                        success = false,
                        latencyMs = 0L,
                        id = routeId,
                    ),
                )
                throw e
            }
        }
        // 只有所有线路都明确 404/410 才判定版本已下架（5f598bb）；
        // 混合网络/服务器错误时保留缓存，让用户可稍后重试，避免误清强制/灰度状态（0ea927d/4c2a56c）。
        if (sawNotFound && !sawNonNotFoundFailure) {
            throw UpdateException(UpdateFailure.ReleaseUnavailable)
        }
        throw nonNotFoundFailure ?: lastFailure ?: UpdateException(UpdateFailure.Network)
    }

    /**
     * 单线路的一次完整下载尝试。
     *
     * 配置了多分片（且文件足够大）时走 [attemptSegmentedDownload]：同一链接按 Range 分片并发；
     * 若服务器不支持 Range（对 Range 请求返回 200）或多段响应异常，自动回退旧的单流路径。
     */
    private suspend fun attemptDownload(
        attempt: RouteAttempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
        throttle: TransferThrottle?,
    ): File {
        val segments = SegmentStore.planFor(info.apkSizeBytes, effectiveSegments(info.apkSizeBytes))
        if (segments.isNotEmpty()) {
            return try {
                attemptSegmentedDownload(
                    attempt = attempt,
                    info = info,
                    part = part,
                    target = target,
                    expectedSha = expectedSha,
                    allowResume = allowResume,
                    onProgress = onProgress,
                    throttle = throttle,
                    segments = segments,
                )
            } catch (e: RangeUnsupportedException) {
                // 服务器忽略 Range（回 200 整包）或分段协议不可用：清理分段状态后回退单流。
                SegmentStore.dirFor(part).deleteRecursively()
                part.delete()
                attemptSingleStreamDownload(attempt, info, part, target, expectedSha, allowResume, onProgress, throttle)
            }
        }
        return attemptSingleStreamDownload(attempt, info, part, target, expectedSha, allowResume, onProgress, throttle)
    }

    private suspend fun attemptSingleStreamDownload(
        attempt: RouteAttempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
        throttle: TransferThrottle?,
    ): File {
        var resumeFrom = if (allowResume && part.isFile) part.length() else 0L
        var connection: HttpURLConnection? = null
        try {
            val connectTimeout = if (attempt.mirror) MIRROR_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
            val readTimeout = if (attempt.mirror) MIRROR_READ_TIMEOUT_MS else READ_TIMEOUT_MS
            var active = openDownloadConnection(
                attempt = attempt,
                rangeHeader = if (resumeFrom > 0) "bytes=$resumeFrom-" else null,
                connectTimeoutMs = connectTimeout,
                readTimeoutMs = readTimeout,
            )
            connection = active
            var code = active.responseCodeCancellable()
            if (resumeFrom > 0) {
                val resumable = code == HttpURLConnection.HTTP_PARTIAL &&
                    contentRangeStart(active.getHeaderField("Content-Range")) == resumeFrom
                if (!resumable) {
                    active.disconnect()
                    part.delete()
                    resumeFrom = 0L
                    active = openDownloadConnection(
                        attempt = attempt,
                        rangeHeader = null,
                        connectTimeoutMs = connectTimeout,
                        readTimeoutMs = readTimeout,
                    )
                    connection = active
                    code = active.responseCodeCancellable()
                }
            }
            if (code !in 200..299) {
                throw UpdateException(UpdateFailure.Http(code))
            }
            val total = active.contentLengthLong.let { if (it >= 0) it + resumeFrom else -1L }

            // 取消/整体超时时监听协程先 disconnect，阻塞读立即抛 IOException，再由 ensureActive 还原为取消。
            val streamConnection = active
            streamConnection.withDisconnectOnCancel {
                streamConnection.inputStream.use { input ->
                    FileOutputStream(part, resumeFrom > 0).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = resumeFrom
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            throttle?.acquire(read.toLong())
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // 取消优先：connect 被断开后的 IOException 不得误报为 Network。
            currentCoroutineContext().ensureActive()
            when (e) {
                is UpdateException -> throw e
                is SocketTimeoutException -> throw UpdateException(UpdateFailure.Timeout)
                is IOException -> throw UpdateException(UpdateFailure.Network)
                else -> throw e
            }
        } finally {
            runCatching { connection?.disconnect() }
        }

        partVerifier.verifyAndFinalize(part, target, info, expectedSha)
        return target
    }

    /**
     * 单链接多分片下载：委托 [SegmentDownloader]，按 Range 并发请求同一 URL 的切片。
     *
     * 每片独立写入 `segment-<i>` 文件（长度即该片已下载进度，天然支持断点续传）；
     * 全部分片完成后按序重组为 `.part`，再做整文件大小/SHA-256 校验与原子改名。
     */
    private suspend fun attemptSegmentedDownload(
        attempt: RouteAttempt,
        info: UpdateInfo,
        part: File,
        target: File,
        expectedSha: String?,
        allowResume: Boolean,
        onProgress: (Long, Long) -> Unit,
        throttle: TransferThrottle?,
        segments: List<SegmentRange>,
    ): File = segmentDownloader.download(
        attempt = attempt,
        info = info,
        part = part,
        target = target,
        expectedSha = expectedSha,
        allowResume = allowResume,
        onProgress = onProgress,
        throttle = throttle,
        segments = segments,
    )

    /**
     * 进度回调单调包装：分段回退单流、换路重试等场景会让底层重新从 0 计数，
     * 这里只上报严格递增的累计值，避免 UI 进度倒退。
     */
    private fun monotonicProgressCallback(
        onProgress: (Long, Long) -> Unit,
    ): (Long, Long) -> Unit {
        val lock = Any()
        var maxReported = -1L
        return { downloaded, total ->
            synchronized(lock) {
                if (downloaded > maxReported) {
                    maxReported = downloaded
                    onProgress(downloaded, total)
                }
            }
        }
    }

    /** 期望的 SHA-256：优先 API digest；否则下载 `.sha256` 资产解析；必要时（配置放宽）返回 null。 */
    private suspend fun resolveExpectedSha(info: UpdateInfo): String? {
        info.sha256?.let { return it }
        val shaUrl = info.sha256Url
        if (shaUrl == null) {
            return if (config.requireChecksum) {
                throw UpdateException(UpdateFailure.NoChecksum)
            } else {
                null
            }
        }
        return withContext(Dispatchers.IO) {
            // `.sha256` 也支持镜像回退（5f598bb）。
            val effectiveMirrors = if (testAllowedHosts.isNotEmpty() || customHosts.isNotEmpty()) {
                emptyList()
            } else {
                mirrorPrefixes
            }
            val candidates = buildList {
                add(shaUrl to false)
                effectiveMirrors.forEach { add(it + shaUrl to true) }
            }
            var lastFailure: UpdateException? = null
            var sawNotFound = false
            var sawNonNotFound = false
            for ((candidate, mirrored) in candidates) {
                var connection: HttpURLConnection? = null
                try {
                    connection = openDownloadConnection(
                        attempt = RouteAttempt(
                            id = runCatching { URL(candidate).host }.getOrNull().orEmpty(),
                            url = candidate,
                            mirror = mirrored,
                        ),
                        rangeHeader = null,
                        connectTimeoutMs = CONNECT_TIMEOUT_MS,
                        readTimeoutMs = READ_TIMEOUT_MS,
                    )
                    val shaCode = connection.responseCodeCancellable()
                    if (shaCode !in 200..299) {
                        lastFailure = UpdateException(UpdateFailure.Http(shaCode))
                        if (shaCode == 404 || shaCode == 410) {
                            sawNotFound = true
                        } else {
                            sawNonNotFound = true
                        }
                        continue
                    }
                    val shaConnection = connection
                    val text = shaConnection.withDisconnectOnCancel {
                        shaConnection.inputStream.use {
                            readLimited(it, UpdateDefaults.MAX_SHA_FILE_BYTES)
                        }
                    }
                    val sha = GitHubReleaseParser.parseSha256File(text)
                    if (sha == null) {
                        sawNonNotFound = true
                        lastFailure = UpdateException(UpdateFailure.NoChecksum)
                        continue
                    }
                    return@withContext sha
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    when (e) {
                        is UpdateException -> {
                            lastFailure = e
                            sawNonNotFound = true
                        }
                        is SocketTimeoutException -> {
                            lastFailure = UpdateException(UpdateFailure.Timeout)
                            sawNonNotFound = true
                        }
                        is IOException -> {
                            lastFailure = UpdateException(UpdateFailure.Network)
                            sawNonNotFound = true
                        }
                        else -> throw e
                    }
                } finally {
                    runCatching { connection?.disconnect() }
                }
            }
            if (sawNotFound && !sawNonNotFound) {
                throw UpdateException(UpdateFailure.ReleaseUnavailable)
            }
            throw lastFailure ?: UpdateException(UpdateFailure.NoChecksum)
        }
    }

    /** 固定分片（1..16）直接生效；0 由自适应策略按网络/大小/带宽估计决定；1 保持单流。 */
    private fun effectiveSegments(totalBytes: Long): Int {
        val configured = config.downloadSegments
        if (configured != 0) return configured
        return AdaptiveSegmentPolicy.resolve(
            totalBytes = totalBytes,
            isUnmeteredNetwork = isUnmeteredNetwork,
            unmeteredOnly = config.adaptiveSegmentsUnmeteredOnly,
            throughputHintBytesPerSecond = throughputHintBytesPerSecond,
        )
    }

    /**
     * 下载连接（单流/分片/`.sha256` 共用）：统一走 [SafeHttpClient] 的逐跳重定向与 host 白名单。
     *
     * 直连初始地址限定本仓库 release 资产路径，重定向只做 host 白名单；
     * 镜像 host 必须在配置的镜像域内且 URL 必须包含本仓库 release 资产路径；
     * 重定向允许落在镜像域或 GitHub CDN（5f598bb）；测试可整体放宽到 testAllowedHosts。
     */
    private suspend fun openDownloadConnection(
        attempt: RouteAttempt,
        rangeHeader: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        val releasePath = "/${config.repository}/releases/download/"
        val customMode = customHosts.isNotEmpty()
        val (initialHosts, redirectHosts, initialValidator) = when {
            testAllowedHosts.isNotEmpty() -> Triple(testAllowedHosts, testAllowedHosts, null)
            customMode -> Triple(customHosts, customHosts, null)
            attempt.mirror -> Triple(
                mirrorHosts,
                mirrorHosts + GITHUB_HOSTS,
                { url: URL ->
                    if (!url.toString().contains(releasePath)) {
                        throw UpdateException(UpdateFailure.IncompleteRelease, "镜像路径非法：${url.path}")
                    }
                },
            )
            else -> Triple(
                GITHUB_HOSTS,
                GITHUB_HOSTS,
                { url: URL ->
                    if (!url.path.orEmpty().startsWith(releasePath)) {
                        throw UpdateException(UpdateFailure.IncompleteRelease, "下载路径非法：${url.path}")
                    }
                },
            )
        }
        val initialHeaders = if (customMode) {
            requestHeadersProvider(URL(attempt.url))
        } else {
            emptyMap()
        }
        return httpClient.openFollowingRedirects(
            url = URL(attempt.url),
            initialAllowedHosts = initialHosts,
            redirectAllowedHosts = redirectHosts,
            rangeHeader = rangeHeader,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            initialValidator = initialValidator,
            initialRequestHeaders = initialHeaders,
            configure = { it.setRequestProperty("Accept", "application/octet-stream") },
        )
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 20_000
        const val MIRROR_CONNECT_TIMEOUT_MS = 10_000
        const val MIRROR_READ_TIMEOUT_MS = 30_000
        const val MIN_SPARE_BYTES = 50L * 1024 * 1024
        const val DEFAULT_APK_BYTES = 80L * 1024 * 1024
        /** 分片下载时每片的最小字节数；过小的包自动走单流。 */
        const val MIN_SEGMENT_BYTES = 256L * 1024L
        /** 分段进度目录后缀（与 `.part` 同目录：`<part>.segments`）。 */
        const val SEGMENT_DIR_SUFFIX = ".segments"
        /** 单个分片遇到 Network/Timeout 时的最大重试次数（重试前保留已写入的字节，按续传语义继续）。 */
        const val SEGMENT_MAX_RETRIES = 2
        /** 分片重试的基础退避（毫秒，按第几次重试线性增长）。 */
        const val SEGMENT_RETRY_DELAY_MS = 200L

        /** 分段状态目录（测试可见）：`<目标目录>/<part 文件名>.segments`。 */
        internal fun segmentDirFor(part: File): File = SegmentStore.dirFor(part)

        /** 解析 `Content-Range: bytes START-END/TOTAL` 的 START（测试可见）。 */
        internal fun contentRangeStart(header: String?): Long? =
            io.github.releasekite.core.internal.contentRangeStart(header)

        /** 流式 SHA-256（测试可见）。 */
        internal fun sha256Hex(file: File): String = io.github.releasekite.core.internal.sha256Hex(file)
    }
}
