package com.winktv.domain.youtube

import com.winktv.data.db.SongEntity
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import java.net.URI
import java.net.URLDecoder

object YouTubeSongSupport {
    const val YOUTUBE_VOLUME_ID = "youtube"
    const val YOUTUBE_PATH_PREFIX = "youtube://"
    const val YOUTUBE_ID_PREFIX = "yt_"
    const val YOUTUBE_CATEGORY = "YouTube"
    private const val MAX_TITLE_LEN = 160
    private const val MAX_UPLOADER_LEN = 80
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    fun isValidVideoId(videoId: String?): Boolean =
        videoId != null && VIDEO_ID_REGEX.matches(videoId.trim())

    fun songIdForVideo(videoId: String): String {
        val clean = videoId.trim()
        require(isValidVideoId(clean)) { "無效的 YouTube 影片 ID" }
        return "$YOUTUBE_ID_PREFIX$clean"
    }

    fun pathForVideo(videoId: String): String {
        val clean = videoId.trim()
        require(isValidVideoId(clean)) { "無效的 YouTube 影片 ID" }
        return "$YOUTUBE_PATH_PREFIX$clean"
    }

    fun isYouTubePath(path: String?): Boolean =
        path != null && path.startsWith(YOUTUBE_PATH_PREFIX)

    fun isYouTubeSong(song: SongEntity?): Boolean =
        song != null && (song.volumeId == YOUTUBE_VOLUME_ID || isYouTubePath(song.path))

    fun extractVideoIdFromSongPath(path: String?): String? {
        if (!isYouTubePath(path)) return null
        val id = path!!.removePrefix(YOUTUBE_PATH_PREFIX).trim()
        return id.takeIf { isValidVideoId(it) }
    }

    fun extractVideoIdFromUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (isYouTubePath(trimmed)) return extractVideoIdFromSongPath(trimmed)
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return try {
            val uri = URI(trimmed)
            val host = uri.host?.lowercase() ?: return null
            val pathSegments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }
            val candidate = when {
                host == "youtu.be" || host == "www.youtu.be" -> pathSegments.firstOrNull()
                host == "youtube.com" || host.endsWith(".youtube.com") -> {
                    when {
                        pathSegments.firstOrNull() == "watch" -> parseQueryParam(uri.rawQuery, "v")
                        pathSegments.size >= 2 && pathSegments[0] in setOf("shorts", "embed", "live", "v") -> pathSegments[1]
                        else -> parseQueryParam(uri.rawQuery, "v")
                    }
                }
                else -> null
            }
            candidate?.trim()?.takeIf { isValidVideoId(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseQueryParam(rawQuery: String?, key: String): String? {
        if (rawQuery.isNullOrBlank()) return null
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k == key) {
                return runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrNull()
            }
        }
        return null
    }

    fun displayArtists(song: SongEntity, dbArtists: List<String>): List<String> {
        if (dbArtists.isNotEmpty()) return dbArtists
        if (isYouTubeSong(song) && song.fileName.isNotBlank()) return listOf(song.fileName)
        return emptyList()
    }

    fun sanitizeTitle(raw: String, fallbackVideoId: String): String {
        val cleaned = raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.isEmpty()) "YouTube ($fallbackVideoId)" else cleaned.take(MAX_TITLE_LEN)
    }

    fun sanitizeUploader(raw: String?): String {
        if (raw == null) return ""
        return raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_UPLOADER_LEN)
    }

    fun buildSongEntity(
        videoId: String,
        title: String,
        uploader: String?,
        durationMs: Long?,
        now: Long = System.currentTimeMillis()
    ): SongEntity {
        val cleanId = videoId.trim()
        val cleanTitle = sanitizeTitle(title, cleanId)
        val cleanUploader = sanitizeUploader(uploader)
        return SongEntity(
            id = songIdForVideo(cleanId),
            path = pathForVideo(cleanId),
            volumeId = YOUTUBE_VOLUME_ID,
            fileName = cleanUploader,
            title = cleanTitle,
            sizeBytes = 0L,
            modifiedAt = now,
            durationMs = durationMs?.takeIf { it > 0L },
            language = null,
            category = YOUTUBE_CATEGORY,
            wordCount = 0,
            pinyinInitial = "",
            bopomofoInitial = "",
            channelMap = ChannelMap.STEREO_VOCAL_CANCEL.name,
            performanceType = null,
            available = true,
            parseSucceeded = true,
            addedAt = now,
            lastSeenScanId = 0L,
            playCount = 0L,
            lastPlayedAt = null,
            accompanimentPath = null,
            lyricsPath = null,
            songCode = null,
            channelMapSource = ChannelMapSource.DEFAULT.name
        )
    }
}
