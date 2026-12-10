package com.github.damontecres.wholphin.plex

import android.content.Context
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CreatePlaylistDto
import org.jellyfin.sdk.model.api.DisplayPreferencesDto
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaSegmentDtoQueryResult
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.api.PlaybackInfoResponse
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.PlaylistCreationResult
import org.jellyfin.sdk.model.api.PlaylistUserPermissions
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.QueryFiltersLegacy
import org.jellyfin.sdk.model.api.ScrollDirection
import org.jellyfin.sdk.model.api.SearchHint
import org.jellyfin.sdk.model.api.SearchHintResult
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.SubtitlePlaybackMode
import org.jellyfin.sdk.model.api.ThemeMediaResult
import org.jellyfin.sdk.model.api.UserConfiguration
import org.jellyfin.sdk.model.api.UserDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * An OkHttp [Interceptor] that makes a Plex Media Server look like a Jellyfin server to the rest of the app.
 *
 * Requests to a synthetic Plex URL (see [PlexUrls]) are answered here by calling the real Plex server
 * and translating its responses into the Jellyfin API models. Requests to any other host pass through untouched,
 * so Jellyfin servers are not affected at all.
 */
class PlexJellyfinShim(
    context: Context,
    clientIdentifier: String,
    deviceName: String,
) : Interceptor {
    val store = PlexLocalStore(context.applicationContext)
    val client = PlexClient(PlexClient.defaultHttpClient(), PlexClientInfo(clientIdentifier, deviceName))
    val connections = PlexConnectionResolver(client, store)

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
            isLenient = true
        }

    private val sectionsCache = ConcurrentHashMap<String, Pair<Long, List<JsonObject>>>()
    private val typeCache = ConcurrentHashMap<String, String>()

    init {
        instance = this
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val (base, segments) = PlexUrls.split(request.url) ?: return chain.proceed(request)
        val extracted = extractToken(request)
        if (extracted != null && PlexSessionCache.tokens.put(base, extracted) != extracted) {
            store.rememberToken(base, extracted)
        }
        val token =
            extracted ?: PlexSessionCache.tokens[base] ?: store.tokenFor(base)?.also { PlexSessionCache.tokens[base] = it }
        // The saved address identifies the server; requests go to the best address found since the app started
        val call = Call(connections.effectiveBase(base), token, segments, request, chain)
        return try {
            call.route()
        } catch (ex: PlexHttpException) {
            Timber.w(ex, "Plex error for %s %s", request.method, segments.joinToString("/"))
            call.error(ex.code, ex.message ?: "Plex error")
        } catch (ex: java.io.IOException) {
            connections.onRequestFailed(base, ex)
            throw ex
        } catch (ex: Exception) {
            Timber.e(ex, "Plex shim error for %s %s", request.method, segments.joinToString("/"))
            call.error(500, ex.message ?: "Error")
        }
    }

    private fun extractToken(request: Request): String? {
        request.url.queryParameter("api_key")?.let { return it }
        request.url.queryParameter("ApiKey")?.let { return it }
        request.header("X-Emby-Token")?.let { return it }
        request.header("X-MediaBrowser-Token")?.let { return it }
        val auth = request.header("Authorization") ?: request.header("X-Emby-Authorization") ?: return null
        return Regex("""Token="([^"]*)"""").find(auth)?.groupValues?.get(1)?.ifBlank { null }
    }

    /**
     * Convert a synthetic URL into the real Plex URL including the token as a query parameter.
     * Used for players that do not go through OkHttp (eg MPV) or external apps.
     */
    fun resolveExternalUrl(url: String): String {
        val httpUrl = url.toHttpUrlOrNull() ?: return url
        val (savedBase, segments) = PlexUrls.split(httpUrl) ?: return url
        val token = PlexSessionCache.tokens[savedBase] ?: store.tokenFor(savedBase)
        val base = connections.effectiveBase(savedBase)
        val path = "/" + segments.joinToString("/")
        val params = client.clientInfo.queryParams(token)
        if (segments.size >= 3 && segments[0].equals("Videos", true) && segments[2].startsWith("stream", true)) {
            val partId = PlexPlayback.parseMediaSourceId(httpUrl.queryParameter("mediaSourceId") ?: httpUrl.queryParameter("MediaSourceId"))?.second
            val key = partId?.let { PlexSessionCache.partKeys[it] } ?: return url
            return client.url(base, key, mapOf("X-Plex-Token" to token)).toString()
        }
        if (isPassthroughPath(segments)) {
            val query = httpUrl.encodedQuery?.let { "?$it" } ?: ""
            val extra = if (path.startsWith("/video/:/transcode")) params else mapOf("X-Plex-Token" to token)
            return client.url(base, path + query, extra).toString()
        }
        return url
    }

    private fun isPassthroughPath(segments: List<String>): Boolean =
        segments.firstOrNull() in setOf("library", "video", "photo", ":", "playlists", "music")

    private fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): String = json.encodeToString(serializer, value)

    private inner class Call(
        val base: String,
        val token: String?,
        val segments: List<String>,
        val request: Request,
        val chain: Interceptor.Chain,
    ) {
        val url: HttpUrl = request.url
        val method: String = request.method
        val serverIdStr: String by lazy { serverUuid().toString().replace("-", "") }
        val mapper by lazy { PlexMapper(serverIdStr, base, store) }

        private val bodyText: String by lazy {
            request.body?.let {
                val buffer = Buffer()
                it.writeTo(buffer)
                buffer.readUtf8()
            } ?: ""
        }

        // ---------- query helpers ----------
        private val lowerParams: Map<String, List<String>> by lazy {
            url.queryParameterNames.associate { name ->
                name.lowercase() to url.queryParameterValues(name).filterNotNull()
            }
        }

        fun q(name: String): String? = lowerParams[name.lowercase()]?.firstOrNull()?.ifBlank { null }

        fun qList(name: String): List<String> =
            lowerParams[name.lowercase()].orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }

        fun qInt(name: String): Int? = q(name)?.toIntOrNull()

        fun qBool(name: String): Boolean? = q(name)?.toBooleanStrictOrNull()

        // ---------- response helpers ----------
        fun respond(
            code: Int,
            body: String,
            contentType: String = "application/json; charset=utf-8",
        ): Response =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "Error")
                .body(body.toResponseBody(contentType.toMediaType()))
                .build()

        fun <T> ok(
            serializer: KSerializer<T>,
            value: T,
        ) = respond(200, encode(serializer, value))

        fun noContent(): Response = respond(204, "")

        fun error(
            code: Int,
            message: String,
        ): Response = respond(code, message, "text/plain; charset=utf-8")

        fun emptyResult() = ok(BaseItemDtoQueryResult.serializer(), BaseItemDtoQueryResult(emptyList(), 0, 0))

        // ---------- plex helpers ----------
        fun get(
            path: String,
            params: Map<String, String?> = emptyMap(),
        ): JsonObject = client.get(base, token, path, params)

        fun send(
            method: String,
            path: String,
            params: Map<String, String?> = emptyMap(),
        ) = client.send(method, base, token, path, params)

        fun machineId(): String =
            PlexSessionCache.machineIds.getOrPut(base) {
                client.get(base, token, "/identity", timeoutSeconds = 8).str("machineIdentifier") ?: base
            }

        fun serverUuid(): UUID = PlexIds.serverId(machineId())

        fun sections(): List<JsonObject> {
            val cached = sectionsCache[base]
            if (cached != null && System.currentTimeMillis() - cached.first < 60_000) return cached.second
            val dirs = get("/library/sections").arr("Directory")
            sectionsCache[base] = System.currentTimeMillis() to dirs
            return dirs
        }

        fun metadata(
            ratingKey: Long,
            full: Boolean = true,
        ): JsonObject? {
            val params =
                if (full) {
                    mapOf(
                        "includeChapters" to "1",
                        "includeMarkers" to "1",
                        "includeExtras" to "1",
                        "includeGuids" to "1",
                    )
                } else {
                    emptyMap()
                }
            val meta = get("/library/metadata/$ratingKey", params).arr("Metadata").firstOrNull()
            meta?.str("type")?.let { typeCache["$base/$ratingKey"] = it }
            return meta
        }

        fun typeOf(ratingKey: Long): String? = typeCache["$base/$ratingKey"] ?: metadata(ratingKey, false)?.str("type")

        fun page(): Pair<Int, Int?> = (qInt("startIndex") ?: 0) to qInt("limit")

        fun pageParams(
            start: Int,
            limit: Int?,
        ): Map<String, String?> =
            buildMap {
                put("X-Plex-Container-Start", start.toString())
                put("X-Plex-Container-Size", (limit ?: 5000).toString())
            }

        /** Fetch a list of metadata from a Plex endpoint with paging, returns items and total count */
        fun list(
            path: String,
            params: Map<String, String?>,
            start: Int,
            limit: Int?,
        ): Pair<List<JsonObject>, Int> {
            val container = get(path, params + pageParams(start, limit))
            val items = container.arr("Metadata")
            val total = container.int("totalSize") ?: (start + items.size)
            return items to total
        }

        fun result(
            items: List<BaseItemDto>,
            total: Int,
            start: Int,
        ) = ok(BaseItemDtoQueryResult.serializer(), BaseItemDtoQueryResult(withMediaSources(items), total, start))

        /**
         * Plex lists (eg a season's episodes) don't include the audio/video/subtitle streams. When the app asks for
         * media sources, fetch the full details of the playable items in one batch request so labels like the
         * audio track can be shown.
         */
        fun withMediaSources(items: List<BaseItemDto>): List<BaseItemDto> {
            val fields = qList("fields")
            if (fields.none { it.equals("MediaSources", true) || it.equals("MediaStreams", true) }) return items
            val keys =
                items
                    .filter { it.mediaSources == null && it.type in PLAYABLE_TYPES }
                    .mapNotNull { dto -> PlexIds.decode(dto.id.toString())?.takeIf { it.kind == PlexIds.Kind.ITEM }?.value }
                    .distinct()
            if (keys.isEmpty()) return items
            val metas =
                keys.chunked(50).flatMap { chunk ->
                    try {
                        get("/library/metadata/${chunk.joinToString(",")}").arr("Metadata")
                    } catch (ex: PlexHttpException) {
                        Timber.w("Plex: could not get media details for %s items: %s", chunk.size, ex.message)
                        emptyList()
                    }
                }
            val byKey = metas.associateBy { it.long("ratingKey") }
            return items.map { dto ->
                val key = PlexIds.decode(dto.id.toString())?.takeIf { it.kind == PlexIds.Kind.ITEM }?.value
                val meta = key?.let { byKey[it] } ?: return@map dto
                val sources = meta.arr("Media").mapNotNull { PlexPlayback.mediaSourceInfo(meta, it, true, null) }
                if (sources.isEmpty()) {
                    dto
                } else {
                    dto.copy(
                        mediaSources = sources,
                        mediaStreams = sources.first().mediaStreams,
                        mediaSourceCount = sources.size,
                    )
                }
            }
        }

        fun toDtos(items: List<JsonObject>): List<BaseItemDto> = items.map { mapper.item(it) }

        // ---------- routing ----------
        fun route(): Response {
            val s = segments.map { it.lowercase() }
            val first = s.getOrNull(0)
            if (isPassthroughPath(segments)) return passthrough("/" + segments.joinToString("/"), url.encodedQuery)
            return when (first) {
                "system" -> {
                    when (s.getOrNull(1)) {
                        "info" -> systemInfo()
                        "ping" -> respond(200, "\"Jellyfin Server\"")
                        "endpoint" -> respond(200, """{"IsLocal":true,"IsInNetwork":true}""")
                        else -> notSupported()
                    }
                }

                "users" -> users(s)
                "userviews" -> userViews()
                "items" -> items(s)
                "useritems" -> userItems(s)
                "userplayeditems" -> played(s)
                "userfavoriteitems" -> favorite(s)
                "shows" -> shows(s)
                "videos" -> videos(s)
                "audio" -> audio(s)
                "sessions" -> sessions(s)
                "genres", "musicgenres" -> genres()
                "studios" -> studios()
                "persons" -> emptyResult()
                "artists" -> artists(s)
                "playlists" -> playlists(s)
                "search" -> searchHints()
                "mediasegments" -> mediaSegments(s)
                "displaypreferences" -> displayPreferences(s)
                "localization" -> respond(200, "[]")
                "quickconnect" -> if (s.getOrNull(1) == "enabled") respond(200, "false") else error(400, "Quick Connect is not supported for Plex")
                "branding" -> respond(200, "{}")
                "livetv" -> if (method == "GET") emptyResult() else notSupported()
                "years" -> emptyResult()
                "collections" -> notSupported()
                "useritem" -> notSupported()
                "plugins", "packages", "socket", "trickplay" -> error(404, "Not found")
                "userimage" -> error(404, "Not found")
                else -> notSupported()
            }
        }

        fun notSupported(): Response {
            Timber.d("Plex: unsupported endpoint %s /%s", method, segments.joinToString("/"))
            return error(404, "Not supported by Plex")
        }

        fun passthrough(
            path: String,
            encodedQuery: String?,
            extraParams: Map<String, String?> = emptyMap(),
        ): Response {
            val target =
                client.url(base, path + (encodedQuery?.let { "?$it" } ?: ""), extraParams + mapOf("X-Plex-Token" to token))
            val newRequest =
                request
                    .newBuilder()
                    .url(target)
                    .removeHeader("Authorization")
                    .removeHeader("X-Emby-Authorization")
                    .header("X-Plex-Client-Identifier", client.clientInfo.clientIdentifier)
                    .header("X-Plex-Product", client.clientInfo.product)
                    .apply { token?.let { header("X-Plex-Token", it) } }
                    .build()
            val response = chain.proceed(newRequest)
            // Keep the synthetic URL as the request so relative URLs (eg in HLS playlists) resolve back through here
            return response.newBuilder().request(request).build()
        }

        // ---------- system & users ----------
        fun systemInfo(): Response {
            val identity = client.get(base, null, "/identity", timeoutSeconds = 8)
            val machine = identity.str("machineIdentifier") ?: base
            PlexSessionCache.machineIds[base] = machine
            val name =
                try {
                    if (token != null) get("/").str("friendlyName") else null
                } catch (_: Exception) {
                    null
                } ?: "Plex"
            val info =
                PublicSystemInfo(
                    localAddress = base,
                    serverName = name,
                    version = PLEX_REPORTED_VERSION,
                    productName = "Jellyfin Server",
                    id = PlexIds.serverId(machine).toString().replace("-", ""),
                    startupWizardCompleted = true,
                    operatingSystem = "Plex Media Server ${identity.str("version") ?: ""}".trim(),
                )
            return ok(PublicSystemInfo.serializer(), info)
        }

        fun currentUser(): UserDto {
            val known = token?.let { store.userForToken(it) }
            val id = known?.first ?: PlexIds.encode(PlexIds.Kind.USER, PlexIds.hash(token ?: "anonymous"))
            return UserDto(
                name = known?.second ?: "Plex",
                serverId = serverIdStr,
                id = id,
                hasPassword = false,
                hasConfiguredPassword = false,
                hasConfiguredEasyPassword = false,
                enableAutoLogin = true,
                configuration =
                    UserConfiguration(
                        playDefaultAudioTrack = true,
                        displayMissingEpisodes = false,
                        groupedFolders = emptyList(),
                        subtitleMode = SubtitlePlaybackMode.DEFAULT,
                        displayCollectionsView = true,
                        enableLocalPassword = false,
                        orderedViews = emptyList(),
                        latestItemsExcludes = emptyList(),
                        myMediaExcludes = emptyList(),
                        hidePlayedInLatest = false,
                        rememberAudioSelections = true,
                        rememberSubtitleSelections = true,
                        enableNextEpisodeAutoPlay = true,
                    ),
            )
        }

        fun users(s: List<String>): Response {
            if (token == null && s.getOrNull(1) != "public") return error(401, "Unauthorized")
            return when (s.getOrNull(1)) {
                "public" -> respond(200, "[]")
                "authenticatebyname", "authenticatewithquickconnect" -> error(401, "Sign in to Plex servers using the Plex sign in option")
                null -> ok(ListSerializer(UserDto.serializer()), listOf(currentUser()))
                else -> ok(UserDto.serializer(), currentUser())
            }
        }

        // ---------- libraries ----------
        fun userViews(): Response {
            val views = sections().map { mapper.section(it) }.toMutableList()
            try {
                val playlists = get("/playlists", pageParams(0, 1))
                if ((playlists.int("totalSize") ?: playlists.int("size") ?: 0) > 0) views.add(mapper.playlistsView())
            } catch (ex: Exception) {
                Timber.w(ex, "Error checking playlists")
            }
            return result(views, views.size, 0)
        }

        fun sectionDto(key: Long): BaseItemDto? =
            if (key == PlexIds.PLAYLISTS_SECTION) {
                mapper.playlistsView()
            } else {
                sections().firstOrNull { it.long("key") == key }?.let { mapper.section(it) }
            }

        fun itemById(id: String): BaseItemDto? {
            val decoded = PlexIds.decode(id) ?: return null
            val uuid = PlexIds.parse(id)!!
            return when (decoded.kind) {
                PlexIds.Kind.ITEM -> metadata(decoded.value)?.let { meta -> fullItem(meta) }
                PlexIds.Kind.SECTION -> sectionDto(decoded.value)
                PlexIds.Kind.GENRE -> mapper.tagItem(uuid, store.name(uuid)?.name ?: "Genre", BaseItemKind.GENRE)
                PlexIds.Kind.STUDIO -> mapper.tagItem(uuid, store.name(uuid)?.name ?: "Studio", BaseItemKind.STUDIO)
                PlexIds.Kind.PERSON -> store.name(uuid).let { mapper.tagItem(uuid, it?.name ?: "Person", BaseItemKind.PERSON, it?.thumb) }
                PlexIds.Kind.THEME, PlexIds.Kind.USER -> null
            }
        }

        /** An item with media sources & extras details */
        fun fullItem(meta: JsonObject): BaseItemDto {
            val dto = mapper.item(meta)
            val extras = meta.obj("Extras")?.arr("Metadata").orEmpty()
            val trailers = extras.count { it.int("extraType") == 1 }
            val sources =
                meta.arr("Media").mapNotNull { media ->
                    PlexPlayback.mediaSourceInfo(meta, media, true, null)
                }
            return dto.copy(
                mediaSources = sources.ifEmpty { null },
                mediaStreams = sources.firstOrNull()?.mediaStreams,
                localTrailerCount = trailers,
                specialFeatureCount = extras.size - trailers,
                hasSubtitles = sources.firstOrNull()?.mediaStreams?.any { it.type == org.jellyfin.sdk.model.api.MediaStreamType.SUBTITLE },
            )
        }

        fun items(s: List<String>): Response {
            val second = s.getOrNull(1)
            if (second == null) return queryItems()
            return when (second) {
                "latest" -> latest()
                "filters", "filters2" -> filters()
                "suggestions" -> emptyResult()
                "counts" -> respond(200, "{}")
                "root" -> notSupported()
                else -> {
                    val itemId = segments[1]
                    when (s.getOrNull(2)) {
                        null -> {
                            when (method) {
                                "DELETE" -> deleteItem(itemId)
                                else -> itemById(itemId)?.let { ok(BaseItemDto.serializer(), it) } ?: error(404, "Item not found")
                            }
                        }

                        "images" -> image(itemId, segments.getOrNull(3), segments.getOrNull(4))
                        "playbackinfo" -> playbackInfo(itemId)
                        "similar" -> similar(itemId)
                        "localtrailers" -> extras(itemId, trailers = true)
                        "specialfeatures" -> extras(itemId, trailers = false)
                        "themesongs" -> themeSongs(itemId)
                        "thememedia" -> respond(200, """{"ThemeVideosResult":{"Items":[],"TotalRecordCount":0,"StartIndex":0},"ThemeSongsResult":{"Items":[],"TotalRecordCount":0,"StartIndex":0},"SoundtrackSongsResult":{"Items":[],"TotalRecordCount":0,"StartIndex":0}}""")
                        "ancestors" -> ancestors(itemId)
                        "download", "file" -> download(itemId)
                        "intros" -> emptyResult()
                        "instantmix" -> instantMix(itemId)
                        "refresh" -> noContent()
                        else -> notSupported()
                    }
                }
            }
        }

        fun userItems(s: List<String>): Response =
            when (s.getOrNull(1)) {
                "resume" -> resume()
                else -> {
                    val itemId = segments.getOrNull(1) ?: return notSupported()
                    when (s.getOrNull(2)) {
                        "userdata" -> userDataResponse(itemId)
                        "rating" -> userDataResponse(itemId)
                        else -> notSupported()
                    }
                }
            }

        // ---------- item queries ----------
        private fun sortParam(): String? {
            val sortBy = qList("sortBy")
            val desc = qList("sortOrder").firstOrNull()?.equals("Descending", true) == true
            val first =
                sortBy.firstNotNullOfOrNull {
                    when (it.lowercase()) {
                        "sortname", "name", "seriessortname" -> "titleSort"
                        "datecreated", "datelastcontentadded" -> "addedAt"
                        "premieredate" -> "originallyAvailableAt"
                        "productionyear" -> "year"
                        "communityrating" -> "audienceRating"
                        "criticrating" -> "rating"
                        "runtime" -> "duration"
                        "dateplayed", "seriesdateplayed" -> "lastViewedAt"
                        "playcount" -> "viewCount"
                        "random" -> "random"
                        "officialrating" -> "contentRating"
                        "indexnumber", "parentindexnumber", "airedepisodeorder" -> "index"
                        "album" -> "album.titleSort"
                        "albumartist", "artist" -> "artist.titleSort"
                        else -> null
                    }
                } ?: return null
            return if (first == "random") first else if (desc) "$first:desc" else first
        }

        private fun filterParams(sectionKey: Long?): MutableMap<String, String?> {
            val params = mutableMapOf<String, String?>()
            sortParam()?.let { params["sort"] = it }
            val filters = qList("filters").map { it.lowercase() }
            val isPlayed = qBool("isPlayed") ?: if ("isplayed" in filters) true else if ("isunplayed" in filters) false else null
            // Plex filter operators: "key>>=value" is greater than, "key<<=value" is less than
            when (isPlayed) {
                false -> params["unwatched"] = "1"
                true -> params["viewCount>>"] = "0"
                null -> Unit
            }
            if ("isresumable" in filters) params["inProgress"] = "1"
            val genreIds = qList("genreIds").mapNotNull { PlexIds.parse(it) }.filter { PlexIds.decode(it)?.kind == PlexIds.Kind.GENRE }
            // Genre IDs are either the Plex tag ID or a hash of the name (when Plex did not provide the tag ID)
            val (hashed, tagged) = genreIds.partition { PlexIds.decode(it)!!.value > MAX_TAG_ID }
            val genreTagIds = tagged.map { PlexIds.decode(it)!!.value }.toMutableList()
            val genreNames = qList("genres") + hashed.mapNotNull { store.name(it)?.name }
            if (genreNames.isNotEmpty() && sectionKey != null) {
                val dir = get("/library/sections/$sectionKey/genre").arr("Directory")
                genreNames.forEach { name ->
                    dir.firstOrNull { it.str("title").equals(name, true) }?.let { d -> tagIdOf(d)?.let(genreTagIds::add) }
                }
            }
            if (genreTagIds.isNotEmpty()) params["genre"] = genreTagIds.joinToString(",")
            qList("years").takeIf { it.isNotEmpty() }?.let { params["year"] = it.joinToString(",") }
            qList("officialRatings").takeIf { it.isNotEmpty() }?.let { params["contentRating"] = it.joinToString(",") }
            val persons = qList("personIds").mapNotNull { PlexIds.decode(it) }.filter { it.kind == PlexIds.Kind.PERSON }
            if (persons.isNotEmpty()) params["actor"] = persons.joinToString(",") { it.value.toString() }
            val studios = qList("studioIds").mapNotNull { PlexIds.parse(it) }.mapNotNull { store.name(it)?.name }
            if (studios.isNotEmpty()) params["studio"] = studios.joinToString(",")
            q("minCommunityRating")?.toDoubleOrNull()?.let { params["audienceRating>>"] = (it - 0.01).toString() }
            q("minCriticRating")?.toDoubleOrNull()?.let { params["rating>>"] = (it / 10.0 - 0.01).toString() }
            if (qBool("is4k") == true) params["resolution"] = "4k"
            q("maxPremiereDate")?.let { params["originallyAvailableAt<<"] = it.take(10) }
            q("minPremiereDate")?.let { params["originallyAvailableAt>>"] = it.take(10) }
            q("nameStartsWith")?.let { params["title"] = it }
            q("nameLessThan")?.let { params["titleSort<<"] = it }
            return params
        }

        private fun tagIdOf(dir: JsonObject): Long? =
            dir.str("fastKey")?.let { fk -> Regex("""=(\d+)""").find(fk)?.groupValues?.get(1)?.toLongOrNull() } ?: dir.long("key")

        private fun requestedTypes(): List<BaseItemKind> =
            qList("includeItemTypes").mapNotNull { name -> BaseItemKind.entries.firstOrNull { it.serialName.equals(name, true) } }

        private fun matchesTypes(
            dto: BaseItemDto,
            types: List<BaseItemKind>,
        ): Boolean = types.isEmpty() || dto.type in types

        fun queryItems(): Response {
            val (start, limit) = page()
            val types = requestedTypes()

            val ids = qList("ids")
            if (ids.isNotEmpty()) {
                val dtos = itemsByIds(ids)
                return result(dtos, dtos.size, 0)
            }

            if (qBool("isFavorite") == true || qList("filters").any { it.equals("IsFavorite", true) || it.equals("IsFavoriteOrLikes", true) }) {
                val favs = store.favorites(base).toList()
                val dtos = if (favs.isEmpty()) emptyList() else fetchByRatingKeys(favs).filter { matchesTypes(it, types) }
                val sorted = sortClientSide(dtos)
                return result(sorted.drop(start).let { if (limit != null) it.take(limit) else it }, sorted.size, start)
            }

            q("searchTerm")?.let { term ->
                val found = search(term, (limit ?: 50) + start).filter { matchesTypes(it, types) }
                return result(found.drop(start).let { if (limit != null) it.take(limit) else it }, found.size, start)
            }

            val parent = PlexIds.decode(q("parentId"))
            if (parent != null) {
                when (parent.kind) {
                    PlexIds.Kind.SECTION -> return sectionItems(parent.value, types, start, limit)
                    PlexIds.Kind.ITEM -> return childItems(parent.value, types, start, limit)
                    else -> return emptyResult()
                }
            }

            // No parent: query across matching sections
            return crossSectionItems(types, start, limit)
        }

        fun itemsByIds(ids: List<String>): List<BaseItemDto> {
            val decoded = ids.mapNotNull { id -> PlexIds.decode(id)?.let { id to it } }
            val ratingKeys = decoded.filter { it.second.kind == PlexIds.Kind.ITEM }.map { it.second.value }
            val byKey = if (ratingKeys.isEmpty()) emptyMap() else fetchByRatingKeys(ratingKeys).associateBy { it.id }
            return decoded.mapNotNull { (id, d) ->
                if (d.kind == PlexIds.Kind.ITEM) byKey[PlexIds.item(d.value)] else itemById(id)
            }
        }

        fun fetchByRatingKeys(keys: List<Long>): List<BaseItemDto> =
            keys.chunked(100).flatMap { chunk ->
                try {
                    toDtos(get("/library/metadata/${chunk.joinToString(",")}").arr("Metadata"))
                } catch (ex: PlexHttpException) {
                    // Some may have been deleted, fall back to one by one
                    chunk.mapNotNull { k ->
                        try {
                            metadata(k, false)?.let { mapper.item(it) }
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }

        fun sectionItems(
            sectionKey: Long,
            types: List<BaseItemKind>,
            start: Int,
            limit: Int?,
        ): Response {
            if (sectionKey == PlexIds.PLAYLISTS_SECTION) {
                val (items, total) = list("/playlists", mapOf("sort" to sortParam()), start, limit)
                return result(toDtos(items), total, start)
            }
            val section = sections().firstOrNull { it.long("key") == sectionKey }
            if (types.contains(BaseItemKind.BOX_SET)) {
                val (items, total) = list("/library/sections/$sectionKey/collections", mapOf("sort" to sortParam()), start, limit)
                return result(toDtos(items), total, start)
            }
            if (types.contains(BaseItemKind.PLAYLIST)) {
                val (items, total) = list("/playlists", mapOf("sectionID" to sectionKey.toString()), start, limit)
                return result(toDtos(items), total, start)
            }
            val plexType = types.firstNotNullOfOrNull(PlexType::fromKind) ?: PlexType.defaultTypeForSection(section?.str("type"))
            val params = filterParams(sectionKey)
            plexType?.let { params["type"] = it.toString() }
            val (items, total) = list("/library/sections/$sectionKey/all", params, start, limit)
            return result(toDtos(items), total, start)
        }

        fun childItems(
            ratingKey: Long,
            types: List<BaseItemKind>,
            start: Int,
            limit: Int?,
        ): Response {
            val parentType = typeOf(ratingKey)
            val wantsLeaves = types.any { it == BaseItemKind.EPISODE || it == BaseItemKind.AUDIO }
            val path =
                when (parentType) {
                    "show" -> if (wantsLeaves) "/library/metadata/$ratingKey/allLeaves" else "/library/metadata/$ratingKey/children"
                    "artist" -> if (wantsLeaves) "/library/metadata/$ratingKey/allLeaves" else "/library/metadata/$ratingKey/children"
                    "playlist" -> "/playlists/$ratingKey/items"
                    "collection" -> "/library/collections/$ratingKey/children"
                    else -> "/library/metadata/$ratingKey/children"
                }
            val params = mutableMapOf<String, String?>()
            if (parentType == "collection" || parentType == "playlist") {
                // Plex keeps its own order for these
            } else {
                params.putAll(filterParams(null))
            }
            val (items, total) = list(path, params, start, limit)
            var dtos = toDtos(items)
            if (types.isNotEmpty() && parentType != "playlist" && parentType != "collection") {
                dtos = dtos.filter { matchesTypes(it, types) }
            }
            if (qBool("isPlayed") == false && parentType == "playlist") dtos = dtos.filter { it.userData?.played != true }
            return result(dtos, if (dtos.size == items.size) total else dtos.size, start)
        }

        fun sectionsForTypes(types: List<BaseItemKind>): List<JsonObject> {
            val sectionTypes =
                types
                    .mapNotNull {
                        when (it) {
                            BaseItemKind.MOVIE -> "movie"
                            BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE -> "show"
                            BaseItemKind.MUSIC_ARTIST, BaseItemKind.MUSIC_ALBUM, BaseItemKind.AUDIO -> "artist"
                            BaseItemKind.PHOTO, BaseItemKind.PHOTO_ALBUM -> "photo"
                            BaseItemKind.BOX_SET -> "*"
                            else -> null
                        }
                    }.toSet()
            return sections().filter { s -> sectionTypes.contains("*") || s.str("type") in sectionTypes || sectionTypes.isEmpty() }
        }

        fun crossSectionItems(
            types: List<BaseItemKind>,
            start: Int,
            limit: Int?,
        ): Response {
            if (types == listOf(BaseItemKind.PLAYLIST)) {
                val (items, total) = list("/playlists", emptyMap(), start, limit)
                return result(toDtos(items), total, start)
            }
            val genreSection = qList("genreIds").firstNotNullOfOrNull { PlexIds.decode(it)?.takeIf { d -> d.kind == PlexIds.Kind.GENRE }?.aux?.toLong() }
            var sections = sectionsForTypes(types)
            if (genreSection != null && genreSection > 0) sections = sections.filter { it.long("key") == genreSection }
            val effectiveTypes = types.ifEmpty { listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES) }
            val fetchSize = (limit ?: 100) + start
            var total = 0
            val all = mutableListOf<BaseItemDto>()
            sections.forEach { section ->
                val key = section.long("key") ?: return@forEach
                val sectionType = section.str("type")
                effectiveTypes
                    .filter { t ->
                        when (t) {
                            BaseItemKind.MOVIE -> sectionType == "movie"
                            BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.EPISODE -> sectionType == "show"
                            BaseItemKind.MUSIC_ARTIST, BaseItemKind.MUSIC_ALBUM, BaseItemKind.AUDIO -> sectionType == "artist"
                            BaseItemKind.PHOTO, BaseItemKind.PHOTO_ALBUM -> sectionType == "photo"
                            BaseItemKind.BOX_SET -> true
                            else -> false
                        }
                    }.forEach { t ->
                        try {
                            val (items, count) =
                                if (t == BaseItemKind.BOX_SET) {
                                    list("/library/sections/$key/collections", emptyMap(), 0, fetchSize)
                                } else {
                                    val params = filterParams(key)
                                    params["type"] = PlexType.fromKind(t).toString()
                                    list("/library/sections/$key/all", params, 0, fetchSize)
                                }
                            total += count
                            all.addAll(toDtos(items))
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error querying section %s", key)
                        }
                    }
            }
            val sorted = if (sections.size > 1 || effectiveTypes.size > 1) sortClientSide(all) else all
            return result(sorted.drop(start).let { if (limit != null) it.take(limit) else it }, total, start)
        }

        fun sortClientSide(items: List<BaseItemDto>): List<BaseItemDto> {
            val sortBy = qList("sortBy").firstOrNull()?.lowercase() ?: return items
            val desc = qList("sortOrder").firstOrNull()?.equals("Descending", true) == true
            val sorted =
                when (sortBy) {
                    "random" -> return items.shuffled()
                    "datecreated", "datelastcontentadded" -> items.sortedBy { it.dateCreated }
                    "premieredate" -> items.sortedBy { it.premiereDate }
                    "productionyear" -> items.sortedBy { it.productionYear }
                    "communityrating" -> items.sortedBy { it.communityRating }
                    "criticrating" -> items.sortedBy { it.criticRating }
                    "dateplayed" -> items.sortedBy { it.userData?.lastPlayedDate }
                    "runtime" -> items.sortedBy { it.runTimeTicks }
                    else -> items.sortedBy { (it.sortName ?: it.name)?.lowercase() }
                }
            return if (desc) sorted.reversed() else sorted
        }

        fun search(
            term: String,
            limit: Int,
        ): List<BaseItemDto> {
            val container = get("/hubs/search", mapOf("query" to term, "limit" to limit.coerceAtMost(100).toString(), "includeCollections" to "1"))
            val metas = container.arr("Hub").flatMap { it.arr("Metadata") }
            return toDtos(metas)
        }

        fun searchHints(): Response {
            val term = q("searchTerm") ?: return ok(SearchHintResult.serializer(), SearchHintResult(emptyList(), 0))
            val types = requestedTypes()
            val items = search(term, qInt("limit") ?: 50).filter { matchesTypes(it, types) }
            val hints =
                items.map {
                    SearchHint(
                        itemId = it.id,
                        id = it.id,
                        name = it.name ?: "",
                        type = it.type,
                        productionYear = it.productionYear,
                        indexNumber = it.indexNumber,
                        parentIndexNumber = it.parentIndexNumber,
                        primaryImageTag = it.imageTags?.get(ImageType.PRIMARY),
                        isFolder = it.isFolder,
                        runTimeTicks = it.runTimeTicks,
                        mediaType = it.mediaType,
                        series = it.seriesName,
                        album = it.album,
                        albumId = it.albumId,
                        albumArtist = it.albumArtist,
                        artists = it.artists.orEmpty(),
                        primaryImageAspectRatio = it.primaryImageAspectRatio,
                    )
                }
            return ok(SearchHintResult.serializer(), SearchHintResult(hints, hints.size))
        }

        fun latest(): Response {
            val limit = qInt("limit") ?: 16
            val types = requestedTypes()
            val parent = PlexIds.decode(q("parentId"))
            val sectionList =
                if (parent?.kind == PlexIds.Kind.SECTION) {
                    sections().filter { it.long("key") == parent.value }
                } else {
                    sectionsForTypes(types)
                }
            val result = mutableListOf<BaseItemDto>()
            sectionList.forEach { section ->
                val key = section.long("key") ?: return@forEach
                val type =
                    when (section.str("type")) {
                        "movie" -> PlexType.MOVIE
                        "show" -> if (types.contains(BaseItemKind.SERIES)) PlexType.SHOW else PlexType.EPISODE
                        "artist" -> PlexType.ALBUM
                        "photo" -> PlexType.PHOTO
                        else -> null
                    }
                val params = mutableMapOf<String, String?>("sort" to "addedAt:desc")
                type?.let { params["type"] = it.toString() }
                if (qBool("isPlayed") == false) params["unwatched"] = "1"
                val fetch = if (type == PlexType.EPISODE) limit * 4 else limit
                val (items, _) = list("/library/sections/$key/all", params, 0, fetch)
                var dtos = toDtos(items)
                if (type == PlexType.EPISODE && qBool("groupItems") != false) {
                    dtos = dtos.distinctBy { it.seriesId ?: it.id }
                }
                result.addAll(dtos.take(limit))
            }
            val sorted = result.sortedByDescending { it.dateCreated }.take(limit)
            return ok(ListSerializer(BaseItemDto.serializer()), sorted)
        }

        fun onDeck(sectionKey: Long?): List<BaseItemDto> {
            val path = if (sectionKey != null) "/library/sections/$sectionKey/onDeck" else "/library/onDeck"
            return toDtos(get(path).arr("Metadata"))
        }

        fun resume(): Response {
            val (start, limit) = page()
            val types = requestedTypes()
            val mediaTypes = qList("mediaTypes").map { it.lowercase() }
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val items =
                onDeck(parent)
                    .filter { (it.userData?.playbackPositionTicks ?: 0) > 0 }
                    .filter { matchesTypes(it, types) }
                    .filter { mediaTypes.isEmpty() || it.mediaType?.serialName?.lowercase() in mediaTypes }
                    .sortedByDescending { it.userData?.lastPlayedDate }
            return result(items.drop(start).let { if (limit != null) it.take(limit) else it }, items.size, start)
        }

        // ---------- shows ----------
        fun shows(s: List<String>): Response {
            val (start, limit) = page()
            return when (s.getOrNull(1)) {
                "nextup" -> nextUp(start, limit)
                "upcoming" -> emptyResult()
                else -> {
                    val seriesKey = PlexIds.decode(segments[1])?.value ?: return error(404, "Not found")
                    when (s.getOrNull(2)) {
                        "seasons" -> {
                            val (items, total) = list("/library/metadata/$seriesKey/children", emptyMap(), 0, null)
                            val dtos = toDtos(items).filter { it.type == BaseItemKind.SEASON }
                            result(dtos, dtos.size.coerceAtMost(total), 0)
                        }

                        "episodes" -> episodes(seriesKey, start, limit)
                        else -> notSupported()
                    }
                }
            }
        }

        fun episodes(
            seriesKey: Long,
            start: Int,
            limit: Int?,
        ): Response {
            val seasonKey = PlexIds.decode(q("seasonId"))?.value
            val seasonNumber = qInt("season")
            val path = if (seasonKey != null) "/library/metadata/$seasonKey/children" else "/library/metadata/$seriesKey/allLeaves"
            var dtos = toDtos(get(path).arr("Metadata")).filter { it.type == BaseItemKind.EPISODE }
            if (seasonKey == null && seasonNumber != null) dtos = dtos.filter { it.parentIndexNumber == seasonNumber }
            if (qBool("isMissing") == true) dtos = emptyList()
            q("startItemId")?.let { startId ->
                val idx = dtos.indexOfFirst { it.id == PlexIds.parse(startId) }
                if (idx >= 0) dtos = dtos.drop(idx)
            }
            q("adjacentTo")?.let { adj ->
                val idx = dtos.indexOfFirst { it.id == PlexIds.parse(adj) }
                if (idx >= 0) dtos = dtos.subList((idx - 1).coerceAtLeast(0), (idx + 2).coerceAtMost(dtos.size))
            }
            val total = dtos.size
            return result(dtos.drop(start).let { if (limit != null) it.take(limit) else it }, total, start)
        }

        fun nextUp(
            start: Int,
            limit: Int?,
        ): Response {
            val seriesKey = PlexIds.decode(q("seriesId"))?.value
            val enableResumable = qBool("enableResumable") ?: true
            if (seriesKey != null) {
                val eps = toDtos(get("/library/metadata/$seriesKey/allLeaves").arr("Metadata")).filter { it.type == BaseItemKind.EPISODE }
                val lastWatched = eps.indexOfLast { it.userData?.played == true }
                val next =
                    eps.drop(lastWatched + 1).firstOrNull { it.userData?.played != true }
                        ?: eps.firstOrNull { (it.userData?.playbackPositionTicks ?: 0) > 0 }
                val list = listOfNotNull(next?.takeIf { lastWatched >= 0 || (it.userData?.playbackPositionTicks ?: 0) > 0 })
                return result(list, list.size, 0)
            }
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val items =
                onDeck(parent)
                    .filter { it.type == BaseItemKind.EPISODE }
                    .filter { enableResumable || (it.userData?.playbackPositionTicks ?: 0) == 0L }
            return result(items.drop(start).let { if (limit != null) it.take(limit) else it }, items.size, start)
        }

        fun similar(itemId: String): Response {
            val key = PlexIds.decode(itemId)?.value ?: return emptyResult()
            val limit = qInt("limit") ?: 12
            return try {
                val items = get("/library/metadata/$key/similar", mapOf("count" to limit.toString())).arr("Metadata")
                result(toDtos(items).take(limit), items.size.coerceAtMost(limit), 0)
            } catch (_: PlexHttpException) {
                emptyResult()
            }
        }

        fun extras(
            itemId: String,
            trailers: Boolean,
        ): Response {
            val key = PlexIds.decode(itemId)?.value ?: return respond(200, "[]")
            val items =
                try {
                    get("/library/metadata/$key/extras").arr("Metadata")
                } catch (_: PlexHttpException) {
                    emptyList()
                }
            val filtered = items.filter { (it.int("extraType") == 1) == trailers }
            return ok(ListSerializer(BaseItemDto.serializer()), toDtos(filtered))
        }

        fun themeSongs(itemId: String): Response {
            val decoded = PlexIds.decode(itemId)
            val uuid = PlexIds.parse(itemId)
            val meta = decoded?.takeIf { it.kind == PlexIds.Kind.ITEM }?.let { metadata(it.value, false) }
            val theme = meta?.let { it.str("theme") ?: it.str("parentTheme") ?: it.str("grandparentTheme") }
            val items =
                if (theme != null && decoded != null) {
                    listOf(
                        BaseItemDto(
                            id = PlexIds.encode(PlexIds.Kind.THEME, decoded.value),
                            type = BaseItemKind.AUDIO,
                            name = "Theme",
                            serverId = serverIdStr,
                            mediaType = org.jellyfin.sdk.model.api.MediaType.AUDIO,
                            extraType = org.jellyfin.sdk.model.api.ExtraType.THEME_SONG,
                        ),
                    )
                } else {
                    emptyList()
                }
            return ok(ThemeMediaResult.serializer(), ThemeMediaResult(items, items.size, 0, uuid ?: UUID(0, 0)))
        }

        fun ancestors(itemId: String): Response {
            val key = PlexIds.decode(itemId)?.value ?: return respond(200, "[]")
            val meta = metadata(key, false) ?: return respond(200, "[]")
            val keys = listOfNotNull(meta.long("parentRatingKey"), meta.long("grandparentRatingKey"))
            val dtos = fetchByRatingKeys(keys).toMutableList()
            meta.long("librarySectionID")?.let { sectionDto(it)?.let(dtos::add) }
            return ok(ListSerializer(BaseItemDto.serializer()), dtos)
        }

        fun instantMix(itemId: String): Response {
            val key = PlexIds.decode(itemId)?.value ?: return emptyResult()
            val limit = qInt("limit") ?: 100
            val meta = metadata(key, false) ?: return emptyResult()
            val leaves =
                when (meta.str("type")) {
                    "artist", "album" -> get("/library/metadata/$key/allLeaves").arr("Metadata")
                    "playlist" -> get("/playlists/$key/items").arr("Metadata")
                    else -> listOf(meta)
                }
            val dtos = toDtos(leaves.shuffled().take(limit))
            return result(dtos, dtos.size, 0)
        }

        fun deleteItem(itemId: String): Response {
            val key = PlexIds.decode(itemId)?.value ?: return error(404, "Not found")
            return if (typeOf(key) == "playlist") {
                send("DELETE", "/playlists/$key")
                noContent()
            } else {
                error(403, "Deleting media is not supported for Plex servers")
            }
        }

        // ---------- filters, genres, studios, artists ----------
        fun genres(): Response {
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val types = requestedTypes()
            val sectionList = if (parent != null) sections().filter { it.long("key") == parent } else sectionsForTypes(types)
            val dtos =
                sectionList
                    .flatMap { section ->
                        val key = section.long("key") ?: return@flatMap emptyList()
                        val params = mutableMapOf<String, String?>()
                        if (section.str("type") == "show") params["type"] = PlexType.SHOW.toString()
                        try {
                            get("/library/sections/$key/genre", params).arr("Directory").mapNotNull { dir ->
                                val name = dir.str("title") ?: return@mapNotNull null
                                val tagId = tagIdOf(dir) ?: PlexIds.hash(name)
                                val id = PlexIds.encode(PlexIds.Kind.GENRE, tagId, key.toInt())
                                store.rememberName(id, name, null)
                                mapper.tagItem(id, name, BaseItemKind.GENRE)
                            }
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error fetching genres for %s", key)
                            emptyList()
                        }
                    }.distinctBy { it.name?.lowercase() }
                    .sortedBy { it.name?.lowercase() }
            val (start, limit) = page()
            val term = q("searchTerm")?.lowercase()
            val filtered = if (term != null) dtos.filter { it.name?.lowercase()?.contains(term) == true } else dtos
            return result(filtered.drop(start).let { if (limit != null) it.take(limit) else it }, filtered.size, start)
        }

        fun studios(): Response {
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val sectionList = if (parent != null) sections().filter { it.long("key") == parent } else sectionsForTypes(requestedTypes())
            val dtos =
                sectionList
                    .flatMap { section ->
                        val key = section.long("key") ?: return@flatMap emptyList()
                        try {
                            get("/library/sections/$key/studio").arr("Directory").mapNotNull { dir ->
                                val name = dir.str("title") ?: return@mapNotNull null
                                val id = PlexIds.encode(PlexIds.Kind.STUDIO, PlexIds.hash(name), key.toInt())
                                store.rememberName(id, name, null)
                                mapper.tagItem(id, name, BaseItemKind.STUDIO)
                            }
                        } catch (ex: Exception) {
                            emptyList()
                        }
                    }.distinctBy { it.name?.lowercase() }
                    .sortedBy { it.name?.lowercase() }
            val (start, limit) = page()
            return result(dtos.drop(start).let { if (limit != null) it.take(limit) else it }, dtos.size, start)
        }

        fun artists(s: List<String>): Response {
            val (start, limit) = page()
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val sectionList = if (parent != null) listOf(parent) else sections().filter { it.str("type") == "artist" }.mapNotNull { it.long("key") }
            if (sectionList.size == 1) {
                val params = filterParams(sectionList.first())
                params["type"] = PlexType.ARTIST.toString()
                val (items, total) = list("/library/sections/${sectionList.first()}/all", params, start, limit)
                return result(toDtos(items), total, start)
            }
            val all =
                sectionList.flatMap { key ->
                    val params = filterParams(key)
                    params["type"] = PlexType.ARTIST.toString()
                    list("/library/sections/$key/all", params, 0, (limit ?: 100) + start).first
                }
            val dtos = sortClientSide(toDtos(all))
            return result(dtos.drop(start).let { if (limit != null) it.take(limit) else it }, dtos.size, start)
        }

        fun filters(): Response {
            val parent = PlexIds.decode(q("parentId"))?.takeIf { it.kind == PlexIds.Kind.SECTION }?.value
            val sectionList = if (parent != null) listOf(parent) else sectionsForTypes(requestedTypes()).mapNotNull { it.long("key") }
            val genres = mutableSetOf<String>()
            val years = mutableSetOf<Int>()
            val ratings = mutableSetOf<String>()
            sectionList.forEach { key ->
                try {
                    get("/library/sections/$key/genre").arr("Directory").mapNotNullTo(genres) { it.str("title") }
                    get("/library/sections/$key/year").arr("Directory").mapNotNullTo(years) { it.str("title")?.toIntOrNull() }
                    get("/library/sections/$key/contentRating").arr("Directory").mapNotNullTo(ratings) { it.str("title") }
                } catch (ex: Exception) {
                    Timber.w(ex, "Error fetching filters for section %s", key)
                }
            }
            if (segments.getOrNull(1)?.equals("Filters2", true) == true) {
                val genreItems =
                    genres.sorted().map {
                        val id = PlexIds.encode(PlexIds.Kind.GENRE, PlexIds.hash(it), (sectionList.firstOrNull() ?: 0L).toInt())
                        store.rememberName(id, it, null)
                        org.jellyfin.sdk.model.api.NameGuidPair(it, id)
                    }
                return ok(
                    org.jellyfin.sdk.model.api.QueryFilters.serializer(),
                    org.jellyfin.sdk.model.api.QueryFilters(genres = genreItems, tags = emptyList()),
                )
            }
            return ok(
                QueryFiltersLegacy.serializer(),
                QueryFiltersLegacy(
                    genres = genres.sorted(),
                    tags = emptyList(),
                    officialRatings = ratings.sorted(),
                    years = years.sortedDescending(),
                ),
            )
        }

        fun mediaSegments(s: List<String>): Response {
            val itemId = segments.getOrNull(1) ?: return notSupported()
            val key = PlexIds.decode(itemId)?.value
            val uuid = PlexIds.parse(itemId)
            val segs =
                if (key != null && uuid != null) {
                    metadata(key)?.let { PlexPlayback.segments(it, uuid) }.orEmpty()
                } else {
                    emptyList()
                }
            return ok(MediaSegmentDtoQueryResult.serializer(), MediaSegmentDtoQueryResult(segs, segs.size, 0))
        }

        fun displayPreferences(s: List<String>): Response {
            if (method != "GET") return noContent()
            val id = segments.getOrNull(1) ?: "default"
            return ok(
                DisplayPreferencesDto.serializer(),
                DisplayPreferencesDto(
                    id = id,
                    sortBy = "SortName",
                    rememberIndexing = false,
                    primaryImageHeight = 0,
                    primaryImageWidth = 0,
                    customPrefs = emptyMap(),
                    scrollDirection = ScrollDirection.HORIZONTAL,
                    showBackdrop = true,
                    rememberSorting = false,
                    sortOrder = SortOrder.ASCENDING,
                    showSidebar = false,
                    client = q("client") ?: "emby",
                ),
            )
        }

        // ---------- user data ----------
        fun userDataFor(itemId: String): UserItemDataDto? {
            val key = PlexIds.decode(itemId)?.value ?: return null
            val meta = metadata(key, false) ?: return null
            return mapper.item(meta).userData
        }

        fun userDataResponse(itemId: String): Response =
            userDataFor(itemId)?.let { ok(UserItemDataDto.serializer(), it) } ?: error(404, "Not found")

        fun played(s: List<String>): Response {
            val itemId = segments.getOrNull(1) ?: return notSupported()
            val key = PlexIds.decode(itemId)?.value ?: return error(404, "Not found")
            val path = if (method == "DELETE") "/:/unscrobble" else "/:/scrobble"
            send("GET", path, mapOf("key" to key.toString(), "identifier" to "com.plexapp.plugins.library"))
            return userDataResponse(itemId)
        }

        fun favorite(s: List<String>): Response {
            val itemId = segments.getOrNull(1) ?: return notSupported()
            val key = PlexIds.decode(itemId)?.value ?: return error(404, "Not found")
            store.setFavorite(base, key, method != "DELETE")
            return userDataResponse(itemId)
        }

        // ---------- images ----------
        fun image(
            itemId: String,
            typeName: String?,
            indexStr: String?,
        ): Response {
            val decoded = PlexIds.decode(itemId) ?: return error(404, "Not found")
            val uuid = PlexIds.parse(itemId)!!
            val type = ImageType.entries.firstOrNull { it.serialName.equals(typeName, true) } ?: ImageType.PRIMARY
            val tag = q("tag")
            val candidates = mutableListOf<String>()
            when (decoded.kind) {
                PlexIds.Kind.ITEM -> {
                    val rk = decoded.value
                    val ts = tag?.takeIf { it.all(Char::isDigit) }
                    fun withTs(kind: String) = if (ts != null) "/library/metadata/$rk/$kind/$ts" else "/library/metadata/$rk/$kind"
                    when (type) {
                        ImageType.PRIMARY -> {
                            candidates.add(withTs("thumb"))
                            candidates.add("/library/metadata/$rk/composite/${ts ?: "1"}")
                        }

                        ImageType.BACKDROP, ImageType.ART -> candidates.add(withTs("art"))

                        ImageType.THUMB -> {
                            candidates.add(withTs("art"))
                            candidates.add(withTs("thumb"))
                        }

                        ImageType.LOGO -> candidates.add("/library/metadata/$rk/clearLogo")

                        ImageType.BANNER -> candidates.add(withTs("banner"))

                        ImageType.CHAPTER -> {
                            val idx = indexStr?.toIntOrNull() ?: 0
                            metadata(rk)?.let { meta ->
                                meta.arr("Chapter").getOrNull(idx)?.str("thumb")?.let(candidates::add)
                            }
                        }

                        else -> candidates.add(withTs("thumb"))
                    }
                }

                PlexIds.Kind.SECTION -> {
                    sections().firstOrNull { it.long("key") == decoded.value }?.let { dir ->
                        (if (type == ImageType.PRIMARY) dir.str("thumb") ?: dir.str("art") else dir.str("art"))?.let(candidates::add)
                    }
                }

                PlexIds.Kind.PERSON -> store.name(uuid)?.thumb?.let(candidates::add)

                else -> Unit
            }
            if (candidates.isEmpty()) {
                Timber.d("Plex image %s for %s: no candidates", type, decoded)
                return error(404, "No image")
            }
            val width = qInt("fillWidth") ?: qInt("maxWidth") ?: qInt("width")
            val height = qInt("fillHeight") ?: qInt("maxHeight") ?: qInt("height")
            var last: Response? = null
            for (path in candidates) {
                last?.close()
                val response =
                    if (width != null || height != null) {
                        // Plex's transcoder needs both dimensions. If only one is requested, use a large box for the
                        // other and fit inside it (no minSize), so the requested dimension is what limits the size.
                        val bothGiven = width != null && height != null
                        val w = width ?: (height!! * 4)
                        val h = height ?: (width!! * 4)
                        val params =
                            buildMap {
                                put("url", path)
                                put("width", w.toString())
                                put("height", h.toString())
                                if (bothGiven) put("minSize", "1")
                                put("upscale", "1")
                                q("quality")?.let { put("quality", it) }
                            }
                        passthrough("/photo/:/transcode", null, params)
                    } else if (path.startsWith("http")) {
                        passthrough("/photo/:/transcode", null, mapOf("url" to path, "width" to "600", "height" to "900", "minSize" to "1"))
                    } else {
                        passthrough(path, null)
                    }
                Timber.d("Plex image %s %s w=%s h=%s q=%s -> %s", type, path, width, height, q("quality"), response.code)
                if (response.isSuccessful) return response
                last = response
            }
            return last ?: error(404, "No image")
        }

        // ---------- streams ----------
        fun partKeyFor(
            itemId: String,
            mediaSourceId: String?,
        ): String? {
            PlexPlayback.parseMediaSourceId(mediaSourceId)?.second?.let { partId ->
                PlexSessionCache.partKeys[partId]?.let { return it }
            }
            val decoded = PlexIds.decode(itemId) ?: return null
            if (decoded.kind == PlexIds.Kind.THEME) {
                val meta = metadata(decoded.value, false) ?: return null
                return meta.str("theme") ?: meta.str("parentTheme") ?: meta.str("grandparentTheme")
            }
            val meta = metadata(decoded.value, false) ?: return null
            val parsed = PlexPlayback.parseMediaSourceId(mediaSourceId)
            val media = meta.arr("Media").firstOrNull { parsed == null || it.long("id") == parsed.first } ?: meta.arr("Media").firstOrNull()
            val part = media?.arr("Part")?.firstOrNull() ?: return null
            val key = part.str("key") ?: return null
            part.long("id")?.let { PlexSessionCache.partKeys[it] = key }
            return key
        }

        fun videos(s: List<String>): Response {
            val itemId = segments.getOrNull(1) ?: return notSupported()
            return when {
                s.getOrNull(2)?.startsWith("stream") == true -> {
                    val key = partKeyFor(itemId, q("mediaSourceId")) ?: return error(404, "Not found")
                    passthrough(key, null)
                }

                s.getOrNull(2) == "additionalparts" -> emptyResult()

                s.getOrNull(2) == "trickplay" -> error(404, "Not found")

                s.getOrNull(3) == "subtitles" -> {
                    // /Videos/{id}/{mediaSourceId}/Subtitles/{index}/...
                    val idx = segments.getOrNull(4)?.toIntOrNull() ?: return error(404, "Not found")
                    val key = PlexIds.decode(itemId)?.value ?: return error(404, "Not found")
                    val meta = metadata(key) ?: return error(404, "Not found")
                    val parsed = PlexPlayback.parseMediaSourceId(segments.getOrNull(2))
                    val media = meta.arr("Media").firstOrNull { parsed == null || it.long("id") == parsed.first } ?: return error(404, "Not found")
                    val part = media.arr("Part").firstOrNull() ?: return error(404, "Not found")
                    val stream = PlexPlayback.indexStreams(part).firstOrNull { it.index == idx } ?: return error(404, "Not found")
                    val streamKey = stream.stream.str("key") ?: "/library/streams/${stream.plexId}"
                    passthrough(streamKey, null)
                }

                else -> notSupported()
            }
        }

        fun audio(s: List<String>): Response {
            val itemId = segments.getOrNull(1) ?: return notSupported()
            return when (s.getOrNull(2)) {
                "lyrics" -> error(404, "Not found")
                else -> {
                    val key = partKeyFor(itemId, q("mediaSourceId")) ?: return error(404, "Not found")
                    passthrough(key, null)
                }
            }
        }

        fun download(itemId: String): Response {
            val decoded = PlexIds.decode(itemId) ?: return error(404, "Not found")
            val meta = metadata(decoded.value, false) ?: return error(404, "Not found")
            val key = meta.arr("Media").firstOrNull()?.arr("Part")?.firstOrNull()?.str("key") ?: return error(404, "Not found")
            return passthrough(key, null)
        }

        // ---------- playback ----------
        fun playbackInfo(itemId: String): Response {
            val decoded = PlexIds.decode(itemId) ?: return error(404, "Not found")
            val dto =
                if (bodyText.isNotBlank()) {
                    json.decodeFromString(PlaybackInfoDto.serializer(), bodyText)
                } else {
                    null
                }
            val meta = metadata(decoded.value) ?: return error(404, "Not found")
            val ratingKey = decoded.value
            val playSessionId = UUID.randomUUID().toString().replace("-", "")
            val mediaSourceId = dto?.mediaSourceId ?: q("mediaSourceId")
            val parsed = PlexPlayback.parseMediaSourceId(mediaSourceId)
            val mediaList = meta.arr("Media")
            val mediaIndex = mediaList.indexOfFirst { parsed == null || it.long("id") == parsed.first }.coerceAtLeast(0)
            val media = mediaList.getOrNull(mediaIndex) ?: return error(404, "No media")
            val part = media.arr("Part").firstOrNull() ?: return error(404, "No media")
            val isAudio = meta.str("type") == "track"
            val container = PlexPlayback.normalizeContainer(part.str("container") ?: media.str("container"))
            val videoCodec = PlexPlayback.normalizeCodec(media.str("videoCodec"))
            val indexed = PlexPlayback.indexStreams(part)
            val audioIndex = dto?.audioStreamIndex ?: qInt("audioStreamIndex")
            val subtitleIndex = dto?.subtitleStreamIndex ?: qInt("subtitleStreamIndex")
            val selectedAudio = indexed.firstOrNull { it.index == audioIndex && it.stream.int("streamType") == 2 }
            val audioCodec = PlexPlayback.normalizeCodec(selectedAudio?.stream?.str("codec") ?: media.str("audioCodec"))
            val bitrate = media.long("bitrate")?.let { it * 1000 }
            val maxBitrate = dto?.maxStreamingBitrate?.toLong() ?: q("maxStreamingBitrate")?.toLongOrNull()
            val directPlay =
                (dto?.enableDirectPlay ?: true) &&
                    (maxBitrate == null || bitrate == null || bitrate <= maxBitrate) &&
                    PlexPlayback.canDirectPlay(dto?.deviceProfile, container, videoCodec, audioCodec, isAudio)

            val transcodingUrl =
                if (directPlay) {
                    null
                } else {
                    // Tell Plex which streams to use for the transcode
                    val partId = part.long("id")
                    val audioId = selectedAudio?.plexId
                    val subtitle = indexed.firstOrNull { it.index == subtitleIndex && it.stream.int("streamType") == 3 }
                    if (partId != null) {
                        try {
                            send(
                                "PUT",
                                "/library/parts/$partId",
                                buildMap {
                                    audioId?.let { put("audioStreamID", it.toString()) }
                                    put("subtitleStreamID", (subtitle?.plexId ?: 0L).toString())
                                    put("allParts", "1")
                                },
                            )
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error setting streams")
                        }
                    }
                    val session = UUID.randomUUID().toString()
                    PlexSessionCache.transcodeSessions[playSessionId] = session
                    val params =
                        linkedMapOf(
                            "path" to "/library/metadata/$ratingKey",
                            "mediaIndex" to mediaIndex.toString(),
                            "partIndex" to "0",
                            "protocol" to "hls",
                            "fastSeek" to "1",
                            "directPlay" to "0",
                            "directStream" to if (dto?.allowVideoStreamCopy == false) "0" else "1",
                            "directStreamAudio" to if (dto?.allowAudioStreamCopy == false) "0" else "1",
                            "videoQuality" to "100",
                            "maxVideoBitrate" to (maxBitrate?.let { (it / 1000).toString() } ?: "200000"),
                            "subtitleSize" to "100",
                            "audioBoost" to "100",
                            "location" to "lan",
                            "subtitles" to if (subtitle != null) "burn" else "none",
                            "copyts" to "1",
                            "session" to session,
                            "X-Plex-Session-Identifier" to session,
                            "X-Plex-Client-Identifier" to client.clientInfo.clientIdentifier,
                            "X-Plex-Product" to client.clientInfo.product,
                            "X-Plex-Version" to client.clientInfo.version,
                            "X-Plex-Platform" to "Chrome",
                            "X-Plex-Device" to client.clientInfo.device,
                            "X-Plex-Device-Name" to client.clientInfo.deviceName,
                        )
                    "/video/:/transcode/universal/start.m3u8?" +
                        params.entries.joinToString("&") { (k, v) ->
                            java.net.URLEncoder.encode(k, "UTF-8") + "=" + java.net.URLEncoder.encode(v, "UTF-8")
                        }
                }
            val sources =
                mediaList.mapIndexedNotNull { i, m ->
                    if (i == mediaIndex) {
                        PlexPlayback.mediaSourceInfo(meta, m, directPlay, transcodingUrl)
                    } else {
                        null
                    }
                }
            val response =
                PlaybackInfoResponse(
                    mediaSources = sources.map { applySelectedIndexes(audioIndex, subtitleIndex, it) },
                    playSessionId = playSessionId,
                )
            return ok(PlaybackInfoResponse.serializer(), response)
        }

        private fun applySelectedIndexes(
            audioIndex: Int?,
            subtitleIndex: Int?,
            source: MediaSourceInfo,
        ): MediaSourceInfo =
            source.copy(
                defaultAudioStreamIndex = audioIndex ?: source.defaultAudioStreamIndex,
                defaultSubtitleStreamIndex = subtitleIndex ?: source.defaultSubtitleStreamIndex,
            )

        fun sessions(s: List<String>): Response {
            if (method != "POST") return noContent()
            when (s.getOrNull(1)) {
                "playing" -> {
                    val state: String
                    val itemId: UUID?
                    val positionTicks: Long?
                    var stopSession: String? = null
                    when (s.getOrNull(2)) {
                        null -> {
                            val info = json.decodeFromString(PlaybackStartInfo.serializer(), bodyText)
                            state = if (info.isPaused) "paused" else "playing"
                            itemId = info.itemId
                            positionTicks = info.positionTicks
                        }

                        "progress" -> {
                            val info = json.decodeFromString(PlaybackProgressInfo.serializer(), bodyText)
                            state = if (info.isPaused) "paused" else "playing"
                            itemId = info.itemId
                            positionTicks = info.positionTicks
                        }

                        "stopped" -> {
                            val info = json.decodeFromString(PlaybackStopInfo.serializer(), bodyText)
                            state = "stopped"
                            itemId = info.itemId
                            positionTicks = info.positionTicks
                            stopSession = info.playSessionId?.let { PlexSessionCache.transcodeSessions.remove(it) }
                        }

                        else -> return noContent()
                    }
                    val decoded = itemId?.let(PlexIds::decode)
                    if (decoded?.kind == PlexIds.Kind.ITEM) {
                        val rk = decoded.value
                        val duration = PlexSessionCache.durations[rk] ?: metadata(rk, false)?.long("duration")
                        val time = (positionTicks ?: 0L) / TICKS_PER_MS
                        try {
                            send(
                                "GET",
                                "/:/timeline",
                                buildMap {
                                    put("ratingKey", rk.toString())
                                    put("key", "/library/metadata/$rk")
                                    put("state", state)
                                    put("time", time.toString())
                                    put("playbackTime", time.toString())
                                    duration?.let { put("duration", it.toString()) }
                                    put("identifier", "com.plexapp.plugins.library")
                                },
                            )
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error reporting timeline to Plex")
                        }
                    }
                    stopSession?.let {
                        try {
                            send("GET", "/video/:/transcode/universal/stop", mapOf("session" to it))
                        } catch (ex: Exception) {
                            Timber.w(ex, "Error stopping transcode session")
                        }
                    }
                }

                else -> Unit
            }
            return noContent()
        }

        // ---------- playlists ----------
        fun playlists(s: List<String>): Response {
            val playlistId = segments.getOrNull(1)
            if (playlistId == null) {
                return if (method == "POST") createPlaylist() else crossSectionItems(listOf(BaseItemKind.PLAYLIST), page().first, page().second)
            }
            val key = PlexIds.decode(playlistId)?.value ?: return error(404, "Not found")
            return when (s.getOrNull(2)) {
                null -> {
                    if (method == "GET") {
                        val items = get("/playlists/$key/items").arr("Metadata")
                        val ids = items.mapNotNull { it.long("ratingKey")?.let(PlexIds::item)?.toString() }
                        respond(200, """{"OpenAccess":false,"Shares":[],"ItemIds":[${ids.joinToString(",") { "\"$it\"" }}]}""")
                    } else {
                        q("name")?.let { send("PUT", "/playlists/$key", mapOf("title" to it)) }
                        noContent()
                    }
                }

                "items" -> {
                    when {
                        s.getOrNull(4) == "move" -> {
                            val entryId = segments[3]
                            val newIndex = segments.getOrNull(5)?.toIntOrNull() ?: 0
                            val items = get("/playlists/$key/items").arr("Metadata").filter { it.str("playlistItemID") != entryId }
                            val after = if (newIndex > 0) items.getOrNull(newIndex - 1)?.str("playlistItemID") else null
                            send("PUT", "/playlists/$key/items/$entryId/move", mapOf("after" to after))
                            noContent()
                        }

                        method == "POST" -> {
                            val keys = qList("ids").mapNotNull { PlexIds.decode(it)?.value }
                            if (keys.isNotEmpty()) {
                                send("PUT", "/playlists/$key/items", mapOf("uri" to libraryUri(keys)))
                            }
                            noContent()
                        }

                        method == "DELETE" -> {
                            qList("entryIds").forEach { entry -> send("DELETE", "/playlists/$key/items/$entry") }
                            noContent()
                        }

                        else -> {
                            val (start, limit) = page()
                            val (items, total) = list("/playlists/$key/items", emptyMap(), start, limit)
                            result(toDtos(items), total, start)
                        }
                    }
                }

                "users" -> {
                    val meta = metadata(key, false)
                    val canEdit = meta?.bool("smart") != true
                    val userId = segments.getOrNull(3)?.let(PlexIds::parse) ?: currentUser().id
                    if (segments.size > 3) {
                        ok(PlaylistUserPermissions.serializer(), PlaylistUserPermissions(userId, canEdit))
                    } else {
                        ok(ListSerializer(PlaylistUserPermissions.serializer()), listOf(PlaylistUserPermissions(userId, canEdit)))
                    }
                }

                else -> notSupported()
            }
        }

        fun libraryUri(keys: List<Long>): String = "server://${machineId()}/com.plexapp.plugins.library/library/metadata/${keys.joinToString(",")}"

        fun createPlaylist(): Response {
            val dto =
                if (bodyText.isNotBlank()) {
                    json.decodeFromString(CreatePlaylistDto.serializer(), bodyText)
                } else {
                    null
                }
            val name = dto?.name ?: q("name") ?: "Playlist"
            val keys = (dto?.ids?.map { it.toString() } ?: qList("ids")).mapNotNull { PlexIds.decode(it)?.value }
            val type =
                when ((dto?.mediaType?.serialName ?: q("mediaType"))?.lowercase()) {
                    "audio" -> "audio"
                    "photo" -> "photo"
                    else -> "video"
                }
            val created =
                parsePlexContainer(
                    send(
                        "POST",
                        "/playlists",
                        mapOf(
                            "type" to type,
                            "title" to name,
                            "smart" to "0",
                            "uri" to if (keys.isNotEmpty()) libraryUri(keys) else "server://${machineId()}/com.plexapp.plugins.library",
                        ),
                    ),
                ).arr("Metadata").firstOrNull()
            val id = created?.long("ratingKey")?.let(PlexIds::item)?.toString()?.replace("-", "") ?: ""
            return ok(PlaylistCreationResult.serializer(), PlaylistCreationResult(id))
        }
    }

    companion object {
        /** The Jellyfin version reported for Plex servers, chosen to enable the expected API behaviors in the app */
        private val PLAYABLE_TYPES = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.VIDEO, BaseItemKind.MUSIC_VIDEO)

        const val PLEX_REPORTED_VERSION = "10.11.6"

        /** Plex tag IDs are much smaller than this, larger values are hashes of names */
        private const val MAX_TAG_ID = 1L shl 40

        @Volatile
        var instance: PlexJellyfinShim? = null
            private set

        /** Convert a synthetic Plex URL into a real one for consumers outside of OkHttp, returns other URLs unchanged */
        fun resolveExternal(url: String?): String? {
            if (url == null || !PlexUrls.isPlexUrl(url)) return url
            return instance?.resolveExternalUrl(url) ?: url
        }
    }
}
