package io.github.releasekite.internal

import android.content.Context
import android.content.SharedPreferences
import io.github.releasekite.core.DownloadRetryState
import io.github.releasekite.core.InstallOutcome
import io.github.releasekite.core.PausedDownload
import io.github.releasekite.core.InstallOutcomeKind
import io.github.releasekite.core.RouteHealth
import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateInfo
import io.github.releasekite.core.UpdateStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * SharedPreferences 实现的 [UpdateStore]（契约 §2）。
 *
 * 独立 prefs 文件 `releasekite_update`，key 与 ZhiBox `SharedPrefsUpdateStore` **逐字一致**，
 * 便于把存量宿主（ZhiBox v0.1.15+）的用户状态无痛迁移/对照：
 * - 时间戳/取消版本/自动检查/通道/installId/线路健康/下载落盘记录；
 * - 缓存字段额外持久化 `cached_meta_schema`（[CACHE_META_SCHEMA] = 2）、`cached_at`、
 *   `cached_rollout_percent`、`cached_min_supported`、`cached_channel`
 *   （回归 5f598bb：v0.1.15 之前只存旧字段，重启后 forced/灰度丢失）。
 */
class SharedPrefsUpdateStore internal constructor(context: Context, prefsName: String) : UpdateStore {

    constructor(context: Context) : this(context, PREFS_NAME)

