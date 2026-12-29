package io.github.releasekite.internal

import io.github.releasekite.core.UpdateChannel
import io.github.releasekite.core.UpdateInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** 0.8.1：暂停快照使用的 `UpdateInfo` JSON 编解码（单一字段清单，避免多处手写漂移）。 */
internal object UpdateInfoJsonCodec {

    fun encode(info: UpdateInfo): String = buildJsonObject {
        put("versionName", info.versionName)
        put("tagName", info.tagName)
        put("title", info.title)
        put("notes", info.notes)
        put("publishedAt", info.publishedAt)
        put("htmlUrl", info.htmlUrl)
        put("apkUrl", info.apkUrl)
        put("apkSizeBytes", info.apkSizeBytes)
        put("sha256", info.sha256)
        put("sha256Url", info.sha256Url)
        put("channel", info.channel.name)
        put("rolloutPercent", info.rolloutPercent.coerceIn(0, 100))
        put("minSupportedVersion", info.minSupportedVersion)
        put("metaUrl", info.metaUrl)
    }.toString()

    fun decode(raw: String): UpdateInfo? = runCatching {
        val obj = Json.parseToJsonElement(raw).jsonObject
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
}
