package com.winktv.server

import com.winktv.data.db.FavoriteEntity
import com.winktv.data.db.FavoriteListEntity
import com.winktv.data.db.FavoriteListWithCount
import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.QueueEntryEntity
import com.winktv.data.db.SongEntity
import com.winktv.data.db.SqlQueryEscaper
import com.winktv.data.db.SungHistoryEntity
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.data.settings.KtvSettingsStore
import com.winktv.data.settings.PublicPlaybackSource
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.player.ChannelOutputMode
import com.winktv.domain.player.KtvPlaybackState
import com.winktv.domain.player.KtvPlayer
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.player.KtvTrack
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.player.VocalMode
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.domain.youtube.YouTubeCatalogService
import com.winktv.domain.youtube.YouTubeResolvedStream
import com.winktv.domain.youtube.YouTubeSongSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.UUID

object KtvPlayerStateWire {
    fun trackToMap(
        id: String,
        title: String,
        artists: List<String>,
        isYouTube: Boolean = false,
        preferredKeySemitones: Int? = null
    ): Map<String, Any?> = mapOf(
        "id" to id,
        "title" to title,
        "artists" to artists,
        "isYouTube" to isYouTube,
        "preferredKeySemitones" to preferredKeySemitones
    )

    fun toMap(state: KtvPlayerState): Map<String, Any?> = mapOf(
        "engine" to state.engine.name,
        "playbackState" to state.playbackState.name,
        "isPlaying" to state.isPlaying,
        "currentTrack" to state.currentTrack?.let {
            trackToMap(it.id, it.title, it.artists, it.isYouTube, it.preferredKeySemitones)
        },
        "positionMs" to state.positionMs,
        "durationMs" to state.durationMs,
        "vocalMode" to state.vocalMode.name,
        "keySemitones" to state.keySemitones,
        "appVolume" to state.appVolume,
        "maxAppVolume" to state.maxAppVolume,
        "systemVolume" to state.systemVolume,
        "systemVolumeMax" to state.systemVolumeMax,
        "playbackMode" to state.playbackMode.name,
        "channelMode" to state.channelMode.name,
        "trackChannelMap" to state.currentTrack?.channelMap?.name,
        "vocalSwitchSupported" to state.vocalSwitchSupported,
        "audioTrackCount" to state.audioTrackCount,
        "hasSidecarAudio" to state.hasSidecarAudio,
        "hasLyrics" to state.hasLyrics,
        "publicPlayback" to (state.currentTrack?.isPublicPlayback == true),
        "errorMessage" to state.errorMessage
    )
}

interface KtvControlBackend {
    suspend fun state(): KtvPlayerState
    suspend fun queue(): List<Map<String, Any?>>
    suspend fun songs(
        query: String,
        language: String?,
        artist: String?,
        type: String?,
        words: Int?,
        page: Int,
        pageSize: Int,
        duetOnly: Boolean = false,
        songCode: String? = null
    ): List<Map<String, Any?>>
    suspend fun languages(): List<String>
    suspend fun artists(type: String?, page: Int, pageSize: Int): List<String>
    suspend fun wordCounts(): List<Int>
    suspend fun recent(page: Int, pageSize: Int): List<Map<String, Any?>>
    suspend fun popular(page: Int, pageSize: Int): List<Map<String, Any?>>
    suspend fun favoriteLists(): List<Map<String, Any?>>
    suspend fun createFavoriteList(name: String): Map<String, Any?>
    suspend fun renameFavoriteList(listId: String, name: String): Map<String, Any?>
    suspend fun deleteFavoriteList(listId: String)
    suspend fun favorites(page: Int, pageSize: Int, listId: String? = null): List<Map<String, Any?>>
    suspend fun addFavorite(songId: String, listId: String? = null): List<String>
    suspend fun removeFavorite(songId: String, listId: String? = null): List<String>
    suspend fun setSongFavoriteLists(songId: String, listIds: List<String>): List<String>
    suspend fun history(page: Int, pageSize: Int): List<Map<String, Any?>>
    suspend fun add(songId: String, first: Boolean, requestedBy: String? = null): String
    suspend fun remove(entryId: String)
    suspend fun clearQueue()
    suspend fun reorder(entryId: String, position: Int)
    suspend fun setQueueKey(entryId: String, keySemitones: Int?): Int?
    suspend fun setSongPreferredKey(songId: String, keySemitones: Int?): Int?
    suspend fun command(name: String, value: Int? = null)
    suspend fun flipSongChannel(songId: String): ChannelMap
    suspend fun setSongChannelMap(songId: String, channelMap: ChannelMap): ChannelMap
    suspend fun cycleSongChannelMap(songId: String): ChannelMap
    suspend fun dispatchRemoteDpad(key: String)
    suspend fun startNext(): Boolean
    suspend fun bootstrap(): Map<String, Any?> = mapOf(
        "state" to KtvPlayerStateWire.toMap(state()),
        "queue" to queue(),
        "languages" to languages(),
        "wordCounts" to wordCounts(),
        "favoriteLists" to favoriteLists()
    )
    suspend fun youtubeSearch(query: String, nextPageToken: String? = null): Map<String, Any?>
    suspend fun addYouTube(
        videoId: String,
        title: String,
        uploader: String?,
        durationMs: Long?,
        first: Boolean,
        requestedBy: String? = null
    ): String
}

