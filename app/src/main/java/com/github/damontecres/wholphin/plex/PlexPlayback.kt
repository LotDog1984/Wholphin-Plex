package com.github.damontecres.wholphin.plex

import kotlinx.serialization.json.JsonObject
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSegmentDto
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.api.VideoRange
import org.jellyfin.sdk.model.api.VideoRangeType
import org.jellyfin.sdk.model.api.VideoType
import java.util.UUID

/**
 * A Plex stream along with the index it is given in the Jellyfin model
 */
internal data class IndexedStream(
    val index: Int,
    val plexId: Long?,
    val stream: JsonObject,
    val external: Boolean,
)

internal object PlexPlayback {
    const val MEDIA_SOURCE_PREFIX = "plex_"

    fun mediaSourceId(
        mediaId: Long,
        partId: Long,
    ): String = "$MEDIA_SOURCE_PREFIX${mediaId}_$partId"

    /** Returns (mediaId, partId) */
    fun parseMediaSourceId(id: String?): Pair<Long, Long>? {
        if (id == null || !id.startsWith(MEDIA_SOURCE_PREFIX)) return null
        val parts = id.removePrefix(MEDIA_SOURCE_PREFIX).split('_')
        if (parts.size != 2) return null
        val media = parts[0].toLongOrNull() ?: return null
        val part = parts[1].toLongOrNull() ?: return null
        return media to part
    }

    fun normalizeCodec(codec: String?): String? =
        when (val c = codec?.lowercase()) {
            null -> null
            "dca", "dca-ma" -> "dts"
            "vobsub", "dvd_subtitle" -> "dvdsub"
            "hdmv_pgs_subtitle", "pgs" -> "pgssub"
            "subrip" -> "srt"
            "mpeg2" -> "mpeg2video"
            else -> c
        }

    fun normalizeContainer(container: String?): String? =
        when (val c = container?.lowercase()) {
            null -> null
            "mpegts" -> "ts"
            "matroska" -> "mkv"
            else -> c
        }

    /**
     * Assigns Jellyfin style indexes: embedded streams in container order, then external (sidecar) subtitles
     */
    fun indexStreams(part: JsonObject): List<IndexedStream> {
        val streams = part.arr("Stream")
        val embedded = streams.filter { it.str("key") == null }.sortedBy { it.int("index") ?: Int.MAX_VALUE }
        val external = streams.filter { it.str("key") != null }
        return embedded.mapIndexed { i, s -> IndexedStream(i, s.long("id"), s, false) } +
            external.mapIndexed { i, s -> IndexedStream(embedded.size + i, s.long("id"), s, true) }
    }

    private fun videoRangeType(s: JsonObject): Pair<VideoRange, VideoRangeType> {
        val trc = s.str("colorTrc")?.lowercase()
        val dovi = s.bool("DOVIPresent") == true
        val hdr10 = trc == "smpte2084"
        val hlg = trc == "arib-std-b67"
        return when {
            dovi && hdr10 -> VideoRange.HDR to VideoRangeType.DOVI_WITH_HDR10
            dovi && hlg -> VideoRange.HDR to VideoRangeType.DOVI_WITH_HLG
            dovi && s.int("DOVIBLCompatID") == 0 -> VideoRange.HDR to VideoRangeType.DOVI
            dovi -> VideoRange.HDR to VideoRangeType.DOVI_WITH_SDR
            hdr10 -> VideoRange.HDR to VideoRangeType.HDR10
            hlg -> VideoRange.HDR to VideoRangeType.HLG
            else -> VideoRange.SDR to VideoRangeType.SDR
        }
    }

