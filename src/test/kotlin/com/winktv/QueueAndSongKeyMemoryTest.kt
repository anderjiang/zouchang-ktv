package com.winktv

import com.winktv.data.db.KtvDatabase
import com.winktv.data.db.SongEntity
import com.winktv.data.settings.KtvSettingsStore
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.AudioDeviceOption
import com.winktv.domain.player.ChannelOutputMode
import com.winktv.domain.player.KtvPlaybackState
import com.winktv.domain.player.KtvPlayer
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.player.KtvTrack
import com.winktv.domain.player.PlaybackMode
import com.winktv.domain.player.PlayerEngine
import com.winktv.domain.player.VocalMode
import com.winktv.domain.youtube.YouTubeCatalogService
import com.winktv.domain.youtube.YouTubeResolvedStream
import com.winktv.domain.youtube.YouTubeSearchPage
import com.winktv.server.KtvHttpWebSocketServer
import com.winktv.server.PinAuthManager
import com.winktv.server.SqliteKtvControlBackend
import com.winktv.ui.KeyBubblePopup
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.net.URLEncoder
import java.sql.DriverManager

class QueueAndSongKeyMemoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class FakePlayer : KtvPlayer {
        private val _state = MutableStateFlow(KtvPlayerState(engine = PlayerEngine.LIBMPV))
        override val state: StateFlow<KtvPlayerState> = _state
        var lastResetKeyOnTrackChange: Boolean = true

        override fun setPlaylist(tracks: List<KtvTrack>, startIndex: Int, playWhenReady: Boolean) {
            val track = tracks.getOrNull(startIndex)
            val initKey = track?.initialKeySemitones
            val nextKey = when {
                track == null -> 0
                initKey != null -> initKey.coerceIn(-6, 6)
                lastResetKeyOnTrackChange -> 0
                else -> _state.value.keySemitones
            }
            _state.value = _state.value.copy(
                currentTrack = track,
                keySemitones = nextKey,
                isPlaying = track != null && playWhenReady,
                playbackState = if (track != null) KtvPlaybackState.READY else KtvPlaybackState.IDLE
            )
        }

