package com.github.damontecres.wholphin.plex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Lenient accessors for Plex JSON. Plex is not consistent about whether numbers & booleans are
 * quoted, so everything is read through these helpers rather than strict data classes.
 */
internal val plexJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

internal fun JsonObject.prim(key: String): JsonPrimitive? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }

internal fun JsonObject.str(key: String): String? = prim(key)?.content?.takeIf { it.isNotEmpty() }

internal fun JsonObject.long(key: String): Long? = prim(key)?.let { it.longOrNull ?: it.content.toDoubleOrNull()?.toLong() }

internal fun JsonObject.int(key: String): Int? = long(key)?.toInt()

internal fun JsonObject.double(key: String): Double? = prim(key)?.let { it.doubleOrNull ?: it.content.toDoubleOrNull() }

internal fun JsonObject.bool(key: String): Boolean? =
    prim(key)?.let {
        it.booleanOrNull ?: when (it.content) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

internal fun JsonObject.arr(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun parsePlexContainer(body: String): JsonObject {
    val root = plexJson.parseToJsonElement(body) as? JsonObject ?: JsonObject(emptyMap())
    return root.obj("MediaContainer") ?: root
}

internal fun JsonElement.asObj(): JsonObject? = this as? JsonObject

/** A Plex tag (genre, role, director...) */
internal data class PlexTag(
    val id: Long?,
    val tag: String,
    val role: String?,
    val thumb: String?,
)

internal fun JsonObject.tags(key: String): List<PlexTag> =
    arr(key).mapNotNull {
        val tag = it.str("tag") ?: return@mapNotNull null
        PlexTag(it.long("id"), tag, it.str("role"), it.str("thumb"))
    }