class SqliteKtvControlBackend(
    private val db: KtvDatabase,
    private val player: KtvPlayer,
    private val settingsStore: KtvSettingsStore? = null,
    private val onRemoteDpad: ((String) -> Unit)? = null,
    private val backgroundScope: CoroutineScope? = null,
    private val channelDetector: suspend (String, ChannelMap) -> ChannelMap? = { _, _ -> null },
    private val youtubeService: YouTubeCatalogService? = null,
    private val onPlaybackNotice: ((String) -> Unit)? = null
) : KtvControlBackend {
    private val queueMutex = Mutex()
    private val categoryCacheLock = Any()
    private var cachedLanguages: CachedCategory<List<String>>? = null
    private var cachedWordCounts: CachedCategory<List<Int>>? = null

    private data class CachedCategory<T>(val epoch: Long, val loadedAtMs: Long, val value: T)
    private val inFlightDetectIds = Collections.synchronizedSet(HashSet<String>())
    private var lastPublicSongId: String? = null
    private val recentPublicSongIds = ArrayDeque<String>()
    private var resolvingQueueEntryId: String? = null
    private var resolvingGen: Long = 0L
    private var startGeneration: Long = 0L

    private enum class StartMode {
        FORCE_NEXT,
        START_FROM_QUEUE_IF_NO_USER_TRACK,
        START_IDLE_PUBLIC_ONLY
    }

    override suspend fun state(): KtvPlayerState = player.state.value

    override suspend fun queue(): List<Map<String, Any?>> = queueMutex.withLock {
        withContext(Dispatchers.IO) {
            val entries = db.queueDao().all()
            if (entries.isEmpty()) return@withContext emptyList()
            val songIds = entries.map { it.songId }.distinct()
            val songsById = db.songDao().findByIds(songIds)
            val artistsBySong = db.artistDao().namesForSongs(songIds)
            val favMap = db.favoriteDao().pairsForSongs(songIds)
            entries.mapNotNull { entry ->
                val song = songsById[entry.songId] ?: return@mapNotNull null
                mapOf(
                    "id" to entry.id,
                    "position" to entry.position,
                    "available" to (entry.availableSnapshot && song.available),
                    "requestedBy" to entry.requestedBy,
                    "keySemitones" to entry.keySemitones,
                    "song" to songJson(song, favMap[song.id].orEmpty(), artistsBySong[song.id].orEmpty())
                )
            }
        }
    }

    override suspend fun songs(
        query: String,
        language: String?,
        artist: String?,
        type: String?,
        words: Int?,
        page: Int,
        pageSize: Int,
        duetOnly: Boolean,
        songCode: String?
    ): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val pattern = SqlQueryEscaper.toLikePattern(query)
        val rows = db.songDao().browseExtended(pattern, language, artist, type, words, duetOnly, pageSize, page * pageSize, songCode)
        mapSongsToJson(rows)
    }

    override suspend fun languages(): List<String> {
        val now = System.currentTimeMillis()
        val epoch = db.songsCacheEpoch
        synchronized(categoryCacheLock) {
            val hit = cachedLanguages
            if (hit != null && hit.epoch == epoch && now - hit.loadedAtMs < CATEGORY_CACHE_TTL_MS) {
                return hit.value
            }
        }
        val fresh = withContext(Dispatchers.IO) { db.songDao().availableLanguages() }
        synchronized(categoryCacheLock) {
            cachedLanguages = CachedCategory(epoch, System.currentTimeMillis(), fresh)
        }
        return fresh
    }

    override suspend fun artists(type: String?, page: Int, pageSize: Int) = withContext(Dispatchers.IO) {
        db.artistDao().pageByCategory(type, pageSize, page * pageSize).map { it.name }
    }

    override suspend fun wordCounts(): List<Int> {
        val now = System.currentTimeMillis()
        val epoch = db.songsCacheEpoch
        synchronized(categoryCacheLock) {
            val hit = cachedWordCounts
            if (hit != null && hit.epoch == epoch && now - hit.loadedAtMs < CATEGORY_CACHE_TTL_MS) {
                return hit.value
            }
        }
        val fresh = withContext(Dispatchers.IO) { db.songDao().availableWordCounts() }
        synchronized(categoryCacheLock) {
            cachedWordCounts = CachedCategory(epoch, System.currentTimeMillis(), fresh)
        }
        return fresh
    }

    override suspend fun bootstrap(): Map<String, Any?> {
        val st = KtvPlayerStateWire.toMap(state())
        val q = queue()
        val langs = languages()
        val words = wordCounts()
        val favLists = favoriteLists()
        return mapOf(
            "state" to st,
            "queue" to q,
            "languages" to langs,
            "wordCounts" to words,
            "favoriteLists" to favLists
        )
    }

    override suspend fun recent(page: Int, pageSize: Int): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        mapSongsToJson(db.songDao().recentFiltered(null, pageSize, page * pageSize))
    }

    override suspend fun popular(page: Int, pageSize: Int): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        mapSongsToJson(db.songDao().popularFiltered(null, pageSize, page * pageSize))
    }

    override suspend fun favoriteLists(): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val dao = db.favoriteDao()
        dao.ensureDefaultList()
        dao.allListsWithCount().map { favoriteListJson(it) }
    }

    override suspend fun createFavoriteList(name: String): Map<String, Any?> = withContext(Dispatchers.IO) {
        val cleanName = sanitizeFavoriteListName(name)
        db.withTransaction {
            val dao = db.favoriteDao()
            dao.ensureDefaultList()
            require(dao.findListByNameIgnoreCase(cleanName) == null) { "已存在相同名稱的個人項目：$cleanName" }
            val entity = FavoriteListEntity(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                sortOrder = dao.maxSortOrder() + 1,
                createdAt = System.currentTimeMillis()
            )
            dao.insertList(entity)
            favoriteListJson(
                FavoriteListWithCount(
                    id = entity.id,
                    name = entity.name,
                    sortOrder = entity.sortOrder,
                    createdAt = entity.createdAt,
                    songCount = 0
                )
            )
        }
    }

    override suspend fun renameFavoriteList(listId: String, name: String): Map<String, Any?> = withContext(Dispatchers.IO) {
        val cleanId = listId.trim()
        require(cleanId.isNotEmpty() && cleanId != FavoriteListEntity.DEFAULT_LIST_ID) { "預設收藏不可重新命名" }
        val cleanName = sanitizeFavoriteListName(name)
        db.withTransaction {
            val dao = db.favoriteDao()
            dao.findListById(cleanId) ?: throw NoSuchElementException("找不到個人項目")
            val conflict = dao.findListByNameIgnoreCase(cleanName)
            require(conflict == null || conflict.id == cleanId) { "已存在相同名稱的個人項目：$cleanName" }
            dao.renameList(cleanId, cleanName)
            val updated = dao.allListsWithCount().firstOrNull { it.id == cleanId }
                ?: throw NoSuchElementException("找不到個人項目")
            favoriteListJson(updated)
        }
    }

    override suspend fun deleteFavoriteList(listId: String) = withContext(Dispatchers.IO) {
        val cleanId = listId.trim()
        require(cleanId.isNotEmpty() && cleanId != FavoriteListEntity.DEFAULT_LIST_ID) { "預設收藏不可刪除" }
        db.withTransaction {
            val dao = db.favoriteDao()
            dao.findListById(cleanId) ?: throw NoSuchElementException("找不到個人項目")
            dao.deleteItemsByList(cleanId)
            dao.deleteListById(cleanId)
        }
        Unit
    }

    override suspend fun favorites(page: Int, pageSize: Int, listId: String?): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val dao = db.favoriteDao()
        dao.ensureDefaultList()
        val cleanListId = listId?.trim()?.takeIf { it.isNotEmpty() }
        val rows = if (cleanListId == null) {
            dao.pageSongs(pageSize, page * pageSize)
        } else {
            dao.pageSongsByList(cleanListId, pageSize, page * pageSize)
        }
        mapSongsToJson(rows)
    }

    override suspend fun addFavorite(songId: String, listId: String?): List<String> = withContext(Dispatchers.IO) {
        val targetListId = listId?.trim()?.takeIf { it.isNotEmpty() } ?: FavoriteListEntity.DEFAULT_LIST_ID
        db.withTransaction {
            val dao = db.favoriteDao()
            dao.ensureDefaultList()
            val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            require(dao.findListById(targetListId) != null) { "找不到指定的個人項目" }
            dao.insert(FavoriteEntity(targetListId, song.id, System.currentTimeMillis()))
            dao.listIdsForSong(song.id)
        }
    }

    override suspend fun removeFavorite(songId: String, listId: String?): List<String> = withContext(Dispatchers.IO) {
        val cleanListId = listId?.trim()?.takeIf { it.isNotEmpty() }
        val dao = db.favoriteDao()
        if (cleanListId == null) {
            dao.delete(songId)
        } else {
            dao.deleteFromList(cleanListId, songId)
        }
        dao.listIdsForSong(songId)
    }

    override suspend fun setSongFavoriteLists(songId: String, listIds: List<String>): List<String> = withContext(Dispatchers.IO) {
        db.withTransaction {
            val dao = db.favoriteDao()
            dao.ensureDefaultList()
            val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            val validIds = dao.allLists().map { it.id }.toSet()
            val desired = listIds.map { it.trim() }.filter { it in validIds }.toSet()
            val current = dao.listIdsForSong(song.id).toSet()
            val toRemove = current - desired
            val toAdd = desired - current
            toRemove.forEach { dao.deleteFromList(it, song.id) }
            val now = System.currentTimeMillis()
            toAdd.forEach { dao.insert(FavoriteEntity(it, song.id, now)) }
            dao.listIdsForSong(song.id)
        }
    }

    override suspend fun history(page: Int, pageSize: Int): List<Map<String, Any?>> = withContext(Dispatchers.IO) {
        val rows = db.sungHistoryDao().pageRecent(pageSize, page * pageSize)
        if (rows.isEmpty()) return@withContext emptyList()
        val songIds = rows.map { it.songId }.distinct()
        val favMap = db.favoriteDao().pairsForSongs(songIds)
        val artistsBySong = db.artistDao().namesForSongs(songIds)
        rows.map { row ->
            val isYt = row.volumeId == YouTubeSongSupport.YOUTUBE_VOLUME_ID || YouTubeSongSupport.isYouTubePath(row.path)
            val dbArtists = if (isYt) emptyList() else artistsBySong[row.songId].orEmpty()
            val displayArtists = if (dbArtists.isNotEmpty()) dbArtists
            else if (isYt && row.fileName.isNotBlank()) listOf(row.fileName)
            else emptyList()
            val songFavLists = favMap[row.songId].orEmpty()
            mapOf(
                "historyId" to row.historyId,
                "playedAt" to row.playedAt,
                "song" to mapOf(
                    "id" to row.songId,
                    "title" to row.title,
                    "artists" to displayArtists,
                    "language" to row.language,
                    "type" to row.category,
                    "wordCount" to row.wordCount,
                    "available" to row.available,
                    "playCount" to row.playCount,
                    "path" to row.path,
                    "songCode" to row.songCode,
                    "source" to if (isYt) "youtube" else "local",
                    "isFavorite" to songFavLists.isNotEmpty(),
                    "favoriteListIds" to songFavLists
                )
            )
        }
    }

    override suspend fun add(songId: String, first: Boolean, requestedBy: String?): String {
        var shouldStart = false
        var isYt = false
        var addedSong: SongEntity? = null
        val entryId = queueMutex.withLock {
            withContext(Dispatchers.IO) {
                val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
                addedSong = song
                isYt = YouTubeSongSupport.isYouTubeSong(song)
                require(song.available && (isYt || isReadableFile(song.path))) { "歌曲檔案目前無法讀取" }
                val cleanRequester = sanitizeRequester(requestedBy)
                val dao = db.queueDao()
                val newId = UUID.randomUUID().toString()
                db.withTransaction {
                    val pos = if (first) 0 else dao.maxPosition() + 1
                    if (first) dao.shiftDownForInsertFirst()
                    val presetKey = song.preferredKeySemitones?.coerceIn(-6, 6)
                    dao.insert(QueueEntryEntity(newId, songId, pos, System.currentTimeMillis(), first, true, cleanRequester, presetKey))
                }
                val currentTrack = player.state.value.currentTrack
                shouldStart = currentTrack == null || currentTrack.isPublicPlayback
                if (shouldStart && first && resolvingQueueEntryId != null) {
                    // 插播於待機/公播期間應優先取代正在解析中的舊 YouTube 曲目
                    startGeneration++
                    resolvingQueueEntryId = null
                    resolvingGen = 0L
                }
                newId
            }
        }
        if (shouldStart) {
            if (isYt && backgroundScope != null) {
                backgroundScope.launch { startNextInternal(StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK) }
            } else {
                startNextInternal(StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK)
            }
        } else if (!isYt) {
            addedSong?.let { scheduleAutoDetectIfNeeded(it) }
        }
        return entryId
    }

    override suspend fun youtubeSearch(query: String, nextPageToken: String?): Map<String, Any?> {
        val service = youtubeService ?: throw IllegalStateException("YouTube 搜尋服務尚未啟用")
        val page = service.search(query, nextPageToken)
        return mapOf(
            "items" to page.items.map { item ->
                mapOf(
                    "videoId" to item.videoId,
                    "songId" to item.songId,
                    "title" to item.title,
                    "uploader" to item.uploader,
                    "durationMs" to item.durationMs,
                    "thumbnailUrl" to item.thumbnailUrl,
                    "viewCount" to item.viewCount,
                    "isLive" to item.isLive
                )
            },
            "nextPageToken" to page.nextPageToken
        )
    }

    override suspend fun addYouTube(
        videoId: String,
        title: String,
        uploader: String?,
        durationMs: Long?,
        first: Boolean,
        requestedBy: String?
    ): String {
        val cleanId = videoId.trim()
        require(YouTubeSongSupport.isValidVideoId(cleanId)) { "無效的 YouTube 影片 ID" }
        val now = System.currentTimeMillis()
        val entity = YouTubeSongSupport.buildSongEntity(
            videoId = cleanId,
            title = title,
            uploader = uploader,
            durationMs = durationMs,
            now = now
        )
        val cleanRequester = sanitizeRequester(requestedBy)
        var shouldStart = false
        val entryId = queueMutex.withLock {
            withContext(Dispatchers.IO) {
                val dao = db.queueDao()
                val newId = UUID.randomUUID().toString()
                db.withTransaction {
                    val inserted = db.songDao().insertIfNew(entity)
                    if (inserted == -1L) {
                        db.songDao().refreshYouTubeMetadata(
                            id = entity.id,
                            title = entity.title,
                            uploader = entity.fileName,
                            durationMs = entity.durationMs,
                            modifiedAt = now
                        )
                    }
                    val pos = if (first) 0 else dao.maxPosition() + 1
                    if (first) dao.shiftDownForInsertFirst()
                    val existingPrefKey = db.songDao().findById(entity.id)?.preferredKeySemitones?.coerceIn(-6, 6)
                    dao.insert(QueueEntryEntity(newId, entity.id, pos, now, first, true, cleanRequester, existingPrefKey))
                }
                val currentTrack = player.state.value.currentTrack
                shouldStart = currentTrack == null || currentTrack.isPublicPlayback
                if (shouldStart && first && resolvingQueueEntryId != null) {
                    startGeneration++
                    resolvingQueueEntryId = null
                    resolvingGen = 0L
                }
                newId
            }
        }
        if (shouldStart) {
            if (backgroundScope != null) {
                backgroundScope.launch { startNextInternal(StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK) }
            } else {
                startNextInternal(StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK)
            }
        }
        return entryId
    }

    override suspend fun remove(entryId: String) = queueMutex.withLock {
        withContext(Dispatchers.IO) {
            db.withTransaction {
                db.queueDao().delete(entryId)
                normalizeQueue()
            }
        }
    }

    override suspend fun clearQueue() = queueMutex.withLock {
        withContext(Dispatchers.IO) {
            startGeneration++
            resolvingQueueEntryId = null
            resolvingGen = 0L
            db.queueDao().clearAll()
        }
    }

    override suspend fun reorder(entryId: String, position: Int) = queueMutex.withLock {
        withContext(Dispatchers.IO) {
            db.withTransaction {
                val rows = db.queueDao().all().toMutableList()
                val item = rows.firstOrNull { it.id == entryId } ?: throw NoSuchElementException("找不到待播項目")
                rows.remove(item)
                rows.add(position.coerceIn(0, rows.size), item)
                rows.forEachIndexed { index, row -> db.queueDao().setPosition(row.id, index) }
            }
        }
    }

    override suspend fun setQueueKey(entryId: String, keySemitones: Int?): Int? = queueMutex.withLock {
        withContext(Dispatchers.IO) {
            db.queueDao().find(entryId) ?: throw NoSuchElementException("找不到待播項目")
            val clamped = keySemitones?.coerceIn(-6, 6)
            db.queueDao().setKeySemitones(entryId, clamped)
            clamped
        }
    }

    override suspend fun setSongPreferredKey(songId: String, keySemitones: Int?): Int? {
        val clamped = keySemitones?.coerceIn(-6, 6)
        withContext(Dispatchers.IO) {
            db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            db.songDao().updatePreferredKey(songId, clamped)
        }
        if (player.state.value.currentTrack?.id == songId) {
            player.setCurrentTrackPreferredKey(clamped)
        }
        return clamped
    }

    override suspend fun command(name: String, value: Int?) {
        if (name == "next") {
            startNext()
            return
        }
        if (name == "clearQueue") {
            clearQueue()
            return
        }
        if (name == "flipChannel") {
            val currentId = player.state.value.currentTrack?.id
                ?: throw IllegalStateException("目前沒有播放中的歌曲")
            flipSongChannel(currentId)
            return
        }
        if (name == "songChannelMap") {
            val currentTrack = player.state.value.currentTrack
                ?: throw IllegalStateException("目前沒有播放中的歌曲")
            val target = when (value) {
                0 -> ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
                1 -> ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
                2 -> ChannelMap.STEREO_VOCAL_CANCEL
                null -> currentTrack.channelMap.nextCycle()
                else -> throw IllegalArgumentException("無效的歌曲聲道類型：$value")
            }
            setSongChannelMap(currentTrack.id, target)
            return
        }
        if (name == "toggle" || name == "play") {
            val currentTrack = player.state.value.currentTrack
            if (currentTrack == null && startNext()) {
                return
            }
        }
        when (name) {
            "toggle" -> player.togglePlayPause()
            "play" -> player.play()
            "pause" -> player.pause()
            "replay" -> player.replay()
            "seek" -> player.seekTo((value ?: 0).toLong().coerceAtLeast(0L))
            "playbackMode" -> player.setPlaybackMode(if (value == 1) PlaybackMode.LOOP_SINGLE else PlaybackMode.SEQUENCE)
            "vocal" -> {
                require(player.state.value.vocalSwitchSupported) { "此歌曲為單聲道且無伴唱音軌，無法切換原唱／伴唱" }
                player.setVocalMode(if (value == 1) VocalMode.ORIGINAL else VocalMode.ACCOMPANIMENT)
            }
            "channelMode" -> {
                val next = when (value) {
                    0 -> ChannelOutputMode.NORMAL
                    1 -> ChannelOutputMode.FLIPPED
                    2 -> ChannelOutputMode.STEREO
                    3 -> ChannelOutputMode.VOCAL_CANCEL
                    null -> when (player.state.value.channelMode) {
                        ChannelOutputMode.NORMAL -> ChannelOutputMode.FLIPPED
                        ChannelOutputMode.FLIPPED -> ChannelOutputMode.STEREO
                        ChannelOutputMode.STEREO -> ChannelOutputMode.VOCAL_CANCEL
                        ChannelOutputMode.VOCAL_CANCEL -> ChannelOutputMode.NORMAL
                    }
                    else -> throw IllegalArgumentException("無效的聲道模式：$value")
                }
                player.setChannelMode(next)
            }
            "key" -> player.setKeySemitones((value ?: 0).coerceIn(-6, 6))
            "keyUp" -> player.setKeySemitones((player.state.value.keySemitones + 1).coerceAtMost(6))
            "keyDown" -> player.setKeySemitones((player.state.value.keySemitones - 1).coerceAtLeast(-6))
            "volume" -> {
                player.setAppVolume((value ?: 100).coerceIn(0, 100))
                settingsStore?.saveLastAppVolume(player.state.value.appVolume)
            }
            "volumeUp" -> {
                player.setAppVolume((player.state.value.appVolume + 5).coerceAtMost(100))
                settingsStore?.saveLastAppVolume(player.state.value.appVolume)
            }
            "volumeDown" -> {
                player.setAppVolume((player.state.value.appVolume - 5).coerceAtLeast(0))
                settingsStore?.saveLastAppVolume(player.state.value.appVolume)
            }
            "systemVolume" -> player.setSystemVolume(value ?: player.state.value.systemVolume)
            else -> throw IllegalArgumentException("未知播放器命令：$name")
        }
    }

    override suspend fun flipSongChannel(songId: String): ChannelMap {
        val next = withContext(Dispatchers.IO) {
            val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            val current = ChannelMap.fromNameOrDefault(song.channelMap)
            val flipped = if (current == ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL) {
                ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
            } else {
                ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
            }
            db.songDao().updateChannelMapWithSource(song.id, flipped.name, ChannelMapSource.MANUAL.name)
            flipped
        }
        if (player.state.value.currentTrack?.id == songId) {
            player.setCurrentTrackChannelMap(next)
        }
        return next
    }

    override suspend fun setSongChannelMap(songId: String, channelMap: ChannelMap): ChannelMap {
        withContext(Dispatchers.IO) {
            val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            db.songDao().updateChannelMapWithSource(song.id, channelMap.name, ChannelMapSource.MANUAL.name)
        }
        if (player.state.value.currentTrack?.id == songId) {
            player.setCurrentTrackChannelMap(channelMap)
        }
        return channelMap
    }

    override suspend fun cycleSongChannelMap(songId: String): ChannelMap {
        val next = withContext(Dispatchers.IO) {
            val song = db.songDao().findById(songId) ?: throw NoSuchElementException("找不到歌曲")
            val cycled = ChannelMap.fromNameOrDefault(song.channelMap).nextCycle()
            db.songDao().updateChannelMapWithSource(song.id, cycled.name, ChannelMapSource.MANUAL.name)
            cycled
        }
        if (player.state.value.currentTrack?.id == songId) {
            player.setCurrentTrackChannelMap(next)
        }
        return next
    }

    override suspend fun dispatchRemoteDpad(key: String) {
        val clean = key.trim().lowercase()
        require(clean in VALID_DPAD_KEYS) { "未知方向鍵：$key" }
        onRemoteDpad?.invoke(clean)
    }

    override suspend fun startNext(): Boolean = startNextInternal(StartMode.FORCE_NEXT)

    private sealed class NextResolutionStep {
        data class Completed(val started: Boolean) : NextResolutionStep()
        data class NeedsYouTubeResolve(
            val row: QueueEntryEntity,
            val song: SongEntity,
            val videoId: String,
            val gen: Long,
            val wasPublic: Boolean
        ) : NextResolutionStep()
    }

    private suspend fun startNextInternal(mode: StartMode): Boolean = withContext(Dispatchers.IO) {
        while (true) {
            val step: NextResolutionStep = queueMutex.withLock {
                val active = player.state.value.currentTrack
                when (mode) {
                    StartMode.START_IDLE_PUBLIC_ONLY -> {
                        if (active != null || resolvingQueueEntryId != null) {
                            return@withLock NextResolutionStep.Completed(false)
                        }
                    }
                    StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK -> {
                        if ((active != null && !active.isPublicPlayback) || resolvingQueueEntryId != null) {
                            return@withLock NextResolutionStep.Completed(false)
                        }
                    }
                    StartMode.FORCE_NEXT -> Unit
                }
                val gen = ++startGeneration
                val dao = db.queueDao()
                val settings = settingsStore?.load() ?: KtvSettingsSnapshot()
                val removeUnavailable = settings.removeUnavailableFromQueue
                val wasPublic = active?.isPublicPlayback == true
                val rows = dao.all()
                for (row in rows) {
                    val song = db.songDao().findById(row.songId)
                    if (song == null) {
                        dao.delete(row.id)
                        continue
                    }
                    if (YouTubeSongSupport.isYouTubeSong(song)) {
                        val videoId = YouTubeSongSupport.extractVideoIdFromSongPath(song.path)
                        val ytSvc = youtubeService
                        if (videoId == null || ytSvc == null) {
                            dao.delete(row.id)
                            normalizeQueue()
                            onPlaybackNotice?.invoke("YouTube 播放服務不可用，已略過《${song.title}》")
                            continue
                        }
                        resolvingQueueEntryId = row.id
                        resolvingGen = gen
                        return@withLock NextResolutionStep.NeedsYouTubeResolve(
                            row = row,
                            song = song,
                            videoId = videoId,
                            gen = gen,
                            wasPublic = wasPublic
                        )
                    }
                    if (!song.available || !isReadableFile(song.path)) {
                        db.songDao().markUnavailable(song.id)
                        if (removeUnavailable) {
                            dao.delete(row.id)
                        } else {
                            dao.markSongUnavailable(song.id)
                        }
                        continue
                    }

                    db.withTransaction {
                        dao.delete(row.id)
                        normalizeQueue()
                    }
                    lastPublicSongId = null
                    val artists = db.artistDao().namesForSong(song.id)
                    val presetKey = row.keySemitones?.coerceIn(-6, 6)
                    val track = song.toTrack(artists, isPublicPlayback = false, initialKeySemitones = presetKey)
                    player.setPlaylist(listOf(track), playWhenReady = true)
                    if (wasPublic) {
                        player.setVocalMode(settings.defaultVocalMode)
                    }
                    scheduleAutoDetectIfNeeded(song)
                    dao.all().firstOrNull()?.let { upcoming ->
                        db.songDao().findById(upcoming.songId)?.let { scheduleAutoDetectIfNeeded(it) }
                    }
                    return@withLock NextResolutionStep.Completed(true)
                }
                normalizeQueue()
                if (mode == StartMode.START_FROM_QUEUE_IF_NO_USER_TRACK && wasPublic) {
                    return@withLock NextResolutionStep.Completed(false)
                }
                if (settings.publicPlaybackEnabled && startPublicPlaybackLocked(settings)) {
                    return@withLock NextResolutionStep.Completed(true)
                }
                lastPublicSongId = null
                player.setPlaylist(emptyList())
                NextResolutionStep.Completed(false)
            }

            when (step) {
                is NextResolutionStep.Completed -> return@withContext step.started
                is NextResolutionStep.NeedsYouTubeResolve -> {
                    val ytSvc = youtubeService
                    val resolveResult = if (ytSvc != null) {
                        runCatching { ytSvc.resolvePlayback(step.videoId) }
                    } else {
                        Result.failure(IllegalStateException("YouTube 播放服務不可用"))
                    }
                    val postStep = queueMutex.withLock {
                        if (resolvingQueueEntryId == step.row.id && resolvingGen == step.gen) {
                            resolvingQueueEntryId = null
                            resolvingGen = 0L
                        }
                        if (startGeneration != step.gen) {
                            return@withLock true to false
                        }
                        val dao = db.queueDao()
                        val stillQueued = dao.find(step.row.id) != null
                        if (!stillQueued) {
                            return@withLock false to false
                        }
                        if (resolveResult.isFailure) {
                            dao.delete(step.row.id)
                            normalizeQueue()
                            onPlaybackNotice?.invoke(
                                "YouTube 解析失敗《${step.song.title}》：${resolveResult.exceptionOrNull()?.message ?: "請檢查網路連線"}"
                            )
                            return@withLock false to false
                        }
                        val resolved = resolveResult.getOrThrow()
                        val settings = settingsStore?.load() ?: KtvSettingsSnapshot()
                        db.withTransaction {
                            dao.delete(step.row.id)
                            normalizeQueue()
                        }
                        lastPublicSongId = null
                        val presetKey = step.row.keySemitones?.coerceIn(-6, 6)
                        val track = step.song.toYouTubeTrack(resolved, initialKeySemitones = presetKey)
                        player.setPlaylist(listOf(track), playWhenReady = true)
                        if (step.wasPublic) {
                            player.setVocalMode(settings.defaultVocalMode)
                        }
                        true to true
                    }
                    if (postStep.first) return@withContext postStep.second
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        false
    }

    suspend fun handlePlaybackError(failedSongId: String?): Boolean = withContext(Dispatchers.IO) {
        val shouldAdvance = queueMutex.withLock {
            val currentState = player.state.value
            if (currentState.playbackState != KtvPlaybackState.ERROR ||
                (failedSongId != null && currentState.currentTrack?.id != failedSongId)
            ) {
                return@withLock false
            }
            if (failedSongId != null) {
                val song = db.songDao().findById(failedSongId)
                if (song != null) {
                    if (YouTubeSongSupport.isYouTubeSong(song)) {
                        YouTubeSongSupport.extractVideoIdFromSongPath(song.path)?.let { vid ->
                            youtubeService?.invalidateStreamCache(vid)
                        }
                    } else if (!isReadableFile(song.path)) {
                        db.songDao().markUnavailable(song.id)
                        db.queueDao().markSongUnavailable(song.id)
                    }
                }
            }
            true
        }
        if (shouldAdvance) startNextInternal(StartMode.FORCE_NEXT) else false
    }

    suspend fun startIdlePublicPlaybackIfNeeded(): Boolean = startNextInternal(StartMode.START_IDLE_PUBLIC_ONLY)

    suspend fun recordSongPlayed(songId: String, playedAtMs: Long = System.currentTimeMillis()) {
        db.withTransaction {
            db.songDao().incrementPlayCount(songId, playedAtMs)
            db.sungHistoryDao().insert(SungHistoryEntity(songId = songId, playedAt = playedAtMs))
        }
    }

    suspend fun onPublicPlaybackSettingsChanged(previous: KtvSettingsSnapshot, updated: KtvSettingsSnapshot) {
        val action: Int = queueMutex.withLock {
            withContext(Dispatchers.IO) {
                val current = player.state.value.currentTrack
                if (!updated.publicPlaybackEnabled) {
                    if (current?.isPublicPlayback == true) {
                        lastPublicSongId = null
                        player.setPlaylist(emptyList())
                    }
                    return@withContext 0
                }
                if (previous.publicPlaybackSource != updated.publicPlaybackSource) {
                    lastPublicSongId = null
                    recentPublicSongIds.clear()
                    if (current == null || current.isPublicPlayback) {
                        return@withContext 1
                    }
                } else if (current == null) {
                    return@withContext 1
                }
                if (current.isPublicPlayback && previous.publicPlaybackVocalMode != updated.publicPlaybackVocalMode) {
                    player.setVocalMode(updated.publicPlaybackVocalMode)
                }
                0
            }
        }
        if (action == 1) {
            startNextInternal(StartMode.FORCE_NEXT)
        }
    }

    private suspend fun startPublicPlaybackLocked(settings: KtvSettingsSnapshot): Boolean {
        val candidates = when (settings.publicPlaybackSource) {
            PublicPlaybackSource.POPULAR -> {
                val topPlayed = db.songDao().listPopularForPublicPlayback(PUBLIC_POPULAR_LIMIT)
                topPlayed.ifEmpty { db.songDao().listAvailableRandom(PUBLIC_POPULAR_LIMIT) }
            }
            PublicPlaybackSource.FAVORITES -> {
                val favLocal = db.favoriteDao().pageSongs(PUBLIC_PLAYBACK_LIMIT, 0)
                    .filter { !YouTubeSongSupport.isYouTubeSong(it) && it.available && isReadableFile(it.path) }
                when {
                    favLocal.isNotEmpty() -> favLocal
                    db.favoriteDao().count() > 0 -> db.songDao().listAvailableRandom(PUBLIC_PLAYBACK_LIMIT)
                    else -> {
                        onPlaybackNotice?.invoke("「我的最愛」目前沒有歌曲，請先加入收藏後再隨機輪播")
                        emptyList()
                    }
                }
            }
            PublicPlaybackSource.ALL_SONGS -> db.songDao().listAvailableRandom(PUBLIC_PLAYBACK_LIMIT)
        }
        val eligible = candidates.filter { !YouTubeSongSupport.isYouTubeSong(it) && it.available && isReadableFile(it.path) }
        if (eligible.isEmpty()) return false

        val recentSet = recentPublicSongIds.toSet()
        val pool = eligible.filter { it.id != lastPublicSongId && it.id !in recentSet }
            .ifEmpty {
                recentPublicSongIds.clear()
                eligible.filter { it.id != lastPublicSongId }.ifEmpty { eligible }
            }
        val picked = pool[kotlin.random.Random.nextInt(pool.size)]
        lastPublicSongId = picked.id
        val maxHistory = minOf(20, (eligible.size - 1).coerceAtLeast(1))
        recentPublicSongIds.addLast(picked.id)
        while (recentPublicSongIds.size > maxHistory) {
            recentPublicSongIds.removeFirst()
        }

        val artists = db.artistDao().namesForSong(picked.id)
        val track = picked.toTrack(artists, isPublicPlayback = true)
        player.setPlaylist(listOf(track), playWhenReady = true)
        player.setVocalMode(settings.publicPlaybackVocalMode)
        scheduleAutoDetectIfNeeded(picked)
        return true
    }

    private fun scheduleAutoDetectIfNeeded(song: SongEntity) {
        if (YouTubeSongSupport.isYouTubeSong(song)) return
        val scope = backgroundScope ?: return
        val enabled = settingsStore?.load()?.autoDetectChannelMap ?: true
        if (!enabled) return
        if (song.channelMapSource != ChannelMapSource.DEFAULT.name) return
        if (!song.accompanimentPath.isNullOrBlank()) return
        if (!isReadableFile(song.path)) return
        if (!inFlightDetectIds.add(song.id)) return

        scope.launch(Dispatchers.IO) {
            try {
                delay(1_500L)
                val fallback = settingsStore?.load()?.defaultChannelMap ?: ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
                val detected = channelDetector(song.path, fallback) ?: return@launch
                val updated = db.songDao().updateChannelMapIfDefault(song.id, detected.name, ChannelMapSource.AUTO.name)
                if (updated > 0) {
                    val st = player.state.value
                    if (st.currentTrack?.id == song.id &&
                        st.audioTrackCount < 2 &&
                        !st.hasSidecarAudio &&
                        st.channelMode == ChannelOutputMode.NORMAL &&
                        st.currentTrack.channelMap != detected
                    ) {
                        player.setCurrentTrackChannelMap(detected)
                    }
                }
            } catch (_: Exception) {
            } finally {
                inFlightDetectIds.remove(song.id)
            }
        }
    }

    private suspend fun normalizeQueue() {
        db.queueDao().all().forEachIndexed { index, entry -> db.queueDao().setPosition(entry.id, index) }
    }

    private fun isReadableFile(path: String): Boolean = try {
        val f = File(path)
        f.isFile && f.canRead()
    } catch (_: Exception) {
        false
    }

    private suspend fun mapSongsToJson(rows: List<SongEntity>): List<Map<String, Any?>> {
        if (rows.isEmpty()) return emptyList()
        val songIds = rows.map { it.id }.distinct()
        val favMap = db.favoriteDao().pairsForSongs(songIds)
        val localIds = rows.filter { !YouTubeSongSupport.isYouTubeSong(it) }.map { it.id }
        val artistsBySong = db.artistDao().namesForSongs(localIds)
        return rows.map { s ->
            songJson(s, favMap[s.id].orEmpty(), artistsBySong[s.id].orEmpty())
        }
    }

    private fun favoriteListJson(item: FavoriteListWithCount): Map<String, Any?> = mapOf(
        "id" to item.id,
        "name" to item.name,
        "isDefault" to (item.id == FavoriteListEntity.DEFAULT_LIST_ID),
        "sortOrder" to item.sortOrder,
        "songCount" to item.songCount
    )

    private fun songJson(s: SongEntity, favoriteListIds: List<String>, dbArtists: List<String>): Map<String, Any?> {
        val isYt = YouTubeSongSupport.isYouTubeSong(s)
        return mapOf(
            "id" to s.id,
            "title" to s.title,
            "artists" to YouTubeSongSupport.displayArtists(s, if (isYt) emptyList() else dbArtists),
            "language" to s.language,
            "type" to s.category,
            "wordCount" to s.wordCount,
            "pinyinInitial" to s.pinyinInitial,
            "available" to s.available,
            "playCount" to s.playCount,
            "songCode" to s.songCode,
            "source" to if (isYt) "youtube" else "local",
            "durationMs" to s.durationMs,
            "isFavorite" to favoriteListIds.isNotEmpty(),
            "favoriteListIds" to favoriteListIds,
            "channelMap" to s.channelMap,
            "channelMapSource" to s.channelMapSource,
            "preferredKeySemitones" to s.preferredKeySemitones,
            "hasLyrics" to (!isYt && !s.lyricsPath.isNullOrBlank()),
            "hasSidecarAudio" to (!isYt && !s.accompanimentPath.isNullOrBlank())
        )
    }

    companion object {
        private const val MAX_REQUESTER_LENGTH = 24
        private const val MAX_FAVORITE_LIST_NAME_LENGTH = 16
        private const val PUBLIC_PLAYBACK_LIMIT = 500
        private const val PUBLIC_POPULAR_LIMIT = 50
        private const val CATEGORY_CACHE_TTL_MS = 60_000L
        private val VALID_DPAD_KEYS = setOf("up", "down", "left", "right", "ok", "back", "home")

        fun sanitizeFavoriteListName(raw: String?): String {
            val clean = (raw ?: "")
                .replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_FAVORITE_LIST_NAME_LENGTH)
            require(clean.isNotEmpty()) { "個人項目名稱不可為空" }
            require(clean != "全部") { "項目名稱不可使用保留字「全部」" }
            return clean
        }

        fun sanitizeRequester(raw: String?): String? {
            if (raw == null) return null
            val clean = raw
                .replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (clean.isEmpty()) return null
            return clean.take(MAX_REQUESTER_LENGTH)
        }
    }

    private fun SongEntity.toTrack(
        artists: List<String>,
        isPublicPlayback: Boolean = false,
        initialKeySemitones: Int? = null
    ): KtvTrack {
        val accPath = accompanimentPath?.takeIf { isReadableFile(it) }
        val lrcPath = lyricsPath?.takeIf { isReadableFile(it) }
        val fallbackMap = try {
            ChannelMap.valueOf(channelMap)
        } catch (_: Exception) {
            ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
        }
        val parsedVocalTrack = VocalTrackSetting.fromCode(vocalTrack)
        val effectiveMap = if (parsedVocalTrack != VocalTrackSetting.UNSPECIFIED) {
            parsedVocalTrack.toChannelMap(fallbackMap)
        } else {
            fallbackMap
        }
        return KtvTrack(
            id = id,
            sourceUri = path,
            title = title,
            channelMap = effectiveMap,
            accompanimentPath = accPath,
            lyricsPath = lrcPath,
            artists = artists,
            language = language,
            category = category,
            wordCount = wordCount,
            isPublicPlayback = isPublicPlayback,
            isYouTube = false,
            vocalTrack = parsedVocalTrack,
            volumeOffsetDb = volumeOffset,
            initialKeySemitones = initialKeySemitones?.coerceIn(-6, 6),
            preferredKeySemitones = preferredKeySemitones?.coerceIn(-6, 6)
        )
    }

    private fun SongEntity.toYouTubeTrack(
        resolved: YouTubeResolvedStream,
        initialKeySemitones: Int? = null
    ): KtvTrack {
        val map = try {
            ChannelMap.valueOf(channelMap)
        } catch (_: Exception) {
            ChannelMap.STEREO_VOCAL_CANCEL
        }
        val uploader = fileName.ifBlank { resolved.uploader }
        return KtvTrack(
            id = id,
            sourceUri = resolved.videoUrl,
            title = title.ifBlank { resolved.title },
            channelMap = map,
            accompanimentPath = null,
            separateAudioUrl = resolved.separateAudioUrl,
            lyricsPath = null,
            artists = if (uploader.isNotBlank()) listOf(uploader) else emptyList(),
            language = null,
            category = YouTubeSongSupport.YOUTUBE_CATEGORY,
            wordCount = 0,
            isPublicPlayback = false,
            isYouTube = true,
            vocalTrack = VocalTrackSetting.fromCode(vocalTrack),
            volumeOffsetDb = volumeOffset,
            initialKeySemitones = initialKeySemitones?.coerceIn(-6, 6),
            preferredKeySemitones = preferredKeySemitones?.coerceIn(-6, 6)
        )
    }
}
