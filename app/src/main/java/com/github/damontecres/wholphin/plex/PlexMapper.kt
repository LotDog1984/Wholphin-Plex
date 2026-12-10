package com.github.damontecres.wholphin.plex

import kotlinx.serialization.json.JsonObject
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.BaseItemPerson
import org.jellyfin.sdk.model.api.ChapterInfo
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ExtraType
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.LocationType
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.NameGuidPair
import org.jellyfin.sdk.model.api.PersonKind
import org.jellyfin.sdk.model.api.PlayAccess
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jellyfin.sdk.model.api.VideoType
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

internal const val TICKS_PER_MS = 10_000L

/** Plex numeric metadata types */
internal object PlexType {
    const val MOVIE = 1
    const val SHOW = 2
    const val SEASON = 3
    const val EPISODE = 4
    const val ARTIST = 8
    const val ALBUM = 9
    const val TRACK = 10
    const val PHOTO_ALBUM = 14
    const val PHOTO = 13
    const val PLAYLIST = 15
    const val COLLECTION = 18

    fun fromKind(kind: BaseItemKind): Int? =
        when (kind) {
            BaseItemKind.MOVIE -> MOVIE
            BaseItemKind.SERIES -> SHOW
            BaseItemKind.SEASON -> SEASON
            BaseItemKind.EPISODE -> EPISODE
            BaseItemKind.MUSIC_ARTIST -> ARTIST
            BaseItemKind.MUSIC_ALBUM -> ALBUM
            BaseItemKind.AUDIO -> TRACK
            BaseItemKind.PHOTO -> PHOTO
            BaseItemKind.PHOTO_ALBUM, BaseItemKind.FOLDER -> PHOTO_ALBUM
            BaseItemKind.PLAYLIST -> PLAYLIST
            BaseItemKind.BOX_SET -> COLLECTION
            else -> null
        }

    fun kindOf(type: String?): BaseItemKind =
        when (type) {
            "movie" -> BaseItemKind.MOVIE
            "show" -> BaseItemKind.SERIES
            "season" -> BaseItemKind.SEASON
            "episode" -> BaseItemKind.EPISODE
            "artist" -> BaseItemKind.MUSIC_ARTIST
            "album" -> BaseItemKind.MUSIC_ALBUM
            "track" -> BaseItemKind.AUDIO
            "photo" -> BaseItemKind.PHOTO
            "photoalbum", "picture" -> BaseItemKind.PHOTO_ALBUM
            "playlist" -> BaseItemKind.PLAYLIST
            "collection" -> BaseItemKind.BOX_SET
            "clip" -> BaseItemKind.VIDEO
            else -> BaseItemKind.VIDEO
        }

    fun sectionCollectionType(type: String?): CollectionType =
        when (type) {
            "movie" -> CollectionType.MOVIES
            "show" -> CollectionType.TVSHOWS
            "artist" -> CollectionType.MUSIC
            "photo" -> CollectionType.PHOTOS
            else -> CollectionType.UNKNOWN
        }

    /** The default item type listed in a section of the given type */
    fun defaultTypeForSection(type: String?): Int? =
        when (type) {
            "movie" -> MOVIE
            "show" -> SHOW
            "artist" -> ARTIST
            else -> null
        }
}

internal fun ms2ticks(ms: Long?): Long? = ms?.let { it * TICKS_PER_MS }

internal fun epochToLocal(seconds: Long?): LocalDateTime? =
    seconds?.takeIf { it > 0 }?.let { LocalDateTime.ofInstant(Instant.ofEpochSecond(it), ZoneOffset.UTC) }

internal fun dateToLocal(date: String?): LocalDateTime? =
    try {
        date?.let { LocalDate.parse(it.take(10)).atStartOfDay() }
    } catch (_: Exception) {
        null
    }

/**
 * Converts Plex metadata into Jellyfin [BaseItemDto]s
 */