    fun mediaStream(indexed: IndexedStream): MediaStream? {
        val s = indexed.stream
        val type =
            when (s.int("streamType")) {
                1 -> MediaStreamType.VIDEO
                2 -> MediaStreamType.AUDIO
                3 -> MediaStreamType.SUBTITLE
                4 -> MediaStreamType.LYRIC
                else -> return null
            }
        val codec = normalizeCodec(s.str("codec"))
        val isText = codec in setOf("srt", "ass", "ssa", "webvtt", "vtt", "mov_text", "ttml", "text", "smi")
        val range = if (type == MediaStreamType.VIDEO) videoRangeType(s) else null
        val deliveryMethod =
            if (type == MediaStreamType.SUBTITLE) {
                if (indexed.external) SubtitleDeliveryMethod.EXTERNAL else SubtitleDeliveryMethod.EMBED
            } else {
                null
            }
        return MediaStream(
            type = type,
            index = indexed.index,
            codec = codec,
            language = s.str("languageCode") ?: s.str("languageTag"),
            title = s.str("title"),
            displayTitle = s.str("extendedDisplayTitle") ?: s.str("displayTitle"),
            isDefault = s.bool("default") == true,
            isForced = s.bool("forced") == true,
            isExternal = indexed.external,
            isHearingImpaired = s.bool("hearingImpaired") == true,
            isInterlaced = s.str("scanType") == "interlaced",
            isTextSubtitleStream = type == MediaStreamType.SUBTITLE && isText,
            supportsExternalStream = type == MediaStreamType.SUBTITLE && indexed.external,
            deliveryMethod = deliveryMethod,
            deliveryUrl = if (indexed.external) s.str("key") else null,
            channels = s.int("channels"),
            channelLayout = s.str("audioChannelLayout")?.substringBefore('('),
            sampleRate = s.int("samplingRate"),
            bitRate = s.long("bitrate")?.let { (it * 1000).toInt() },
            bitDepth = s.int("bitDepth"),
            width = s.int("width"),
            height = s.int("height"),
            averageFrameRate = s.double("frameRate")?.toFloat(),
            realFrameRate = s.double("frameRate")?.toFloat(),
            profile = s.str("profile"),
            level = s.double("level"),
            videoRange = range?.first ?: VideoRange.UNKNOWN,
            videoRangeType = range?.second ?: VideoRangeType.UNKNOWN,
            isOriginal = true,
            colorTransfer = s.str("colorTrc"),
            colorPrimaries = s.str("colorPrimaries"),
            colorSpace = s.str("colorSpace"),
            colorRange = s.str("colorRange"),
            dvProfile = s.int("DOVIProfile"),
            dvLevel = s.int("DOVILevel"),
            dvVersionMajor = s.int("DOVIVersion"),
            rpuPresentFlag = s.bool("DOVIRPUPresent")?.let { if (it) 1 else 0 },
            elPresentFlag = s.bool("DOVIELPresent")?.let { if (it) 1 else 0 },
            blPresentFlag = s.bool("DOVIBLPresent")?.let { if (it) 1 else 0 },
            dvBlSignalCompatibilityId = s.int("DOVIBLCompatID"),
            isAnamorphic = false,
            isAvc = codec == "h264",
            path = if (indexed.external) s.str("key") else null,
        )
    }

    private fun matches(
        list: String?,
        value: String?,
    ): Boolean {
        if (list.isNullOrBlank() || value.isNullOrBlank()) return true
        return list.split(',').any { it.trim().equals(value, ignoreCase = true) }
    }

    /**
     * A basic version of Jellyfin's direct play decision using the client's [DeviceProfile]
     */
    fun canDirectPlay(
        profile: DeviceProfile?,
        container: String?,
        videoCodec: String?,
        audioCodec: String?,
        isAudio: Boolean,
    ): Boolean {
        if (profile == null) return true
        val type = if (isAudio) DlnaProfileType.AUDIO else DlnaProfileType.VIDEO
        val profiles = profile.directPlayProfiles.filter { it.type == type }
        if (profiles.isEmpty()) return true
        val containers =
            when (container) {
                "mkv" -> listOf("mkv", "matroska", "webm")
                "mp4", "m4v", "mov" -> listOf(container, "mp4", "m4v", "mov")
                "ts" -> listOf("ts", "mpegts", "m2ts")
                else -> listOf(container)
            }
        return profiles.any { p ->
            containers.any { matches(p.container, it) } &&
                (isAudio || matches(p.videoCodec, videoCodec)) &&
                matches(p.audioCodec, audioCodec)
        }
    }

