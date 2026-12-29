package io.github.releasekite.internal

import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateInfo
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `UpdateInfo` 共享字段定义：同时驱动 JSON 编解码与 `cached_*` prefs 字段适配。
 * 新字段需在 [fields] 与 [decode] 同步；编码与缓存键映射不再各自维护清单。
 */
internal object UpdateInfoJsonCodec {

    internal enum class FieldKind { STRING, NULLABLE_STRING, LONG, INT }

    internal data class Field(
        val jsonKey: String,
        val prefKey: String,
        val kind: FieldKind,
        val read: (UpdateInfo) -> Any?,
    )

    internal val fields = listOf(
        Field("versionName", SharedPrefsUpdateStore.KEY_C_VERSION, FieldKind.STRING) { it.versionName },
        Field("tagName", SharedPrefsUpdateStore.KEY_C_TAG, FieldKind.STRING) { it.tagName },
        Field("title", SharedPrefsUpdateStore.KEY_C_TITLE, FieldKind.STRING) { it.title },
        Field("notes", SharedPrefsUpdateStore.KEY_C_NOTES, FieldKind.STRING) { it.notes },
        Field("publishedAt", SharedPrefsUpdateStore.KEY_C_PUBLISHED, FieldKind.NULLABLE_STRING) { it.publishedAt },
        Field("htmlUrl", SharedPrefsUpdateStore.KEY_C_HTML, FieldKind.STRING) { it.htmlUrl },
        Field("apkUrl", SharedPrefsUpdateStore.KEY_C_APK_URL, FieldKind.STRING) { it.apkUrl },
        Field("apkSizeBytes", SharedPrefsUpdateStore.KEY_C_APK_SIZE, FieldKind.LONG) { it.apkSizeBytes },
        Field("sha256", SharedPrefsUpdateStore.KEY_C_SHA, FieldKind.NULLABLE_STRING) { it.sha256 },
        Field("sha256Url", SharedPrefsUpdateStore.KEY_C_SHA_URL, FieldKind.NULLABLE_STRING) { it.sha256Url },
        Field("channel", SharedPrefsUpdateStore.KEY_C_CHANNEL, FieldKind.STRING) { it.channel.name },
        Field("rolloutPercent", SharedPrefsUpdateStore.KEY_C_ROLLOUT, FieldKind.INT) {
            it.rolloutPercent.coerceIn(0, 100)
        },
        Field("minSupportedVersion", SharedPrefsUpdateStore.KEY_C_MIN_SUPPORTED, FieldKind.NULLABLE_STRING) { it.minSupportedVersion },
        Field("metaUrl", SharedPrefsUpdateStore.KEY_C_META_URL, FieldKind.NULLABLE_STRING) { it.metaUrl },
    )

    fun encode(info: UpdateInfo): JsonObject = buildJsonObject {
        fields.forEach { field ->
            when (field.kind) {
                FieldKind.STRING -> put(field.jsonKey, field.read(info) as String)
                FieldKind.NULLABLE_STRING -> putNullable(field.jsonKey, field.read(info) as String?)
                FieldKind.LONG -> put(field.jsonKey, field.read(info) as Long)
                FieldKind.INT -> put(field.jsonKey, field.read(info) as Int)
            }
        }
    }

    fun decode(obj: JsonObject): UpdateInfo? = runCatching {
        val version = obj["versionName"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return null
        UpdateInfo(
            versionName = version,
            tagName = obj["tagName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            notes = obj["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            publishedAt = obj["publishedAt"]?.jsonPrimitive?.contentOrNull,
            htmlUrl = obj["htmlUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            apkUrl = obj["apkUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            apkSizeBytes = obj["apkSizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            sha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull,
            sha256Url = obj["sha256Url"]?.jsonPrimitive?.contentOrNull,
            channel = when (obj["channel"]?.jsonPrimitive?.contentOrNull) {
                UpdateChannel.BETA.name -> UpdateChannel.BETA
                else -> UpdateChannel.STABLE
            },
            rolloutPercent = (obj["rolloutPercent"]?.jsonPrimitive?.intOrNull ?: 100).coerceIn(0, 100),
            minSupportedVersion = obj["minSupportedVersion"]?.jsonPrimitive?.contentOrNull,
            metaUrl = obj["metaUrl"]?.jsonPrimitive?.contentOrNull,
        )
    }.getOrNull()

    private fun JsonObjectBuilder.putNullable(key: String, value: String?) {
        if (value == null) put(key, JsonNull) else put(key, value)
    }
}