internal class PlexMapper(
    private val serverId: String,
    private val serverKey: String,
    private val store: PlexLocalStore,
) {
    fun item(meta: JsonObject): BaseItemDto {
        val type = meta.str("type")
        val kind = PlexType.kindOf(type)
        val ratingKey = meta.long("ratingKey") ?: 0L
        val id = PlexIds.item(ratingKey)
        val parentKey = meta.long("parentRatingKey")
        val grandparentKey = meta.long("grandparentRatingKey")
        val leafCount = meta.int("leafCount")
        val viewedLeafCount = meta.int("viewedLeafCount") ?: 0
        val duration = meta.long("duration")
        meta.long("duration")?.let { PlexSessionCache.durations[ratingKey] = it }

        val images = imageTags(meta, kind)
        val genres = meta.tags("Genre")
        val sectionKey = meta.long("librarySectionID")
        val people =
            buildList {
                meta.tags("Role").forEach { add(person(it, PersonKind.ACTOR)) }
                meta.tags("Director").forEach { add(person(it, PersonKind.DIRECTOR)) }
                meta.tags("Writer").forEach { add(person(it, PersonKind.WRITER)) }
                meta.tags("Producer").forEach { add(person(it, PersonKind.PRODUCER)) }
            }
        val studio = meta.str("studio")
        val providerIds =
            meta
                .arr("Guid")
                .mapNotNull { it.str("id") }
                .mapNotNull {
                    val parts = it.split("://", limit = 2)
                    if (parts.size == 2) {
                        when (parts[0]) {
                            "imdb" -> "Imdb" to parts[1]
                            "tmdb" -> "Tmdb" to parts[1]
                            "tvdb" -> "Tvdb" to parts[1]
                            else -> null
                        }
                    } else {
                        null
                    }
                }.toMap()
        val isFolder =
            kind in
                setOf(
                    BaseItemKind.SERIES,
                    BaseItemKind.SEASON,
                    BaseItemKind.MUSIC_ARTIST,
                    BaseItemKind.MUSIC_ALBUM,
                    BaseItemKind.PLAYLIST,
                    BaseItemKind.BOX_SET,
                    BaseItemKind.PHOTO_ALBUM,
                )
        val mediaType =
            when (kind) {
                BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.VIDEO -> MediaType.VIDEO
                BaseItemKind.AUDIO -> MediaType.AUDIO
                BaseItemKind.PHOTO -> MediaType.PHOTO
                else -> MediaType.UNKNOWN
            }
        val firstMedia = meta.arr("Media").firstOrNull()
        val title = meta.str("title") ?: ""

        val (seriesId, seasonId, parentId) =
            when (kind) {
                BaseItemKind.EPISODE -> Triple(grandparentKey?.let(PlexIds::item), parentKey?.let(PlexIds::item), parentKey?.let(PlexIds::item))
                BaseItemKind.SEASON -> Triple(parentKey?.let(PlexIds::item), null, parentKey?.let(PlexIds::item))
                BaseItemKind.AUDIO, BaseItemKind.MUSIC_ALBUM -> Triple(null, null, parentKey?.let(PlexIds::item))
                else -> Triple(null, null, sectionKey?.let { PlexIds.encode(PlexIds.Kind.SECTION, it) })
            }

        val extraType =
            if (type == "clip") {
                when (meta.int("extraType")) {
                    1 -> ExtraType.TRAILER
                    2 -> ExtraType.DELETED_SCENE
                    3 -> ExtraType.INTERVIEW
                    5 -> ExtraType.BEHIND_THE_SCENES
                    6 -> ExtraType.SCENE
                    10 -> ExtraType.FEATURETTE
                    11 -> ExtraType.SHORT
                    else -> ExtraType.CLIP
                }
            } else {
                null
            }

        val artistName = if (kind == BaseItemKind.AUDIO) meta.str("originalTitle") ?: meta.str("grandparentTitle") else meta.str("parentTitle")
        val artistId = if (kind == BaseItemKind.AUDIO) grandparentKey else parentKey

        return BaseItemDto(
            id = id,
            type = kind,
            name = title,
            serverId = serverId,
            originalTitle = if (kind == BaseItemKind.AUDIO) null else meta.str("originalTitle"),
            sortName = meta.str("titleSort") ?: title,
            overview = meta.str("summary"),
            taglines = meta.str("tagline")?.let(::listOf),
            officialRating = meta.str("contentRating"),
            communityRating = (meta.double("audienceRating") ?: meta.double("userRating"))?.toFloat(),
            criticRating = meta.double("rating")?.let { (it * 10).toFloat() },
            productionYear = meta.int("year") ?: (if (kind == BaseItemKind.SEASON) meta.int("parentYear") else null),
            premiereDate = dateToLocal(meta.str("originallyAvailableAt")),
            dateCreated = epochToLocal(meta.long("addedAt")),
            runTimeTicks = ms2ticks(duration),
            indexNumber = meta.int("index"),
            parentIndexNumber = meta.int("parentIndex"),
            parentId = parentId,
            seriesId = seriesId,
            seriesName = if (kind == BaseItemKind.EPISODE) meta.str("grandparentTitle") else if (kind == BaseItemKind.SEASON) meta.str("parentTitle") else null,
            seasonId = seasonId,
            seasonName = if (kind == BaseItemKind.EPISODE) meta.str("parentTitle") else null,
            seriesPrimaryImageTag =
                when (kind) {
                    BaseItemKind.EPISODE -> meta.str("grandparentThumb")?.let(::tagOf)
                    BaseItemKind.SEASON -> meta.str("parentThumb")?.let(::tagOf)
                    else -> null
                },
            parentBackdropItemId = if (kind == BaseItemKind.EPISODE || kind == BaseItemKind.SEASON) seriesId else null,
            parentBackdropImageTags =
                when (kind) {
                    BaseItemKind.EPISODE -> meta.str("grandparentArt")?.let { listOf(tagOf(it)) }
                    BaseItemKind.SEASON -> meta.str("parentArt")?.let { listOf(tagOf(it)) }
                    else -> null
                },
            parentLogoItemId = if (kind == BaseItemKind.EPISODE || kind == BaseItemKind.SEASON) seriesId else null,
            parentLogoImageTag = if (kind == BaseItemKind.EPISODE || kind == BaseItemKind.SEASON) "logo" else null,
            parentThumbItemId = if (kind == BaseItemKind.EPISODE) seriesId else null,
            parentThumbImageTag = if (kind == BaseItemKind.EPISODE) meta.str("grandparentArt")?.let(::tagOf) else null,
            parentPrimaryImageItemId = parentKey?.takeIf { kind == BaseItemKind.EPISODE || kind == BaseItemKind.AUDIO }?.let(PlexIds::item),
            parentPrimaryImageTag = if (kind == BaseItemKind.EPISODE || kind == BaseItemKind.AUDIO) meta.str("parentThumb")?.let(::tagOf) else null,
            imageTags = images.first,
            backdropImageTags = images.second,
            genres = genres.map { it.tag },
            genreItems =
                genres.map {
                    val gid =
                        if (it.id != null && sectionKey != null) {
                            PlexIds.encode(PlexIds.Kind.GENRE, it.id, sectionKey.toInt())
                        } else {
                            PlexIds.encode(PlexIds.Kind.GENRE, PlexIds.hash(it.tag), (sectionKey ?: 0L).toInt())
                        }
                    store.rememberName(gid, it.tag, null)
                    NameGuidPair(it.tag, gid)
                },
            studios =
                studio?.let {
                    val sid = PlexIds.encode(PlexIds.Kind.STUDIO, PlexIds.hash(it), (sectionKey ?: 0L).toInt())
                    store.rememberName(sid, it, null)
                    listOf(NameGuidPair(it, sid))
                },
            people = people.ifEmpty { null },
            providerIds = providerIds.ifEmpty { null },
            isFolder = isFolder,
            childCount = meta.int("childCount") ?: leafCount,
            recursiveItemCount = leafCount,
            mediaType = mediaType,
            locationType = LocationType.FILE_SYSTEM,
            playAccess = PlayAccess.FULL,
            videoType = if (mediaType == MediaType.VIDEO) VideoType.VIDEO_FILE else null,
            container = firstMedia?.str("container"),
            width = firstMedia?.int("width"),
            height = firstMedia?.int("height"),
            mediaSourceCount = meta.arr("Media").size.takeIf { it > 0 },
            primaryImageAspectRatio = aspectRatio(kind, type),
            album = if (kind == BaseItemKind.AUDIO) meta.str("parentTitle") else null,
            albumId = if (kind == BaseItemKind.AUDIO) parentKey?.let(PlexIds::item) else null,
            albumPrimaryImageTag = if (kind == BaseItemKind.AUDIO) meta.str("parentThumb")?.let(::tagOf) else null,
            albumArtist = if (kind == BaseItemKind.AUDIO || kind == BaseItemKind.MUSIC_ALBUM) artistName else null,
            artists = if (kind == BaseItemKind.AUDIO || kind == BaseItemKind.MUSIC_ALBUM) listOfNotNull(artistName) else null,
            artistItems =
                if ((kind == BaseItemKind.AUDIO || kind == BaseItemKind.MUSIC_ALBUM) && artistName != null && artistId != null) {
                    listOf(NameGuidPair(artistName, PlexIds.item(artistId)))
                } else {
                    null
                },
            albumArtists =
                if ((kind == BaseItemKind.AUDIO || kind == BaseItemKind.MUSIC_ALBUM) && artistName != null && artistId != null) {
                    listOf(NameGuidPair(artistName, PlexIds.item(artistId)))
                } else {
                    null
                },
            chapters = chapters(meta),
            userData = userData(meta, id, ratingKey, kind, leafCount, viewedLeafCount, duration),
            extraType = extraType,
            playlistItemId = meta.str("playlistItemID"),
            canDelete = false,
            canDownload = mediaType != MediaType.UNKNOWN,
            localTrailerCount = 0,
            specialFeatureCount = 0,
            enableMediaSourceDisplay = true,
            collectionType = if (kind == BaseItemKind.PLAYLIST) CollectionType.PLAYLISTS else null,
            status = null,
            etag = meta.str("updatedAt"),
        )
    }

    private fun aspectRatio(
        kind: BaseItemKind,
        type: String?,
    ): Double =
        when (kind) {
            BaseItemKind.EPISODE, BaseItemKind.VIDEO -> 16.0 / 9.0
            BaseItemKind.MUSIC_ALBUM, BaseItemKind.MUSIC_ARTIST, BaseItemKind.AUDIO, BaseItemKind.PLAYLIST -> 1.0
            BaseItemKind.PHOTO, BaseItemKind.PHOTO_ALBUM -> 4.0 / 3.0
            else -> 2.0 / 3.0
        }

    /** Plex thumbs include a timestamp which works well as an image tag */
    private fun tagOf(path: String): String = path.substringAfterLast('/').ifBlank { "1" }

    private fun imageTags(
        meta: JsonObject,
        kind: BaseItemKind,
    ): Pair<Map<ImageType, String>, List<String>> {
        val tags = mutableMapOf<ImageType, String>()
        val thumb = meta.str("thumb")
        val art = meta.str("art")
        thumb?.let { tags[ImageType.PRIMARY] = tagOf(it) }
        if (kind == BaseItemKind.MOVIE || kind == BaseItemKind.SERIES) {
            art?.let { tags[ImageType.THUMB] = tagOf(it) }
        }
        if (kind == BaseItemKind.PLAYLIST && thumb == null) {
            meta.str("composite")?.let { tags[ImageType.PRIMARY] = tagOf(it) }
        }
        val logo = meta.arr("Image").firstOrNull { it.str("type") == "clearLogo" }?.str("url")
        if (logo != null) tags[ImageType.LOGO] = tagOf(logo)
        val backdrops = listOfNotNull(art?.let(::tagOf))
        return tags to backdrops
    }

    private fun person(
        tag: PlexTag,
        kind: PersonKind,
    ): BaseItemPerson {
        val pid = PlexIds.encode(PlexIds.Kind.PERSON, tag.id ?: PlexIds.hash(tag.tag))
        store.rememberName(pid, tag.tag, tag.thumb)
        return BaseItemPerson(
            name = tag.tag,
            id = pid,
            role = tag.role,
            type = kind,
            primaryImageTag = tag.thumb?.let { PlexIds.hash(it).toString(16) },
        )
    }

    private fun chapters(meta: JsonObject): List<ChapterInfo>? =
        meta
            .arr("Chapter")
            .mapIndexed { index, c ->
                ChapterInfo(
                    startPositionTicks = (c.long("startTimeOffset") ?: 0L) * TICKS_PER_MS,
                    name = c.str("tag") ?: "Chapter ${index + 1}",
                    imageTag = c.str("thumb")?.let { tagOf(it) },
                    imageDateModified = LocalDateTime.of(2000, 1, 1, 0, 0),
                )
            }.ifEmpty { null }

    fun userData(
        meta: JsonObject,
        id: UUID,
        ratingKey: Long,
        kind: BaseItemKind,
        leafCount: Int?,
        viewedLeafCount: Int,
        duration: Long?,
    ): UserItemDataDto {
        val viewOffset = meta.long("viewOffset") ?: 0L
        val viewCount = meta.int("viewCount") ?: 0
        val played =
            if (leafCount != null && leafCount > 0 && kind != BaseItemKind.PLAYLIST) {
                viewedLeafCount >= leafCount
            } else {
                viewCount > 0
            }
        return UserItemDataDto(
            playbackPositionTicks = viewOffset * TICKS_PER_MS,
            playCount = viewCount,
            isFavorite = store.isFavorite(serverKey, ratingKey),
            played = played,
            key = ratingKey.toString(),
            itemId = id,
            lastPlayedDate = epochToLocal(meta.long("lastViewedAt")),
            unplayedItemCount = leafCount?.let { (it - viewedLeafCount).coerceAtLeast(0) },
            playedPercentage =
                if (viewOffset > 0 && duration != null && duration > 0) {
                    viewOffset * 100.0 / duration
                } else {
                    null
                },
        )
    }

    fun section(dir: JsonObject): BaseItemDto {
        val key = dir.str("key") ?: "0"
        val type = dir.str("type")
        return BaseItemDto(
            id = PlexIds.section(key),
            type = BaseItemKind.COLLECTION_FOLDER,
            name = dir.str("title") ?: "Library",
            serverId = serverId,
            collectionType = PlexType.sectionCollectionType(type),
            isFolder = true,
            imageTags = mapOf(ImageType.PRIMARY to (dir.str("updatedAt") ?: "1")),
            backdropImageTags = dir.str("art")?.let { listOf(tagOf(it)) },
            sortName = dir.str("title"),
            dateCreated = epochToLocal(dir.long("createdAt")),
            locationType = LocationType.FILE_SYSTEM,
            playAccess = PlayAccess.FULL,
            primaryImageAspectRatio = 16.0 / 9.0,
            displayPreferencesId = "plex-section-$key",
        )
    }

    fun playlistsView(): BaseItemDto =
        BaseItemDto(
            id = PlexIds.encode(PlexIds.Kind.SECTION, PlexIds.PLAYLISTS_SECTION),
            type = BaseItemKind.COLLECTION_FOLDER,
            name = "Playlists",
            serverId = serverId,
            collectionType = CollectionType.PLAYLISTS,
            isFolder = true,
            locationType = LocationType.FILE_SYSTEM,
            playAccess = PlayAccess.FULL,
            displayPreferencesId = "plex-playlists",
        )

    fun tagItem(
        id: UUID,
        name: String,
        kind: BaseItemKind,
        thumb: String? = null,
    ): BaseItemDto =
        BaseItemDto(
            id = id,
            type = kind,
            name = name,
            serverId = serverId,
            sortName = name,
            isFolder = kind != BaseItemKind.PERSON,
            imageTags = thumb?.let { mapOf(ImageType.PRIMARY to PlexIds.hash(it).toString(16)) },
            locationType = LocationType.FILE_SYSTEM,
            playAccess = PlayAccess.FULL,
        )
}
