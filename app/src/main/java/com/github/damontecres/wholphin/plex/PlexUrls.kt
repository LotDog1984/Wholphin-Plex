package com.github.damontecres.wholphin.plex

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Plex servers are stored in the app like Jellyfin servers, but with a synthetic URL that points
 * at a reserved host name (it never resolves). The real server address is encoded in the first path segment.
 *
 * Every request the app makes to that URL is intercepted by [PlexJellyfinShim] and translated
 * into Plex API calls.
 */
object PlexUrls {
    const val HOST = "plex.wholphin.invalid"
    private const val PREFIX = "x"

    fun syntheticBaseUrl(realBaseUrl: String): String = "http://$HOST/$PREFIX${hex(realBaseUrl.trim().trimEnd('/'))}"

    fun isPlexUrl(url: String?): Boolean = url?.toHttpUrlOrNull()?.host == HOST

    fun isPlexUrl(url: HttpUrl): Boolean = url.host == HOST

    /**
     * For a synthetic URL, returns the real Plex server base URL and the remaining path segments
     */
    fun split(url: HttpUrl): Pair<String, List<String>>? {
        if (url.host != HOST) return null
        val segments = url.pathSegments
        val first = segments.firstOrNull() ?: return null
        if (!first.startsWith(PREFIX)) return null
        val real = unhex(first.removePrefix(PREFIX)) ?: return null
        return real to segments.drop(1)
    }

    /** The real server URL for a synthetic server URL, for display purposes */
    fun realBaseUrl(syntheticUrl: String?): String? = syntheticUrl?.toHttpUrlOrNull()?.let(::split)?.first

    private fun hex(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

    private fun unhex(value: String): String? =
        try {
            if (value.length % 2 != 0) {
                null
            } else {
                ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                    .toString(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        }
}

/**
 * Small amount of in-memory state about the Plex servers the app has talked to recently.
 */
object PlexSessionCache {
    /** real base URL -> token */
    val tokens = ConcurrentHashMap<String, String>()

    /** real base URL -> machine identifier */
    val machineIds = ConcurrentHashMap<String, String>()

    /** part id -> part key (e.g. /library/parts/1/123456/file.mkv) */
    val partKeys = ConcurrentHashMap<Long, String>()

    /** ratingKey -> duration ms */
    val durations = ConcurrentHashMap<Long, Long>()

    /** play session id -> transcode session id */
    val transcodeSessions = ConcurrentHashMap<String, String>()
}
