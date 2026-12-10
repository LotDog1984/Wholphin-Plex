package com.github.damontecres.wholphin.plex

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Local storage for things Plex does not have a server-side equivalent for (favorites) and
 * for names of tags which are referenced by ID (people, studios, genres).
 */
class PlexLocalStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("plex_local_store", Context.MODE_PRIVATE)
    private val nameCache = ConcurrentHashMap<UUID, NamedTag>()

    data class NamedTag(
        val name: String,
        val thumb: String?,
    )

    private fun favKey(server: String) = "fav:$server"

    fun favorites(server: String): Set<Long> =
        prefs
            .getStringSet(favKey(server), emptySet())
            .orEmpty()
            .mapNotNull { it.toLongOrNull() }
            .toSet()

    fun isFavorite(
        server: String,
        ratingKey: Long,
    ): Boolean = ratingKey in favorites(server)

    @Synchronized
    fun setFavorite(
        server: String,
        ratingKey: Long,
        favorite: Boolean,
    ) {
        val current = favorites(server).toMutableSet()
        if (favorite) current.add(ratingKey) else current.remove(ratingKey)
        prefs.edit { putStringSet(favKey(server), current.map { it.toString() }.toSet()) }
    }

    fun rememberName(
        id: UUID,
        name: String,
        thumb: String?,
    ) {
        val tag = NamedTag(name, thumb)
        if (nameCache.put(id, tag) != tag) {
            prefs.edit { putString("name:$id", name + SEP + (thumb ?: "")) }
        }
    }

    fun name(id: UUID): NamedTag? =
        nameCache[id] ?: prefs.getString("name:$id", null)?.let {
            val parts = it.split(SEP, limit = 2)
            NamedTag(parts[0], parts.getOrNull(1)?.ifBlank { null })
        }

    /**
     * Remember which Plex account a token belongs to, so the server can report the user consistently
     */
    fun rememberUser(
        token: String,
        id: UUID,
        name: String,
    ) {
        prefs.edit { putString("user:${PlexIds.hash(token)}", "$id$SEP$name") }
    }

    fun userForToken(token: String): Pair<UUID, String>? =
        prefs.getString("user:${PlexIds.hash(token)}", null)?.let {
            val parts = it.split(SEP, limit = 2)
            try {
                UUID.fromString(parts[0]) to (parts.getOrNull(1) ?: "Plex")
            } catch (_: Exception) {
                null
            }
        }

    fun rememberToken(
        server: String,
        token: String,
    ) {
        prefs.edit { putString("token:$server", token) }
    }

    fun tokenFor(server: String): String? = prefs.getString("token:$server", null)

    /**
     * Remember a Plex server's identity, the plex.tv account token and all of its addresses, keyed by its saved address
     */
    fun rememberServerInfo(
        server: String,
        machineId: String?,
        accountToken: String?,
        connections: List<PlexConnection>,
    ) {
        prefs.edit {
            machineId?.let { putString("machine:$server", it) }
            accountToken?.let { putString("account:$server", it) }
            if (connections.isNotEmpty()) {
                val arr =
                    JsonArray(
                        connections.map { c ->
                            buildJsonObject {
                                put("uri", c.uri)
                                put("local", c.local)
                                put("relay", c.relay)
                                c.address?.let { put("address", it) }
                                c.port?.let { put("port", it) }
                            }
                        },
                    )
                putString("connections:$server", arr.toString())
            }
        }
    }

    fun machineIdFor(server: String): String? = prefs.getString("machine:$server", null)

    fun accountTokenFor(server: String): String? = prefs.getString("account:$server", null)

    fun connectionsFor(server: String): List<PlexConnection> =
        try {
            prefs
                .getString("connections:$server", null)
                ?.let { plexJson.parseToJsonElement(it) as? JsonArray }
                ?.mapNotNull { (it as? JsonObject)?.toPlexConnection() }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

    companion object {
        private const val SEP = "\u0000"
    }
}