        override fun play() {}
        override fun pause() {}
        override fun togglePlayPause() {}
        override fun next() {}
        override fun replay() {}
        override fun seekTo(positionMs: Long) {}
        override fun setPlaybackMode(mode: PlaybackMode) {}
        override fun setVocalMode(mode: VocalMode) {}
        override fun setChannelMode(mode: ChannelOutputMode) {}
        override fun setCurrentTrackChannelMap(channelMap: ChannelMap) {}
        override fun setCurrentTrackPreferredKey(semitones: Int?) {
            _state.value = _state.value.copy(
                currentTrack = _state.value.currentTrack?.copy(preferredKeySemitones = semitones?.coerceIn(-6, 6))
            )
        }
        override fun setKeySemitones(semitones: Int) {
            _state.value = _state.value.copy(keySemitones = semitones.coerceIn(-6, 6))
        }
        override fun setResetKeyOnTrackChange(enabled: Boolean) { lastResetKeyOnTrackChange = enabled }
        override fun setResetVocalOnTrackChange(enabled: Boolean, defaultMode: VocalMode) {}
        override fun setAppVolume(volume: Int) {}
        override fun setMaxAppVolume(maxVolume: Int) {}
        override fun setSystemVolume(volume: Int) {}
        override fun adjustSystemVolume(delta: Int) {}
        override fun listAudioDevices(): List<AudioDeviceOption> = emptyList()
        override fun setAudioDevice(deviceName: String) {}
        override fun setShowOsdLyricsAndInfo(enabled: Boolean) {}
        override fun updateLyricsOverlay(text: String?) {}
        override fun updateSongBanner(text: String?) {}
        override fun attachVideoWindow(hwnd: Long) {}
        override fun detachVideoWindow() {}
        override fun refreshSystemVolume() {}
        override fun release() {}
    }

    private fun createSong(id: String, title: String, path: String) = SongEntity(
        id = id,
        path = path,
        volumeId = "vol1",
        fileName = "$title.mp4",
        title = title,
        sizeBytes = 1024L,
        modifiedAt = 1000L,
        durationMs = 180_000L,
        language = "國語",
        category = null,
        wordCount = title.length,
        pinyinInitial = "",
        bopomofoInitial = "",
        channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
        performanceType = null,
        available = true,
        parseSucceeded = true,
        addedAt = 1000L
    )

    private fun patchJson(url: String, body: String): Pair<Int, String> {
        val client = java.net.http.HttpClient.newHttpClient()
        val req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(url))
            .header("Content-Type", "application/json; charset=utf-8")
            .method("PATCH", java.net.http.HttpRequest.BodyPublishers.ofString(body))
            .build()
        val resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString())
        return resp.statusCode() to resp.body()
    }

    @Test
    fun legacyDatabaseGetsKeyColumnsViaIdempotentMigration() {
        val dbFile = temp.newFile("legacy.db")
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE songs (
                        id TEXT PRIMARY KEY NOT NULL,
                        path TEXT NOT NULL,
                        volumeId TEXT NOT NULL,
                        fileName TEXT NOT NULL,
                        title TEXT NOT NULL,
                        sizeBytes INTEGER NOT NULL,
                        modifiedAt INTEGER NOT NULL,
                        durationMs INTEGER,
                        language TEXT,
                        category TEXT,
                        wordCount INTEGER NOT NULL,
                        pinyinInitial TEXT NOT NULL,
                        bopomofoInitial TEXT NOT NULL,
                        channelMap TEXT NOT NULL,
                        performanceType TEXT,
                        available INTEGER NOT NULL,
                        parseSucceeded INTEGER NOT NULL,
                        addedAt INTEGER NOT NULL,
                        lastSeenScanId INTEGER NOT NULL,
                        playCount INTEGER NOT NULL,
                        lastPlayedAt INTEGER,
                        accompanimentPath TEXT,
                        lyricsPath TEXT,
                        songCode TEXT,
                        channelMapSource TEXT NOT NULL DEFAULT 'DEFAULT'
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE queue_entries (
                        id TEXT PRIMARY KEY NOT NULL,
                        songId TEXT NOT NULL,
                        position INTEGER NOT NULL,
                        queuedAt INTEGER NOT NULL,
                        insertedFirst INTEGER NOT NULL,
                        availableSnapshot INTEGER NOT NULL,
                        requestedBy TEXT
                    )
                    """.trimIndent()
                )
            }
        }

        val db = KtvDatabase(dbFile)
        db.use {
            runBlocking {
                val songFile = temp.newFile("migrated.mp4")
                db.songDao().insertIfNew(createSong("s1", "老歌", songFile.absolutePath))
                assertEquals(2, db.songDao().updatePreferredKey("s1", 2).let { db.songDao().findById("s1")?.preferredKeySemitones })
            }
        }
    }

    @Test
    fun preferredKeyAutoPopulatesQueueAndQueueOverrideIsIsolated() = runBlocking {
        val dbFile = temp.newFile("ktv_keys.db")
        val f1 = temp.newFile("song1.mp4")
        val f2 = temp.newFile("song2.mp4")
        val player = FakePlayer()
        val fakeYt = object : YouTubeCatalogService {
            override suspend fun search(query: String, nextPageToken: String?): YouTubeSearchPage =
                YouTubeSearchPage(emptyList(), null)
            override suspend fun resolvePlayback(videoId: String, forceRefresh: Boolean): YouTubeResolvedStream =
                YouTubeResolvedStream(
                    videoId = videoId,
                    title = "YT Title",
                    uploader = "Uploader",
                    durationMs = 120_000L,
                    videoUrl = "https://example.com/$videoId.mp4",
                    separateAudioUrl = null
                )
            override fun invalidateStreamCache(videoId: String) {}
        }

        KtvDatabase(dbFile).use { db ->
            val backend = SqliteKtvControlBackend(db, player, youtubeService = fakeYt)
            db.songDao().insertIfNew(createSong("s1", "第一首", f1.absolutePath))
            db.songDao().insertIfNew(createSong("s2", "第二首", f2.absolutePath))

            // Save preferred key +2 on s1
            assertEquals(2, backend.setSongPreferredKey("s1", 2))
            assertEquals(2, db.songDao().findById("s1")?.preferredKeySemitones)

            // Adding s1 auto-starts it with key +2 and preferredKeySemitones = 2
            backend.add("s1", first = false)
            assertEquals("s1", player.state.value.currentTrack?.id)
            assertEquals(2, player.state.value.keySemitones)
            assertEquals(2, player.state.value.currentTrack?.preferredKeySemitones)

            // Adding s2 (no preferred key) queues it with null
            val e2 = backend.add("s2", first = false)
            assertNull(db.queueDao().find(e2)?.keySemitones)

            // Re-adding s1 auto-populates queue entry with preferred key +2
            val e1Again = backend.add("s1", first = false)
            assertEquals(2, db.queueDao().find(e1Again)?.keySemitones)

            // Overriding queue entry e1Again to -3 does NOT overwrite s1 preferredKeySemitones
            assertEquals(-3, backend.setQueueKey(e1Again, -3))
            assertEquals(-3, db.queueDao().find(e1Again)?.keySemitones)
            assertEquals(2, db.songDao().findById("s1")?.preferredKeySemitones)

            // Queue API exposes keySemitones and song.preferredKeySemitones
            val q = backend.queue()
            val q1Again = q.first { it["id"] == e1Again }
            assertEquals(-3, q1Again["keySemitones"])
            @Suppress("UNCHECKED_CAST")
            assertEquals(2, (q1Again["song"] as Map<String, Any?>)["preferredKeySemitones"])

            // Advancing to s2 resets key to 0; advancing to e1Again applies preset -3
            backend.startNext()
            assertEquals("s2", player.state.value.currentTrack?.id)
            assertEquals(0, player.state.value.keySemitones)

            backend.startNext()
            assertEquals("s1", player.state.value.currentTrack?.id)
            assertEquals(-3, player.state.value.keySemitones)
            assertEquals(2, player.state.value.currentTrack?.preferredKeySemitones)

            // Clear preferred key while s1 is playing
            assertNull(backend.setSongPreferredKey("s1", null))
            assertNull(player.state.value.currentTrack?.preferredKeySemitones)
            assertNull(db.songDao().findById("s1")?.preferredKeySemitones)

            // YouTube preferred key auto-populates queue too
            val ytVideoId = "dQw4w9WgXcQ"
            backend.addYouTube(ytVideoId, "YT Song", "Channel", 120_000L, first = false)
            val ytSongId = "yt_$ytVideoId"
            assertEquals(-2, backend.setSongPreferredKey(ytSongId, -2))
            val ytQueueId = backend.addYouTube(ytVideoId, "YT Song", "Channel", 120_000L, first = false)
            assertEquals(-2, db.queueDao().find(ytQueueId)?.keySemitones)
        }
    }

    @Test
    fun httpPatchEndpointsUpdateQueueAndSongKeys() = runBlocking {
        val dbFile = temp.newFile("ktv_http_keys.db")
        val f1 = temp.newFile("s1.mp4")
        val f2 = temp.newFile("s2.mp4")
        val player = FakePlayer()
        val port = ServerSocket(0).use { it.localPort }

        KtvDatabase(dbFile).use { db ->
            val backend = SqliteKtvControlBackend(db, player)
            db.songDao().insertIfNew(createSong("song:1", "測試曲", f1.absolutePath))
            db.songDao().insertIfNew(createSong("song:2", "第二曲", f2.absolutePath))
            backend.add("song:1", first = false)
            val entryId = backend.add("song:2", first = false)

            val auth = PinAuthManager(KtvSettingsStore(temp.newFile("settings.properties")))
            val server = KtvHttpWebSocketServer(port, backend, auth)
            server.start()
            try {
                val base = "http://127.0.0.1:$port"
                val (qCode, qResp) = patchJson("$base/api/v1/queue/$entryId/key", """{"keySemitones":99}""")
                assertEquals(200, qCode)
                assertEquals(6, JSONObject(qResp).getInt("keySemitones"))
                assertEquals(6, db.queueDao().find(entryId)?.keySemitones)

                val encodedSongId = URLEncoder.encode("song:2", "UTF-8")
                val (sCode, sResp) = patchJson("$base/api/v1/songs/$encodedSongId/key", """{"keySemitones":-3}""")
                assertEquals(200, sCode)
                assertEquals(-3, JSONObject(sResp).getInt("preferredKeySemitones"))
                assertEquals(-3, db.songDao().findById("song:2")?.preferredKeySemitones)

                val (cCode, cResp) = patchJson("$base/api/v1/songs/$encodedSongId/key", """{"keySemitones":null}""")
                assertEquals(200, cCode)
                assertEquals(true, JSONObject(cResp).isNull("preferredKeySemitones"))
                assertNull(db.songDao().findById("song:2")?.preferredKeySemitones)
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun keyBubbleButtonFormattingMatchesSpec() {
        assertEquals("原調", KeyBubblePopup.formatQueueKeyButtonText(null))
        assertEquals("原調", KeyBubblePopup.formatQueueKeyButtonText(0))
        assertEquals("+2", KeyBubblePopup.formatQueueKeyButtonText(2))
        assertEquals("-3", KeyBubblePopup.formatQueueKeyButtonText(-3))
        assertEquals("原調 (0)", KeyBubblePopup.formatKeyValueText(0))
        assertEquals("+2", KeyBubblePopup.formatKeyValueText(2))
        assertEquals("-3", KeyBubblePopup.formatKeyValueText(-3))
    }
}
