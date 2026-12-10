package com.github.damontecres.wholphin.plex

import java.util.UUID

/**
 * Reversible mapping between Plex identifiers and the [UUID]s the rest of the app (built around
 * the Jellyfin API) expects.
 *
 * Layout: most significant bits = MAGIC (32 bits) | kind (8 bits) | aux (24 bits),
 * least significant bits = value (64 bits).
 */
object PlexIds {
    private const val MAGIC = 0x504C5831L // "PLX1"

    enum class Kind(
        val code: Int,
    ) {
        /** A library metadata item (movie, show, season, episode, collection, playlist...), value = ratingKey */
        ITEM(1),

        /** A library section, value = section key. [PLAYLISTS_SECTION] is a virtual section */
        SECTION(2),

        /** A genre tag, aux = section key, value = tag id */
        GENRE(3),

        /** A person (actor, director, writer), value = tag id or hash of name */
        PERSON(4),

        /** A studio, value = hash of studio name */
        STUDIO(5),

        /** A plex.tv account */
        USER(6),

        /** The theme song of the item, value = ratingKey of the item */
        THEME(7),
        ;

        companion object {
            fun fromCode(code: Int): Kind? = entries.firstOrNull { it.code == code }
        }
    }

    const val PLAYLISTS_SECTION = 0x7FFFFFFFL

    data class Decoded(
        val kind: Kind,
        val aux: Int,
        val value: Long,
    )

    fun encode(
        kind: Kind,
        value: Long,
        aux: Int = 0,
    ): UUID {
        val msb = (MAGIC shl 32) or ((kind.code.toLong() and 0xFF) shl 24) or (aux.toLong() and 0xFFFFFF)
        return UUID(msb, value)
    }

    fun item(ratingKey: String): UUID = encode(Kind.ITEM, ratingKey.toLong())

    fun item(ratingKey: Long): UUID = encode(Kind.ITEM, ratingKey)

    fun section(key: String): UUID = encode(Kind.SECTION, key.toLong())

    fun decode(uuid: UUID): Decoded? {
        val msb = uuid.mostSignificantBits
        if ((msb ushr 32) != MAGIC) return null
        val kind = Kind.fromCode(((msb ushr 24) and 0xFF).toInt()) ?: return null
        val aux = (msb and 0xFFFFFF).toInt()
        return Decoded(kind, aux, uuid.leastSignificantBits)
    }

    /**
     * Parse an ID in either dashed or the Jellyfin un-dashed (32 hex chars) form
     */
    fun parse(id: String?): UUID? {
        if (id.isNullOrBlank()) return null
        return try {
            if (id.length == 32 && !id.contains('-')) {
                UUID(
                    java.lang.Long.parseUnsignedLong(id.substring(0, 16), 16),
                    java.lang.Long.parseUnsignedLong(id.substring(16), 16),
                )
            } else {
                UUID.fromString(id)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun decode(id: String?): Decoded? = parse(id)?.let(::decode)

    /** Stable positive hash of a string, used for tags which do not have an ID */
    fun hash(value: String): Long {
        var h = 1125899906842597L
        value.lowercase().forEach { h = 31 * h + it.code }
        return h and Long.MAX_VALUE
    }

    fun serverId(machineIdentifier: String): UUID = UUID.nameUUIDFromBytes("plex-server:$machineIdentifier".toByteArray())

    fun userId(accountId: String): UUID = encode(Kind.USER, PlexIds.hash(accountId))
}