    private val prefs = context.applicationContext
        .getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override var lastSuccessAtMillis: Long
        get() = prefs.getLong(KEY_LAST_SUCCESS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SUCCESS, value).apply()
        }

    override var lastAttemptAtMillis: Long
        get() = prefs.getLong(KEY_LAST_ATTEMPT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_ATTEMPT, value).apply()
        }

    override var dismissedVersion: String?
        get() = prefs.getString(KEY_DISMISSED, null)
        set(value) {
            prefs.edit().putString(KEY_DISMISSED, value).apply()
        }

    override var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()
        }

    override var channel: UpdateChannel
        get() = when (prefs.getString(KEY_CHANNEL, null)) {
            UpdateChannel.BETA.name -> UpdateChannel.BETA
            else -> UpdateChannel.STABLE
        }
        set(value) {
            prefs.edit().putString(KEY_CHANNEL, value.name).apply()
        }

    override var installId: String
        get() {
            val existing = prefs.getString(KEY_INSTALL_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = java.util.UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_INSTALL_ID, value).apply()
        }

    override fun cachedInfo(): UpdateInfo? = UpdateInfoJsonCodec.decode(cachedFieldsJson())

    /** 把 `cached_*` 键值适配为统一 JSON 字段清单，再由 [UpdateInfoJsonCodec] 解析。 */
    private fun cachedFieldsJson(): JsonObject = buildJsonObject {
        UpdateInfoJsonCodec.fields.forEach { field ->
            when (field.kind) {
                UpdateInfoJsonCodec.FieldKind.STRING ->
                    put(field.jsonKey, prefs.getString(field.prefKey, null).orEmpty())
                UpdateInfoJsonCodec.FieldKind.NULLABLE_STRING -> {
                    val value = prefs.getString(field.prefKey, null)
                    put(field.jsonKey, if (value == null) JsonNull else JsonPrimitive(value))
                }
                UpdateInfoJsonCodec.FieldKind.LONG -> put(field.jsonKey, prefs.getLong(field.prefKey, 0L))
                UpdateInfoJsonCodec.FieldKind.INT -> put(field.jsonKey, prefs.getInt(field.prefKey, 100))
            }
        }
    }

    override fun saveCached(info: UpdateInfo) {
        cachedEditor(info).apply()
    }

    /** 把下载目标（UpdateInfo）与 WorkRequest id 原子绑定到独立 prefs（单槽）。 */
    internal fun bindDownloadTarget(workId: String, info: UpdateInfo) {
        check(cachedEditor(info).putString(KEY_DOWNLOAD_WORK_ID, workId).commit()) {
            "Could not persist download target"
        }
    }

    /** 读取与 [workId] 绑定的下载目标；id 不匹配（旧任务/已替换）返回 null。 */
    internal fun downloadTarget(workId: String): UpdateInfo? =
        cachedInfo().takeIf { prefs.getString(KEY_DOWNLOAD_WORK_ID, null) == workId }

    /** 当前绑定的下载任务 id（用于 observe 只映射本轮任务，忽略被 REPLACE 的旧 WorkInfo）。 */
    internal fun boundWorkId(): String? =
        prefs.getString(KEY_DOWNLOAD_WORK_ID, null)?.takeIf { it.isNotBlank() }

    private fun cachedEditor(info: UpdateInfo): SharedPreferences.Editor {
        val fields = UpdateInfoJsonCodec.encode(info)
        val editor = prefs.edit()
        UpdateInfoJsonCodec.fields.forEach { field ->
            val element = fields[field.jsonKey]
            if (element == null || element is JsonNull) {
                editor.remove(field.prefKey)
            } else {
                val primitive = element.jsonPrimitive
                when (field.kind) {
                    UpdateInfoJsonCodec.FieldKind.STRING, UpdateInfoJsonCodec.FieldKind.NULLABLE_STRING ->
                        editor.putString(field.prefKey, primitive.contentOrNull.orEmpty())
                    UpdateInfoJsonCodec.FieldKind.LONG ->
                        editor.putLong(field.prefKey, primitive.longOrNull ?: 0L)
                    UpdateInfoJsonCodec.FieldKind.INT ->
                        editor.putInt(field.prefKey, primitive.intOrNull ?: 100)
                }
            }
        }
        return editor
            .putInt(KEY_C_META_SCHEMA, CACHE_META_SCHEMA)
            .putLong(KEY_C_AT, System.currentTimeMillis())
    }

    override val cachedMetaKnown: Boolean
        get() = prefs.getInt(KEY_C_META_SCHEMA, 0) >= CACHE_META_SCHEMA

    override val cachedAtMillis: Long
        get() = prefs.getLong(KEY_C_AT, 0L)

    override var downloadedVersion: String?
        get() = prefs.getString(KEY_DOWNLOADED_VERSION, null)
        set(value) = setStringCritical(KEY_DOWNLOADED_VERSION, value, "downloaded_version")

    override var downloadedApkPath: String?
        get() = prefs.getString(KEY_DOWNLOADED_APK_PATH, null)
        set(value) = setStringCritical(KEY_DOWNLOADED_APK_PATH, value, "downloaded_apk_path")

    override var installerLaunchedVersion: String?
        get() = prefs.getString(KEY_INSTALLER_LAUNCHED_VERSION, null)
        set(value) = setStringCritical(KEY_INSTALLER_LAUNCHED_VERSION, value, "installer_launched_version")

    override var installerLaunchedVersionCode: Long?
        get() = if (prefs.contains(KEY_INSTALLER_LAUNCHED_VERSION_CODE)) {
            prefs.getLong(KEY_INSTALLER_LAUNCHED_VERSION_CODE, -1L)
        } else {
            null
        }
        set(value) {
            if (value == null) {
                // 清理标记走异步 apply：调用方可能位于 UI 线程，只有持久化非空标记才需要同步落盘。
                prefs.edit().remove(KEY_INSTALLER_LAUNCHED_VERSION_CODE).apply()
            } else {
                commitOrThrow(
                    prefs.edit().putLong(KEY_INSTALLER_LAUNCHED_VERSION_CODE, value),
                    "installer_launched_version_code",
                )
            }
        }

    override var consumedWorkId: String?
        get() = prefs.getString(KEY_CONSUMED_WORK_ID, null)
        set(value) {
            // 成功去重标记沿用它原来的异步写入；C2 的同步落盘范围只覆盖安装/下载关键标记。
            prefs.edit().putString(KEY_CONSUMED_WORK_ID, value).apply()
        }

    override fun pendingInstallOutcome(): InstallOutcome? {
        val version = prefs.getString(KEY_INSTALL_OUTCOME_VERSION, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val kind = runCatching {
            InstallOutcomeKind.valueOf(prefs.getString(KEY_INSTALL_OUTCOME_KIND, null).orEmpty())
        }.getOrDefault(InstallOutcomeKind.UNKNOWN)
        return InstallOutcome(
            versionName = version,
            kind = kind,
            message = prefs.getString(KEY_INSTALL_OUTCOME_MESSAGE, null),
        )
    }

    override fun pausedDownload(): PausedDownload? {
        val raw = prefs.getString(KEY_PAUSED_DOWNLOAD, null) ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            // 0.8.0 写入扁平结构（UpdateInfo 字段与进度同层）；0.8.1+ 写入嵌套 info。
            // 两种格式都读取，避免升级后旧暂停态静默丢失。
            val nested = obj["info"]
            val infoJson = when (nested) {
                null -> obj
                is JsonObject -> nested
                else -> return null
            }
            val info = UpdateInfoJsonCodec.decode(infoJson) ?: return null
            PausedDownload(
                info = info,
                downloadedBytes = obj["downloadedBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                totalBytes = obj["totalBytes"]?.jsonPrimitive?.longOrNull ?: info.apkSizeBytes,
                pausedAtMillis = obj["pausedAtMillis"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.getOrNull()
    }

    override fun savePausedDownload(paused: PausedDownload?) {
        if (paused == null) {
            prefs.edit().remove(KEY_PAUSED_DOWNLOAD).apply()
            return
        }
        val info = paused.info
        val payload = buildJsonObject {
            put("info", UpdateInfoJsonCodec.encode(info))
            put("downloadedBytes", paused.downloadedBytes)
            put("totalBytes", paused.totalBytes)
            put("pausedAtMillis", paused.pausedAtMillis)
        }
        commitOrThrow(prefs.edit().putString(KEY_PAUSED_DOWNLOAD, payload.toString()), "paused_download")
    }

    override fun downloadRetryState(): DownloadRetryState? {
        val raw = prefs.getString(KEY_DOWNLOAD_RETRY, null) ?: return null
        val parsed = runCatching { decodeDownloadRetry(raw) }.getOrNull()
        if (parsed == null) {
            // 损坏/不兼容的状态不保留；同步清除与写入/普通清除的 commit 口径一致。
            prefs.edit().remove(KEY_DOWNLOAD_RETRY).commit()
        }
        return parsed
    }

    private fun decodeDownloadRetry(raw: String): DownloadRetryState? {
        val obj = json.parseToJsonElement(raw).jsonObject
        if (obj["schema"]?.jsonPrimitive?.intOrNull != DOWNLOAD_RETRY_SCHEMA) return null
        val infoJson = obj["info"] as? JsonObject ?: return null
        val info = UpdateInfoJsonCodec.decode(infoJson) ?: return null
        val channel = obj["channel"]?.jsonPrimitive?.contentOrNull
            ?.let { runCatching { UpdateChannel.valueOf(it) }.getOrNull() }
            ?: return null
        val autoRetryNumber = obj["autoRetryNumber"]?.jsonPrimitive?.intOrNull ?: return null
        val nextRetryAtMillis = obj["nextRetryAtMillis"]?.jsonPrimitive?.longOrNull ?: return null
        val updatedAtMillis = obj["updatedAtMillis"]?.jsonPrimitive?.longOrNull ?: return null
        val workId = obj["workId"]?.let { element ->
            if (element is JsonNull) return@let null
            element.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }
        }
        if (autoRetryNumber <= 0 || nextRetryAtMillis < 0L || updatedAtMillis < 0L) return null
        return DownloadRetryState(
            info = info,
            channel = channel,
            autoRetryNumber = autoRetryNumber,
            nextRetryAtMillis = nextRetryAtMillis,
            updatedAtMillis = updatedAtMillis,
            workId = workId,
        )
    }

    override fun saveDownloadRetryState(retry: DownloadRetryState?) {
        if (retry == null) {
            commitOrThrow(prefs.edit().remove(KEY_DOWNLOAD_RETRY), "download_retry")
            return
        }
        val payload = buildJsonObject {
            put("schema", DOWNLOAD_RETRY_SCHEMA)
            put("info", UpdateInfoJsonCodec.encode(retry.info))
            put("channel", retry.channel.name)
            put("autoRetryNumber", retry.autoRetryNumber)
            put("nextRetryAtMillis", retry.nextRetryAtMillis)
            put("updatedAtMillis", retry.updatedAtMillis)
            retry.workId?.takeIf { it.isNotBlank() }?.let { put("workId", it) }
        }
        commitOrThrow(prefs.edit().putString(KEY_DOWNLOAD_RETRY, payload.toString()), "download_retry")
    }

    override fun savePendingInstallOutcome(outcome: InstallOutcome?) {
        if (outcome == null) {
            prefs.edit()
                .remove(KEY_INSTALL_OUTCOME_VERSION)
                .remove(KEY_INSTALL_OUTCOME_KIND)
                .remove(KEY_INSTALL_OUTCOME_MESSAGE)
                .apply()
            return
        }
        if (outcome.versionName.isBlank()) return
        commitOrThrow(
            prefs.edit()
                .putString(KEY_INSTALL_OUTCOME_VERSION, outcome.versionName)
                .putString(KEY_INSTALL_OUTCOME_KIND, outcome.kind.name)
                .putString(KEY_INSTALL_OUTCOME_MESSAGE, outcome.message),
            "install_outcome",
        )
    }

    override fun markInstallerLaunched(version: String, versionCode: Long) {
        commitOrThrow(
            prefs.edit()
                .putString(KEY_INSTALLER_LAUNCHED_VERSION, version)
                .putLong(KEY_INSTALLER_LAUNCHED_VERSION_CODE, versionCode),
            "installer_launched_markers",
        )
    }

    private fun setStringCritical(key: String, value: String?, what: String) {
        if (value == null) {
            prefs.edit().remove(key).apply()
        } else {
            commitOrThrow(prefs.edit().putString(key, value), what)
        }
    }

    /** 关键标记必须落盘：commit 失败时不能静默吞掉（返回 false 也要显式失败）。 */
    private fun commitOrThrow(editor: SharedPreferences.Editor, what: String) {
        if (!editor.commit()) {
            throw IllegalStateException("ReleaseKite: 持久化失败（$what）")
        }
    }

    override fun routeHealth(): Map<String, RouteHealth> {
        val raw = prefs.getString(KEY_ROUTE_HEALTH, null) ?: return emptyMap()
        return runCatching {
            json.parseToJsonElement(raw).jsonObject.mapValues { (id, element) ->
                val obj = element.jsonObject
                RouteHealth(
                    id = id,
                    lastSuccessAt = obj["lastSuccessAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                    lastFailureAt = obj["lastFailureAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                    consecutiveFailures = obj["consecutiveFailures"]?.jsonPrimitive?.intOrNull ?: 0,
                    lastLatencyMs = obj["lastLatencyMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    cooldownUntil = obj["cooldownUntil"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
            }
        }.getOrDefault(emptyMap())
    }

    override fun updateRouteHealth(health: Map<String, RouteHealth>) {
        val obj = buildJsonObject {
            health.forEach { (id, route) ->
                put(
                    id,
                    buildJsonObject {
                        put("lastSuccessAt", route.lastSuccessAt)
                        put("lastFailureAt", route.lastFailureAt)
                        put("consecutiveFailures", route.consecutiveFailures)
                        put("lastLatencyMs", route.lastLatencyMs)
                        put("cooldownUntil", route.cooldownUntil)
                    },
                )
            }
        }
        prefs.edit().putString(KEY_ROUTE_HEALTH, obj.toString()).apply()
    }

    override fun clearCache() {
        prefs.edit()
            .remove(KEY_C_VERSION)
            .remove(KEY_C_META_URL)
            .remove(KEY_C_TAG)
            .remove(KEY_C_TITLE)
            .remove(KEY_C_NOTES)
            .remove(KEY_C_PUBLISHED)
            .remove(KEY_C_HTML)
            .remove(KEY_C_APK_URL)
            .remove(KEY_C_APK_SIZE)
            .remove(KEY_C_SHA)
            .remove(KEY_C_SHA_URL)
            .remove(KEY_C_ROLLOUT)
            .remove(KEY_C_MIN_SUPPORTED)
            .remove(KEY_C_CHANNEL)
            .remove(KEY_C_META_SCHEMA)
            .remove(KEY_C_AT)
            .remove(KEY_ETAG_STABLE)
            .remove(KEY_ETAG_BETA)
            .apply()
    }

    override fun cachedEtag(channel: UpdateChannel): String? =
        prefs.getString(etagKey(channel), null)?.takeIf { it.isNotBlank() }

    override fun saveCachedEtag(channel: UpdateChannel, etag: String?) {
        val editor = prefs.edit()
        if (etag.isNullOrBlank()) editor.remove(etagKey(channel)) else editor.putString(etagKey(channel), etag)
        editor.apply()
    }

    private fun etagKey(channel: UpdateChannel): String = when (channel) {
        UpdateChannel.STABLE -> KEY_ETAG_STABLE
        UpdateChannel.BETA -> KEY_ETAG_BETA
    }

    internal companion object {
        internal val json = Json

        /** 契约 §2：独立 prefs 文件名（与宿主其它偏好隔离）。 */
        const val PREFS_NAME = "releasekite_update"

        /**
         * 下载目标绑定 prefs 文件名（与主状态分离）：
         * Manager 刷新主缓存不影响进行中下载的归属；Worker/调度器可按任务 id 恢复目标。
         */
        const val TARGET_PREFS_NAME = "releasekite_download_target"

        /** 目标绑定 prefs 中记录当前 WorkRequest id 的 key（单槽）。 */
        const val KEY_DOWNLOAD_WORK_ID = "download_work_id"

        /** 缓存元数据资产地址（update.json）key。 */
        const val KEY_C_META_URL = "cached_meta_url"

        /** 缓存元数据 schema：2 = v0.1.15+（含 rollout/minSupported/channel/cachedAt）。 */
        const val CACHE_META_SCHEMA = 2

        /** 0.14.0：下载自动重试计划 JSON schema。 */
        const val DOWNLOAD_RETRY_SCHEMA = 1

        const val KEY_LAST_SUCCESS = "last_success_at"
        const val KEY_LAST_ATTEMPT = "last_attempt_at"
        const val KEY_DISMISSED = "dismissed_version"
        const val KEY_AUTO_CHECK = "auto_check_enabled"
        const val KEY_CHANNEL = "update_channel"
        const val KEY_INSTALL_ID = "install_id"
        const val KEY_ROUTE_HEALTH = "route_health"
        const val KEY_DOWNLOADED_VERSION = "downloaded_version"
        const val KEY_DOWNLOADED_APK_PATH = "downloaded_apk_path"
        const val KEY_INSTALLER_LAUNCHED_VERSION = "installer_launched_version"
        const val KEY_INSTALLER_LAUNCHED_VERSION_CODE = "installer_launched_version_code"
        const val KEY_CONSUMED_WORK_ID = "consumed_work_id"
        const val KEY_PAUSED_DOWNLOAD = "paused_download"
        const val KEY_DOWNLOAD_RETRY = "download_retry"
        const val KEY_INSTALL_OUTCOME_VERSION = "install_outcome_version"
        const val KEY_INSTALL_OUTCOME_KIND = "install_outcome_kind"
        const val KEY_INSTALL_OUTCOME_MESSAGE = "install_outcome_message"
        const val KEY_C_VERSION = "cached_version"
        const val KEY_C_TAG = "cached_tag"
        const val KEY_C_TITLE = "cached_title"
        const val KEY_C_NOTES = "cached_notes"
        const val KEY_C_PUBLISHED = "cached_published"
        const val KEY_C_HTML = "cached_html"
        const val KEY_C_APK_URL = "cached_apk_url"
        const val KEY_C_APK_SIZE = "cached_apk_size"
        const val KEY_C_SHA = "cached_sha"
        const val KEY_C_SHA_URL = "cached_sha_url"
        const val KEY_C_ROLLOUT = "cached_rollout_percent"
        const val KEY_C_MIN_SUPPORTED = "cached_min_supported"
        const val KEY_C_CHANNEL = "cached_channel"
        const val KEY_C_META_SCHEMA = "cached_meta_schema"
        const val KEY_C_AT = "cached_at"

        /** GitHub API 条件请求 ETag（按通道隔离；304 时复用缓存元数据）。 */
        const val KEY_ETAG_STABLE = "etag_stable"
        const val KEY_ETAG_BETA = "etag_beta"
    }
}