    fun mediaSourceInfo(
        meta: JsonObject,
        media: JsonObject,
        supportsDirectPlay: Boolean,
        transcodingUrl: String?,
    ): MediaSourceInfo? {
        val part = media.arr("Part").firstOrNull() ?: return null
        val mediaId = media.long("id") ?: return null
        val partId = part.long("id") ?: return null
        part.str("key")?.let { PlexSessionCache.partKeys[partId] = it }
        val indexed = indexStreams(part)
        val streams = indexed.mapNotNull(::mediaStream)
        val audio = indexed.filter { it.stream.int("streamType") == 2 }
        val subs = indexed.filter { it.stream.int("streamType") == 3 }
        val defaultAudio = (audio.firstOrNull { it.stream.bool("selected") == true } ?: audio.firstOrNull { it.stream.bool("default") == true } ?: audio.firstOrNull())?.index
        val defaultSub = subs.firstOrNull { it.stream.bool("selected") == true }?.index
        val container = normalizeContainer(part.str("container") ?: media.str("container"))
        val name =
            listOfNotNull(
                media.str("videoResolution")?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() },
                media.str("videoCodec")?.uppercase(),
                media.str("audioCodec")?.uppercase(),
            ).joinToString(" ").ifBlank { null }
        val markers = meta.arr("Marker")
        return MediaSourceInfo(
            protocol = MediaProtocol.HTTP,
            id = mediaSourceId(mediaId, partId),
            path = part.str("file"),
            type = MediaSourceType.DEFAULT,
            container = if (transcodingUrl != null) "ts" else container,
            size = part.long("size"),
            name = name,
            isRemote = false,
            eTag = meta.str("updatedAt"),
            runTimeTicks = ms2ticks(part.long("duration") ?: media.long("duration") ?: meta.long("duration")),
            readAtNativeFramerate = false,
            ignoreDts = false,
            ignoreIndex = false,
            genPtsInput = false,
            supportsTranscoding = true,
            supportsDirectStream = supportsDirectPlay,
            supportsDirectPlay = supportsDirectPlay,
            isInfiniteStream = false,
            useMostCompatibleTranscodingProfile = false,
            requiresOpening = false,
            requiresClosing = false,
            requiresLooping = false,
            supportsProbing = true,
            videoType = VideoType.VIDEO_FILE,
            mediaStreams = streams,
            mediaAttachments = emptyList(),
            formats = emptyList(),
            bitrate = media.long("bitrate")?.let { (it * 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() },
            transcodingUrl = transcodingUrl,
            transcodingSubProtocol = if (transcodingUrl != null) MediaStreamProtocol.HLS else MediaStreamProtocol.HTTP,
            transcodingContainer = if (transcodingUrl != null) "ts" else null,
            defaultAudioStreamIndex = defaultAudio,
            defaultSubtitleStreamIndex = defaultSub ?: -1,
            hasSegments = markers.isNotEmpty(),
        )
    }

    fun segments(
        meta: JsonObject,
        itemId: UUID,
    ): List<MediaSegmentDto> =
        meta.arr("Marker").mapNotNull { m ->
            val type =
                when (m.str("type")) {
                    "intro" -> MediaSegmentType.INTRO
                    "credits" -> MediaSegmentType.OUTRO
                    "commercial" -> MediaSegmentType.COMMERCIAL
                    else -> return@mapNotNull null
                }
            val start = m.long("startTimeOffset") ?: return@mapNotNull null
            val end = m.long("endTimeOffset") ?: return@mapNotNull null
            MediaSegmentDto(
                id = UUID.nameUUIDFromBytes("$itemId-${m.str("type")}-$start".toByteArray()),
                itemId = itemId,
                type = type,
                startTicks = start * TICKS_PER_MS,
                endTicks = end * TICKS_PER_MS,
            )
        }
}
