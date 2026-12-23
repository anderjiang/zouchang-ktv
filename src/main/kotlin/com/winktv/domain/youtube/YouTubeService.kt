package com.winktv.domain.youtube

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.util.UUID

data class YouTubeSearchItem(
    val videoId: String,
    val songId: String,
    val title: String,
    val uploader: String,
    val durationMs: Long?,
    val thumbnailUrl: String?,
    val viewCount: Long,
    val isLive: Boolean
)

data class YouTubeSearchPage(
    val items: List<YouTubeSearchItem>,
    val nextPageToken: String?
)

data class YouTubeResolvedStream(
    val videoId: String,
    val title: String,
    val uploader: String,
    val durationMs: Long?,
    val videoUrl: String,
    val separateAudioUrl: String?
)

interface YouTubeCatalogService {
    suspend fun search(query: String, nextPageToken: String? = null): YouTubeSearchPage
    suspend fun resolvePlayback(videoId: String, forceRefresh: Boolean = false): YouTubeResolvedStream
    fun invalidateStreamCache(videoId: String)
}

class NewPipeYouTubeService(
    @Volatile var maxHeight: Int = YouTubeStreamSelector.DEFAULT_MAX_HEIGHT,
    private val streamCacheTtlMs: Long = DEFAULT_STREAM_CACHE_TTL_MS
) : YouTubeCatalogService {

    private data class CachedPage(val query: String, val page: Page)
    private data class CachedStream(val stream: YouTubeResolvedStream, val expiresAtMs: Long)

    private val pageCacheLock = Any()
    private val pageCache = object : LinkedHashMap<String, CachedPage>(MAX_CACHED_PAGES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPage>?): Boolean =
            size > MAX_CACHED_PAGES
    }

    private val streamCacheLock = Any()
    private val streamCache = object : LinkedHashMap<String, CachedStream>(MAX_CACHED_STREAMS + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedStream>?): Boolean =
            size > MAX_CACHED_STREAMS
    }

    override suspend fun search(query: String, nextPageToken: String?): YouTubeSearchPage = withContext(Dispatchers.IO) {
        ensureInitialized()
        val trimmed = query.trim()
        require(trimmed.isNotEmpty()) { "請輸入搜尋關鍵字或 YouTube 網址" }

        val directVideoId = if (nextPageToken.isNullOrBlank()) {
            YouTubeSongSupport.extractVideoIdFromUrl(trimmed)
        } else {
            null
        }
        if (directVideoId != null) {
            return@withContext lookupSingleVideo(directVideoId)
        }

        val extractor = ServiceList.YouTube.getSearchExtractor(trimmed, listOf("videos"), "")
        val infoPage = if (nextPageToken.isNullOrBlank()) {
            extractor.fetchPage()
            extractor.initialPage
        } else {
            val cached = synchronized(pageCacheLock) { pageCache[nextPageToken] }
                ?: throw IllegalArgumentException("搜尋分頁已過期，請重新搜尋")
            if (cached.query != trimmed) {
                throw IllegalArgumentException("搜尋關鍵字已變更，請重新搜尋")
            }
            extractor.getPage(cached.page)
        }

        val items = infoPage.items.mapNotNull { item ->
            val stream = item as? StreamInfoItem ?: return@mapNotNull null
            val vid = YouTubeSongSupport.extractVideoIdFromUrl(stream.url) ?: return@mapNotNull null
            val isLive = stream.streamType == StreamType.LIVE_STREAM ||
                stream.streamType == StreamType.AUDIO_LIVE_STREAM
            val thumb = stream.thumbnails
                .sortedByDescending { it.width }
                .firstOrNull { !it.url.isNullOrBlank() }
                ?.url
            val durMs = stream.duration.takeIf { it > 0L }?.times(1_000L)
            YouTubeSearchItem(
                videoId = vid,
                songId = YouTubeSongSupport.songIdForVideo(vid),
                title = YouTubeSongSupport.sanitizeTitle(stream.name ?: "", vid),
                uploader = YouTubeSongSupport.sanitizeUploader(stream.uploaderName),
                durationMs = durMs,
                thumbnailUrl = thumb,
                viewCount = stream.viewCount.coerceAtLeast(0L),
                isLive = isLive
            )
        }

        val nextToken = infoPage.nextPage?.let { nextPage ->
            val token = UUID.randomUUID().toString()
            synchronized(pageCacheLock) {
                pageCache[token] = CachedPage(trimmed, nextPage)
            }
            token
        }
        YouTubeSearchPage(items = items, nextPageToken = nextToken)
    }

    override suspend fun resolvePlayback(videoId: String, forceRefresh: Boolean): YouTubeResolvedStream =
        withContext(Dispatchers.IO) {
            val cleanId = videoId.trim()
            require(YouTubeSongSupport.isValidVideoId(cleanId)) { "無效的 YouTube 影片 ID" }
            val now = System.currentTimeMillis()
            val cacheKey = streamCacheKey(cleanId, maxHeight)
            if (!forceRefresh) {
                synchronized(streamCacheLock) {
                    val cached = streamCache[cacheKey]
                    if (cached != null && cached.expiresAtMs > now) {
                        return@withContext cached.stream
                    }
                }
            }

            ensureInitialized()
            val url = "https://www.youtube.com/watch?v=$cleanId"
            val extractor = ServiceList.YouTube.getStreamExtractor(url)
            extractor.fetchPage()

            val streamType = extractor.streamType
            if (streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM) {
                throw IllegalStateException("目前不支援播放 YouTube 直播串流")
            }

            val videoOnly = extractor.videoOnlyStreams.mapNotNull { vs ->
                val content = vs.content.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!vs.isUrl || vs.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return@mapNotNull null
                YouTubeStreamSelector.VideoCandidate(
                    url = content,
                    height = vs.height,
                    fps = vs.fps,
                    codec = vs.codec,
                    formatMime = vs.format?.mimeType,
                    bitrate = vs.bitrate,
                    isVideoOnly = true
                )
            }
            val muxed = extractor.videoStreams.mapNotNull { vs ->
                val content = vs.content.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!vs.isUrl || vs.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return@mapNotNull null
                YouTubeStreamSelector.VideoCandidate(
                    url = content,
                    height = vs.height,
                    fps = vs.fps,
                    codec = vs.codec,
                    formatMime = vs.format?.mimeType,
                    bitrate = vs.bitrate,
                    isVideoOnly = false
                )
            }
            val audios = extractor.audioStreams.mapNotNull { a ->
                val content = a.content.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (!a.isUrl || a.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP) return@mapNotNull null
                val trackType = a.audioTrackType
                val isOriginalOrDefault = trackType == null || trackType == AudioTrackType.ORIGINAL
                YouTubeStreamSelector.AudioCandidate(
                    url = content,
                    codec = a.codec,
                    formatMime = a.format?.mimeType,
                    averageBitrate = a.averageBitrate.takeIf { it > 0 } ?: a.bitrate,
                    isOriginalOrDefaultTrack = isOriginalOrDefault
                )
            }

            val selected = YouTubeStreamSelector.select(
                videoOnlyStreams = videoOnly,
                muxedVideoStreams = muxed,
                audioStreams = audios,
                hlsUrl = runCatching { extractor.hlsUrl }.getOrNull(),
                maxHeight = maxHeight
            ) ?: throw IllegalStateException("無法取得此 YouTube 影片的可播放串流")

            val resolved = YouTubeResolvedStream(
                videoId = cleanId,
                title = YouTubeSongSupport.sanitizeTitle(extractor.name, cleanId),
                uploader = YouTubeSongSupport.sanitizeUploader(extractor.uploaderName),
                durationMs = extractor.length.takeIf { it > 0L }?.times(1_000L),
                videoUrl = selected.videoUrl,
                separateAudioUrl = selected.separateAudioUrl
            )
            val urlExpireMs = listOfNotNull(
                extractUrlExpireMs(selected.videoUrl),
                extractUrlExpireMs(selected.separateAudioUrl)
            ).minOrNull()
            val expiresAtMs = if (urlExpireMs != null) {
                minOf(now + streamCacheTtlMs, urlExpireMs - 60_000L).coerceAtLeast(now + 5_000L)
            } else {
                now + streamCacheTtlMs
            }
            synchronized(streamCacheLock) {
                streamCache[cacheKey] = CachedStream(resolved, expiresAtMs)
            }
            resolved
        }

    override fun invalidateStreamCache(videoId: String) {
        val prefix = "${videoId.trim()}@"
        synchronized(streamCacheLock) {
            streamCache.entries.removeIf { it.key.startsWith(prefix) }
        }
    }

    private fun lookupSingleVideo(videoId: String): YouTubeSearchPage {
        val url = "https://www.youtube.com/watch?v=$videoId"
        val extractor = ServiceList.YouTube.getStreamExtractor(url)
        extractor.fetchPage()
        val isLive = extractor.streamType == StreamType.LIVE_STREAM ||
            extractor.streamType == StreamType.AUDIO_LIVE_STREAM
        val thumb = extractor.thumbnails
            .sortedByDescending { it.width }
            .firstOrNull { !it.url.isNullOrBlank() }
            ?.url
        val item = YouTubeSearchItem(
            videoId = videoId,
            songId = YouTubeSongSupport.songIdForVideo(videoId),
            title = YouTubeSongSupport.sanitizeTitle(extractor.name, videoId),
            uploader = YouTubeSongSupport.sanitizeUploader(extractor.uploaderName),
            durationMs = extractor.length.takeIf { it > 0L }?.times(1_000L),
            thumbnailUrl = thumb,
            viewCount = extractor.viewCount.coerceAtLeast(0L),
            isLive = isLive
        )
        return YouTubeSearchPage(items = listOf(item), nextPageToken = null)
    }

    companion object {
        private const val MAX_CACHED_PAGES = 20
        private const val MAX_CACHED_STREAMS = 16
        private const val DEFAULT_STREAM_CACHE_TTL_MS = 15 * 60 * 1_000L
        private val URL_EXPIRE_REGEX = Regex("[?&]expire=(\\d+)")
        private val initLock = Any()
        @Volatile
        private var initialized = false

        private fun streamCacheKey(videoId: String, maxHeight: Int): String = "$videoId@$maxHeight"

        internal fun extractUrlExpireMs(url: String?): Long? {
            if (url.isNullOrBlank()) return null
            val seconds = URL_EXPIRE_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return null
            return if (seconds > 0L) seconds * 1_000L else null
        }

        private fun ensureInitialized() {
            if (initialized) return
            synchronized(initLock) {
                if (initialized) return
                NewPipe.init(
                    YouTubeOkHttpDownloader.downloader,
                    Localization("zh", "TW"),
                    ContentCountry("TW")
                )
                initialized = true
            }
        }
    }
}
