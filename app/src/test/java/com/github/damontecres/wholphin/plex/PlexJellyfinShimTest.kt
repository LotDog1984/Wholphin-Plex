package com.github.damontecres.wholphin.plex

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.api.client.extensions.showApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.api.client.extensions.userViewApi
import org.jellyfin.sdk.api.client.extensions.videoApi
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.createJellyfin
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.Collections

/**
 * Runs the real Jellyfin SDK against a fake Plex server through [PlexJellyfinShim]
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class PlexJellyfinShimTest {
    private lateinit var server: HttpServer
    private lateinit var shim: PlexJellyfinShim
    private lateinit var okHttp: OkHttpClient
    private lateinit var api: ApiClient
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val tokens: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    private val routes =
        mapOf(
            "/identity" to """{"MediaContainer":{"machineIdentifier":"abc123","version":"1.41.0"}}""",
            "/" to """{"MediaContainer":{"friendlyName":"Test Plex"}}""",
            "/library/sections" to
                """{"MediaContainer":{"size":2,"Directory":[
                {"key":"1","type":"movie","title":"Movies","art":"/:/resources/movie-fanart.jpg"},
                {"key":"2","type":"show","title":"TV Shows"}]}}""",
            "/playlists" to """{"MediaContainer":{"size":0,"totalSize":0}}""",
            "/library/sections/1/all" to """{"MediaContainer":{"size":1,"totalSize":42,"Metadata":[$MOVIE]}}""",
            "/library/metadata/100" to """{"MediaContainer":{"size":1,"Metadata":[$MOVIE]}}""",
            "/library/metadata/200" to """{"MediaContainer":{"size":1,"Metadata":[$SHOW]}}""",
            "/library/metadata/200/children" to """{"MediaContainer":{"size":1,"Metadata":[$SEASON]}}""",
            "/library/metadata/201/children" to """{"MediaContainer":{"size":2,"Metadata":[$EPISODE1,$EPISODE2]}}""",
            "/library/metadata/301,302" to """{"MediaContainer":{"size":2,"Metadata":[${withMedia(EPISODE1, 601)},${withMedia(EPISODE2, 602)}]}}""",
            "/library/metadata/200/allLeaves" to """{"MediaContainer":{"size":2,"Metadata":[$EPISODE1,$EPISODE2]}}""",
            "/library/onDeck" to """{"MediaContainer":{"size":1,"Metadata":[$EPISODE2]}}""",
            "/:/timeline" to "",
            "/:/scrobble" to "",
            "/photo/:/transcode" to "IMAGE",
            "/library/parts/500/1700000000/file.mkv" to "VIDEO",
        )

    @Before
    fun setup() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requests.add(exchange.requestURI.toString())
            tokens.add(exchange.requestHeaders.getFirst("X-Plex-Token") ?: Regex("X-Plex-Token=([^&]+)").find(exchange.requestURI.rawQuery ?: "")?.groupValues?.get(1))
            val body = routes[path]
            val bytes = (body ?: "not found").toByteArray()
            exchange.responseHeaders.add("Content-Type", if (body?.startsWith("{") == true) "application/json" else "application/octet-stream")
            exchange.sendResponseHeaders(if (body != null) 200 else 404, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()

        shim = PlexJellyfinShim(RuntimeEnvironment.getApplication(), "test-client", "Test Device")
        okHttp = OkHttpClient.Builder().addInterceptor(shim).build()
        val jellyfin =
            createJellyfin {
                context = RuntimeEnvironment.getApplication()
                clientInfo = ClientInfo("Wholphin", "1.0")
                deviceInfo = DeviceInfo("test-client", "Test Device")
                apiClientFactory = OkHttpFactory(okHttp)
            }
        val realUrl = "http://127.0.0.1:${server.address.port}"
        api = jellyfin.createApi(baseUrl = PlexUrls.syntheticBaseUrl(realUrl), accessToken = "secret-token")
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `synthetic urls round trip`() {
        val url = PlexUrls.syntheticBaseUrl("https://10-0-0-1.abc.plex.direct:32400/")
        assertTrue(PlexUrls.isPlexUrl(url))
        assertEquals("https://10-0-0-1.abc.plex.direct:32400", PlexUrls.realBaseUrl(url))
        assertFalse(PlexUrls.isPlexUrl("http://192.168.1.2:8096"))
    }

    @Test
    fun `ids round trip`() {
        val id = PlexIds.item(12345L)
        val decoded = PlexIds.decode(id.toString().replace("-", ""))!!
        assertEquals(PlexIds.Kind.ITEM, decoded.kind)
        assertEquals(12345L, decoded.value)
        val genre = PlexIds.encode(PlexIds.Kind.GENRE, 77, 3)
        assertEquals(3, PlexIds.decode(genre)!!.aux)
    }

    @Test
    fun `server and user info`() =
        runTest {
            val info by api.systemApi.getPublicSystemInfo()
            assertEquals("Test Plex", info.serverName)
            assertEquals(PlexJellyfinShim.PLEX_REPORTED_VERSION, info.version)
            assertEquals(PlexIds.serverId("abc123").toString().replace("-", ""), info.id)

            val user by api.userApi.getCurrentUser()
            assertNotNull(user.id)
            assertTrue(tokens.contains("secret-token"))
        }

    @Test
    fun `libraries and items`() =
        runTest {
            val views by api.userViewApi.getUserViews()
            assertEquals(2, views.items.size)
            assertEquals(CollectionType.MOVIES, views.items[0].collectionType)
            assertEquals(CollectionType.TVSHOWS, views.items[1].collectionType)

            val movies by api.libraryApi.getItems(
                parentId = views.items[0].id,
                includeItemTypes = listOf(BaseItemKind.MOVIE),
                startIndex = 0,
                limit = 20,
            )
            assertEquals(42, movies.totalRecordCount)
            val movie = movies.items.single()
            assertEquals("Test Movie", movie.name)
            assertEquals(BaseItemKind.MOVIE, movie.type)
            assertEquals(2010, movie.productionYear)
            assertEquals(7_200_000L * 10_000, movie.runTimeTicks)
            assertEquals(60_000L * 10_000, movie.userData!!.playbackPositionTicks)
            assertTrue(requests.any { it.startsWith("/library/sections/1/all") && it.contains("type=1") })

            val detail by api.libraryApi.getItem(movie.id)
            val source = detail.mediaSources!!.single()
            assertEquals("mkv", source.container)
            val streams = source.mediaStreams!!
            assertEquals(MediaStreamType.VIDEO, streams[0].type)
            assertEquals("hevc", streams[0].codec)
            assertEquals("dts", streams.first { it.type == MediaStreamType.AUDIO }.codec)
            val external = streams.first { it.isExternal }
            assertEquals("/library/streams/903", external.deliveryUrl)
            assertEquals(3, external.index)
            assertEquals("Actor One", detail.people!!.first().name)
            assertEquals(listOf("Action"), detail.genres)
            assertEquals(1, detail.chapters!!.size)
        }

    @Test
    fun `shows seasons episodes and next up`() =
        runTest {
            val seriesId = PlexIds.item(200L)
            val seasons by api.showApi.getSeasons(seriesId)
            assertEquals(BaseItemKind.SEASON, seasons.items.single().type)

            val episodes by api.showApi.getEpisodes(seriesId, seasonId = seasons.items.single().id)
            assertEquals(2, episodes.items.size)
            assertEquals(seriesId, episodes.items[0].seriesId)
            assertTrue(episodes.items[0].userData!!.played)

            // Lists only get streams when media sources are asked for, then they're fetched in one batch request
            assertEquals(null, episodes.items[0].mediaSources)
            val withSources by api.showApi.getEpisodes(
                seriesId,
                seasonId = seasons.items.single().id,
                fields = listOf(ItemFields.MEDIA_SOURCES),
            )
            val audio = withSources.items[1].mediaSources!!.single().mediaStreams!!.single { it.type == MediaStreamType.AUDIO }
            assertEquals("ac3", audio.codec)
            assertEquals(6, audio.channels)
            assertEquals(1, requests.count { it.startsWith("/library/metadata/301,302") })

            val nextUp by api.showApi.getNextUp()
            assertEquals("Episode 2", nextUp.items.single().name)
        }

    @Test
    fun `playback info, progress, played and images`() =
        runTest {
            val movieId = PlexIds.item(100L)
            val playback by api.mediaInfoApi.getPostedPlaybackInfo(movieId, PlaybackInfoDto(enableDirectPlay = true))
            val source = playback.mediaSources.single()
            assertTrue("directPlay", source.supportsDirectPlay)

            // The stream URL is served by the Plex part file
            val streamUrl = api.videoApi.getVideoStreamUrl(movieId, mediaSourceId = source.id, static = true)
            val streamBody =
                okHttp.newCall(Request.Builder().url(streamUrl).build()).execute().use { it.body.string() }
            assertEquals("VIDEO", streamBody)

            // MPV/external players get a real URL
            val resolved = PlexJellyfinShim.resolveExternal(streamUrl)!!
            assertTrue(resolved, resolved.startsWith("http://127.0.0.1:${server.address.port}/library/parts/500/"))
            assertTrue(resolved, resolved.contains("X-Plex-Token=secret-token"))

            // Transcoding when direct play is disabled
            val transcode by api.mediaInfoApi.getPostedPlaybackInfo(movieId, PlaybackInfoDto(enableDirectPlay = false))
            assertFalse("transcode directPlay", transcode.mediaSources.single().supportsDirectPlay)
            assertTrue(transcode.mediaSources.single().transcodingUrl!!, transcode.mediaSources.single().transcodingUrl!!.startsWith("/video/:/transcode/universal/start.m3u8"))

            api.sessionApi.reportPlaybackProgress(
                PlaybackProgressInfo(
                    canSeek = true,
                    itemId = movieId,
                    isPaused = false,
                    isMuted = false,
                    positionTicks = 90_000L * 10_000,
                    playMethod = PlayMethod.DIRECT_PLAY,
                    repeatMode = RepeatMode.REPEAT_NONE,
                    playbackOrder = PlaybackOrder.DEFAULT,
                ),
            )
            assertTrue("timeline " + requests, requests.any { it.startsWith("/:/timeline") && it.contains("ratingKey=100") && it.contains("time=90000") && it.contains("state=playing") })

            api.userDataApi.markPlayedItem(movieId)
            assertTrue("scrobble " + requests, requests.any { it.startsWith("/:/scrobble") && it.contains("key=100") })

            val imageUrl = api.imageApi.getItemImageUrl(movieId, ImageType.PRIMARY, fillWidth = 300, tag = "1700000001")
            val image = okHttp.newCall(Request.Builder().url(imageUrl).build()).execute().use { it.body.string() }
            assertEquals("IMAGE", image)
            assertTrue("photo " + requests, requests.any { it.startsWith("/photo/:/transcode") && java.net.URLDecoder.decode(it, "UTF-8").contains("url=/library/metadata/100/thumb/1700000001") && it.contains("width=300") })
        }

    @Test
    fun `favorites are stored locally`() =
        runTest {
            val movieId = PlexIds.item(100L)
            val data by api.userDataApi.markFavoriteItem(movieId)
            assertTrue(data.isFavorite)
            val favs by api.libraryApi.getItems(isFavorite = true, recursive = true)
            assertEquals(movieId, favs.items.single().id)
            api.userDataApi.unmarkFavoriteItem(movieId)
        }

    @Test
    fun `other hosts are not touched`() {
        val passthrough =
            OkHttpClient
                .Builder()
                .addInterceptor(shim)
                .build()
        val body =
            passthrough
                .newCall(Request.Builder().url("http://127.0.0.1:${server.address.port}/identity").build())
                .execute()
                .use { it.body.string() }
        assertTrue(body.contains("abc123"))
    }

    companion object {
        private val MOVIE =
            """{"ratingKey":"100","key":"/library/metadata/100","type":"movie","title":"Test Movie","titleSort":"Test Movie",
            "summary":"A movie","year":2010,"duration":7200000,"viewOffset":60000,"addedAt":1700000000,"librarySectionID":1,
            "thumb":"/library/metadata/100/thumb/1700000001","art":"/library/metadata/100/art/1700000002","audienceRating":8.1,
            "contentRating":"PG-13","originallyAvailableAt":"2010-07-16",
            "Genre":[{"id":5,"tag":"Action"}],"Role":[{"id":9,"tag":"Actor One","role":"Hero","thumb":"https://example.com/a.jpg"}],
            "Chapter":[{"tag":"Opening","index":1,"startTimeOffset":0,"endTimeOffset":60000}],
            "Marker":[{"type":"credits","startTimeOffset":7000000,"endTimeOffset":7200000}],
            "Media":[{"id":400,"duration":7200000,"bitrate":20000,"width":3840,"height":2160,"videoCodec":"hevc","audioCodec":"dca",
              "container":"mkv","videoResolution":"4k",
              "Part":[{"id":500,"key":"/library/parts/500/1700000000/file.mkv","duration":7200000,"file":"/movies/test.mkv","size":123456,"container":"mkv",
                "Stream":[
                  {"id":901,"streamType":1,"codec":"hevc","index":0,"width":3840,"height":2160,"colorTrc":"smpte2084","default":true},
                  {"id":902,"streamType":2,"codec":"dca","index":1,"channels":6,"languageCode":"eng","default":true,"selected":true},
                  {"id":904,"streamType":3,"codec":"pgs","index":2,"languageCode":"eng"},
                  {"id":903,"streamType":3,"codec":"srt","key":"/library/streams/903","languageCode":"spa"}
                ]}]}]}"""
        private val SHOW =
            """{"ratingKey":"200","type":"show","title":"Test Show","leafCount":2,"viewedLeafCount":1,"childCount":1,"librarySectionID":2}"""
        private val SEASON =
            """{"ratingKey":"201","type":"season","title":"Season 1","index":1,"parentRatingKey":"200","parentTitle":"Test Show","leafCount":2,"viewedLeafCount":1}"""
        private val EPISODE1 =
            """{"ratingKey":"301","type":"episode","title":"Episode 1","index":1,"parentIndex":1,"parentRatingKey":"201","grandparentRatingKey":"200",
            "grandparentTitle":"Test Show","viewCount":1,"duration":1800000}"""
        /** An episode as returned by a full metadata request, with its media streams */
        private fun withMedia(
            episode: String,
            partId: Int,
        ) = episode.removeSuffix("}") +
            ""","Media":[{"id":${partId + 100},"duration":1800000,"videoCodec":"h264","audioCodec":"ac3","container":"mkv",
            "Part":[{"id":$partId,"key":"/library/parts/$partId/1/file.mkv","duration":1800000,"container":"mkv","Stream":[
              {"id":${partId * 10},"streamType":1,"codec":"h264","index":0,"width":1920,"height":1080,"default":true},
              {"id":${partId * 10 + 1},"streamType":2,"codec":"ac3","index":1,"channels":6,"languageCode":"eng","default":true,"selected":true}]}]}]}"""

        private val EPISODE2 =
            """{"ratingKey":"302","type":"episode","title":"Episode 2","index":2,"parentIndex":1,"parentRatingKey":"201","grandparentRatingKey":"200",
            "grandparentTitle":"Test Show","duration":1800000}"""
    }
}
