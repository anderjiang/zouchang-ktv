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
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.domain.youtube.YouTubeCatalogService
import com.winktv.domain.youtube.YouTubeResolvedStream
import com.winktv.domain.youtube.YouTubeSearchPage
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.data.settings.PublicPlaybackSource
import com.winktv.playback.mpv.LibMpv
import com.winktv.playback.mpv.MpvKtvPlayer
import com.winktv.server.KtvController
import com.winktv.server.KtvHttpWebSocketServer
import com.winktv.server.LanAddressResolver
import com.winktv.server.PinAuthManager
import com.winktv.server.PlaybackPlayCountTracker
import com.winktv.server.SqliteKtvControlBackend
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class KtvServerApiAndMpvSmokeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class FakeKtvPlayer : KtvPlayer {
        private val _state = MutableStateFlow(KtvPlayerState(engine = PlayerEngine.LIBMPV))
        override val state: StateFlow<KtvPlayerState> = _state

        override fun setPlaylist(tracks: List<KtvTrack>, startIndex: Int, playWhenReady: Boolean) {
            val t = tracks.getOrNull(startIndex)
            _state.value = _state.value.copy(
                currentTrack = t,
                isPlaying = t != null && playWhenReady,
                playbackState = if (t != null) KtvPlaybackState.READY else KtvPlaybackState.IDLE
            )
        }

        override fun play() { _state.value = _state.value.copy(isPlaying = true) }
        override fun pause() { _state.value = _state.value.copy(isPlaying = false) }
        override fun togglePlayPause() { _state.value = _state.value.copy(isPlaying = !_state.value.isPlaying) }
        override fun next() {}
        override fun replay() {}
        override fun seekTo(positionMs: Long) { _state.value = _state.value.copy(positionMs = positionMs) }
        override fun setPlaybackMode(mode: PlaybackMode) { _state.value = _state.value.copy(playbackMode = mode) }
        override fun setVocalMode(mode: VocalMode) { _state.value = _state.value.copy(vocalMode = mode) }
        override fun setChannelMode(mode: ChannelOutputMode) { _state.value = _state.value.copy(channelMode = mode) }
        override fun setCurrentTrackChannelMap(channelMap: ChannelMap) {
            _state.value = _state.value.copy(currentTrack = _state.value.currentTrack?.copy(channelMap = channelMap))
        }
        override fun setKeySemitones(semitones: Int) { _state.value = _state.value.copy(keySemitones = semitones) }
        override fun setResetKeyOnTrackChange(enabled: Boolean) {}
        override fun setResetVocalOnTrackChange(enabled: Boolean, defaultMode: VocalMode) {}
        override fun setAppVolume(volume: Int) { _state.value = _state.value.copy(appVolume = volume) }
        override fun setMaxAppVolume(maxVolume: Int) { _state.value = _state.value.copy(maxAppVolume = maxVolume) }
        override fun setSystemVolume(volume: Int) { _state.value = _state.value.copy(systemVolume = volume) }
        override fun adjustSystemVolume(delta: Int) {}
        override fun listAudioDevices(): List<AudioDeviceOption> = listOf(AudioDeviceOption("auto", "Default"))
        override fun setAudioDevice(deviceName: String) {}
        override fun setShowOsdLyricsAndInfo(enabled: Boolean) {}
        override fun updateLyricsOverlay(text: String?) {}
        override fun updateSongBanner(text: String?) {}
        override fun attachVideoWindow(hwnd: Long) {}
        override fun detachVideoWindow() {}
        override fun refreshSystemVolume() {}
        override fun release() {}
    }

    @Test
    fun httpApiServesWebAssetsEnforcesPinAndControlsQueue() = runBlocking {
        val dbFile = temp.newFile("srv.db")
        val settingsFile = File(temp.root, "srv-settings.json")
        val mediaFile = temp.newFile("測試歌曲.mpg").apply { writeBytes(ByteArray(128)) }

        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "s1",
                    path = mediaFile.absolutePath,
                    volumeId = "local_0",
                    fileName = mediaFile.name,
                    title = "告白氣球",
                    sizeBytes = 128L,
                    modifiedAt = 1L,
                    durationMs = 200_000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 4,
                    pinyinInitial = "GBQQ",
                    bopomofoInitial = "ㄍㄅㄑㄑ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 1L,
                    songCode = "10086"
                )
            )
            val store = KtvSettingsStore(settingsFile)
            val auth = PinAuthManager(store).apply { setPin("2580") }
            val player = FakeKtvPlayer()
            val backend = SqliteKtvControlBackend(db, player, store)
            val port = ServerSocket(0).use { it.localPort }
            val server = KtvHttpWebSocketServer(port, backend, auth)
            server.start(KtvHttpWebSocketServer.WS_SOCKET_READ_TIMEOUT_MS, false)
            try {
                val (infoCode, infoBody) = httpGet("http://127.0.0.1:$port/api/v1/info")
                assertEquals(200, infoCode)
                val infoJson = JSONObject(infoBody)
                assertEquals("diyktv", infoJson.getString("service"))
                assertTrue(infoJson.getBoolean("pinRequired"))

                // 靜態網頁不需 PIN 即可開啟，且品牌名稱已更新為 走唱
                val (htmlCode, htmlBody) = httpGet("http://127.0.0.1:$port/")
                assertEquals(200, htmlCode)
                assertTrue(htmlBody.contains("<html", ignoreCase = true))
                assertTrue(htmlBody.contains("走") && htmlBody.contains("唱"))
                assertFalse(htmlBody.contains("winKTV"))
                assertFalse(htmlBody.contains("DIY KTV"))

                // 未附帶 Bearer token 應被拒絕 (401)
                val (unauthCode, _) = httpGet("http://127.0.0.1:$port/api/v1/state")
                assertEquals(401, unauthCode)

                // 以 PIN 換取 token
                val (authCode, authBody) = httpPost("http://127.0.0.1:$port/api/v1/auth", """{"pin":"2580"}""")
                assertEquals(200, authCode)
                val token = JSONObject(authBody).getString("token")

                // 驗證 WebSocket 連線、state.snapshot 與 ping/pong 心跳回應
                val snapshotMsg = CompletableDeferred<String>()
                val pongMsg = CompletableDeferred<String>()
                val wsClient = HttpClient.newHttpClient()
                val ws = wsClient.newWebSocketBuilder()
                    .buildAsync(
                        URI.create("ws://127.0.0.1:$port/ws/v1?token=$token"),
                        object : WebSocket.Listener {
                            private val buf = StringBuilder()
                            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                                buf.append(data)
                                if (last) {
                                    val msg = buf.toString()
                                    buf.setLength(0)
                                    val json = JSONObject(msg)
                                    when (json.optString("type")) {
                                        "state.snapshot" -> snapshotMsg.complete(msg)
                                        "pong" -> pongMsg.complete(msg)
                                    }
                                }
                                webSocket.request(1)
                                return null
                            }
                        }
                    ).get(3, TimeUnit.SECONDS)
                try {
                    assertTrue(JSONObject(withTimeout(3_000) { snapshotMsg.await() }).getString("type") == "state.snapshot")
                    ws.sendText("""{"type":"ping"}""", true).get(2, TimeUnit.SECONDS)
                    assertEquals("pong", JSONObject(withTimeout(3_000) { pongMsg.await() }).getString("type"))
                    assertEquals(1, server.connectedClientCount())
                } finally {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS)
                }

                // 搜尋歌曲
                val (songsCode, songsBody) = httpGet("http://127.0.0.1:$port/api/v1/songs?q=10086", token)
                assertEquals(200, songsCode)
                val songsArr = JSONArray(songsBody)
                assertEquals(1, songsArr.length())
                assertEquals("告白氣球", songsArr.getJSONObject(0).getString("title"))

                // 點歌並驗證立即起播
                val (qCode, _) = httpPost(
                    "http://127.0.0.1:$port/api/v1/queue",
                    """{"songId":"s1","requestedBy":"小明"}""",
                    token
                )
                assertEquals(200, qCode)
                assertEquals("s1", player.state.value.currentTrack?.id)

                // 控制升降調
                val (cmdCode, _) = httpPost(
                    "http://127.0.0.1:$port/api/v1/player/command",
                    """{"command":"key","value":2}""",
                    token
                )
                assertEquals(200, cmdCode)
                assertEquals(2, player.state.value.keySemitones)

                // 分享網址與 QR PNG
                val (shareCode, shareBody) = httpGet("http://127.0.0.1:$port/api/v1/share", token)
                assertEquals(200, shareCode)
                val shareJson = JSONObject(shareBody)
                assertTrue(shareJson.getString("url").startsWith("http://"))
                assertTrue(shareJson.getBoolean("pinRequired"))

                val qrConn = (URL("http://127.0.0.1:$port/api/v1/qr.png").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("Authorization", "Bearer $token")
                }
                assertEquals(200, qrConn.responseCode)
                assertEquals("image/png", qrConn.contentType)
                val qrBytes = qrConn.inputStream.use { it.readBytes() }
                qrConn.disconnect()
                assertTrue(qrBytes.size > 100)
                // PNG magic header: 89 50 4E 47
                assertEquals(0x89.toByte(), qrBytes[0])
                assertEquals(0x50.toByte(), qrBytes[1])
                assertEquals(0x4E.toByte(), qrBytes[2])
                assertEquals(0x47.toByte(), qrBytes[3])
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun filtersWindowsVirtualAdaptersAndNonLanIps() {
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("192.168.1.50"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("10.0.0.8"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("127.0.0.1"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("::1"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("fe80::1"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("fc00::1"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("fd12:3456::1"))
        assertTrue(KtvHttpWebSocketServer.isLanClientIp("::ffff:192.168.1.5"))
        assertFalse(KtvHttpWebSocketServer.isLanClientIp("8.8.8.8"))
        assertFalse(KtvHttpWebSocketServer.isLanClientIp("fc0::1"))
        assertFalse(KtvHttpWebSocketServer.isLanClientIp("fda::1"))
        assertFalse(KtvHttpWebSocketServer.isLanClientIp("2001:db8::1"))

        val ranked = LanAddressResolver.rankAndFilter(
            listOf(
                LanAddressResolver.AddressCandidate("eth9", "vEthernet (WSL)", "172.25.0.1", true),
                LanAddressResolver.AddressCandidate("eth0", "Realtek PCIe GbE Family Controller", "192.168.1.100", true),
                LanAddressResolver.AddressCandidate("wlan0", "Intel(R) Wi-Fi 6", "192.168.1.101", true)
            )
        )
        assertEquals(listOf("192.168.1.100", "192.168.1.101"), ranked)
    }

    @Test
    fun pinAuthLockoutAndNonBlockingYouTubeQueueAndPublicFallback() = runBlocking {
        val dbFile = temp.newFile("yt-lock.db")
        val settingsFile = File(temp.root, "yt-settings.json")
        val localFile = temp.newFile("local-fallback.mpg").apply { writeBytes(ByteArray(128)) }

        val store = KtvSettingsStore(settingsFile)
        store.save(
            KtvSettingsSnapshot(
                publicPlaybackEnabled = true,
                publicPlaybackSource = PublicPlaybackSource.FAVORITES
            )
        )
        var clock = 1_000L
        val auth = PinAuthManager(store) { clock }.apply { setPin("2580") }
        repeat(PinAuthManager.MAX_FAILED_ATTEMPTS) {
            assertEquals(null, auth.authenticate("0000"))
        }
        val lockedOut = runCatching { auth.authenticate("2580") }.exceptionOrNull()
        assertTrue(lockedOut is SecurityException)
        clock += PinAuthManager.LOCKOUT_DURATION_MS + 10
        assertTrue(auth.authenticate("2580") != null)

        val resolveStarted = CompletableDeferred<Unit>()
        val resolveGate = CompletableDeferred<Unit>()
        val fakeYt = object : YouTubeCatalogService {
            override suspend fun search(query: String, nextPageToken: String?): YouTubeSearchPage =
                YouTubeSearchPage(emptyList(), null)

            override suspend fun resolvePlayback(videoId: String, forceRefresh: Boolean): YouTubeResolvedStream {
                resolveStarted.complete(Unit)
                resolveGate.await()
                return YouTubeResolvedStream(videoId, "YT $videoId", "Uploader", 120_000L, "http://127.0.0.1/v.mp4", null)
            }

            override fun invalidateStreamCache(videoId: String) {}
        }

        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "local1", path = localFile.absolutePath, volumeId = "local_0",
                    fileName = localFile.name, title = "本機備援歌", sizeBytes = 128L,
                    modifiedAt = 1L, durationMs = 120_000L, language = "國語", category = "男歌手",
                    wordCount = 5, pinyinInitial = "BJBYG", bopomofoInitial = "ㄅㄐㄅㄩㄍ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name, performanceType = null,
                    available = true, parseSucceeded = true, addedAt = 1L
                )
            )
            val player = FakeKtvPlayer()
            val backend = SqliteKtvControlBackend(db, player, store, backgroundScope = bgScope, youtubeService = fakeYt)

            // 待機連點兩首 YouTube：應不會同時彈出兩首，且 resolve 期間 queue() 不可被阻塞
            backend.addYouTube("dQw4w9WgXcQ", "YT One", "Up", 100_000L, false)
            withTimeout(2_000) { resolveStarted.await() }
            backend.addYouTube("abcdefghijk", "YT Two", "Up", 100_000L, false)

            val qWhileResolving = withTimeout(500) { backend.queue() }
            assertEquals(2, qWhileResolving.size)

            resolveGate.complete(Unit)
            var waited = 0
            while (player.state.value.currentTrack == null && waited < 2000) {
                delay(25)
                waited += 25
            }
            assertEquals("yt_dQw4w9WgXcQ", player.state.value.currentTrack?.id)
            assertEquals(1, backend.queue().size)

            // 測試我的最愛僅有 YouTube 歌曲時，公播應回退至本機歌曲
            backend.addFavorite("yt_dQw4w9WgXcQ", null)
            assertTrue(backend.startNext()) // consumes YT Two
            assertTrue(backend.startNext()) // queue empty -> public fallback
            assertEquals("local1", player.state.value.currentTrack?.id)
            assertTrue(player.state.value.currentTrack?.isPublicPlayback == true)
        }
        bgScope.cancel()
    }

    @Test
    fun mpvPlayerLoadAndReleaseConcurrentlyDoesNotCrashOrHang() {
        if (!LibMpv.isAvailable()) return
        val wavFile = File(temp.root, "concurrent-release.wav")
        writeMinimalStereoWav(wavFile, durationMs = 500)
        val mpvPlayer = MpvKtvPlayer()
        try {
            mpvPlayer.setPlaylist(
                listOf(KtvTrack(id = "t1", sourceUri = wavFile.absolutePath, title = "Test")),
                playWhenReady = true
            )
            Thread.sleep(60)
        } finally {
            mpvPlayer.release()
        }
    }

    @Test
    fun nativeLibMpvInitializesAndAppliesKtvFiltersCleanly() {
        val available = LibMpv.isAvailable()
        assertTrue(
            "libmpv-2.dll should load cleanly (loadError=${LibMpv.loadError}, candidates=${com.winktv.data.storage.AppPaths.nativeLibDirCandidates()})",
            available
        )
        val mpvPlayer = MpvKtvPlayer()
        try {
            assertTrue("MpvKtvPlayer failed to initialize: ${mpvPlayer.state.value.errorMessage}", mpvPlayer.state.value.nativeAvailable)
            val devices = mpvPlayer.listAudioDevices()
            assertTrue(devices.isNotEmpty())
            mpvPlayer.setVocalMode(VocalMode.ACCOMPANIMENT)
            mpvPlayer.setChannelMode(ChannelOutputMode.VOCAL_CANCEL)
            mpvPlayer.setKeySemitones(-3)
            mpvPlayer.setKeySemitones(3)
            mpvPlayer.setAppVolume(75)
            assertEquals(75, mpvPlayer.state.value.appVolume)
            assertEquals(3, mpvPlayer.state.value.keySemitones)
        } finally {
            mpvPlayer.release()
        }
    }

    @Test
    fun nativeLibMpvLoadsChineseFilenameWithUtf8Encoding() {
        val lib = LibMpv.instance()!!
        val wavFile = File(temp.root, "台語_女_測試歌手_中文歌名.wav")
        writeMinimalStereoWav(wavFile, durationMs = 200)

        val ctx = lib.mpv_create()!!
        try {
            lib.mpv_set_option_string(ctx, "vo", "null")
            lib.mpv_set_option_string(ctx, "ao", "null")
            lib.mpv_set_option_string(ctx, "pause", "yes")
            lib.mpv_set_option_string(ctx, "idle", "yes")
            assertEquals(0, lib.mpv_initialize(ctx))
            assertEquals(0, LibMpv.command(lib, ctx, "loadfile", wavFile.absolutePath, "replace"))

            var loaded = false
            var errorText: String? = null
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val ev = lib.mpv_wait_event(ctx, 0.1) ?: continue
                if (ev.event_id == LibMpv.MPV_EVENT_FILE_LOADED) {
                    loaded = true
                    break
                }
                if (ev.event_id == LibMpv.MPV_EVENT_END_FILE && ev.data != null) {
                    val end = com.winktv.playback.mpv.MpvEventEndFile(ev.data)
                    if (end.reason == LibMpv.MPV_END_FILE_REASON_ERROR) {
                        errorText = lib.mpv_error_string(end.error) ?: "error=${end.error}"
                        break
                    }
                }
            }
            assertTrue("Expected Chinese-named WAV to load cleanly (error=$errorText)", loaded)
        } finally {
            lib.mpv_terminate_destroy(ctx)
        }
    }

    @Test
    fun setSongChannelMapSyncsVocalTrackAndPersistsAcrossReplay() = runBlocking {
        val dbFile = temp.newFile("channel-persist.db")
        val mediaFile = temp.newFile("stereo-mv.mp4").apply { writeBytes(ByteArray(128)) }

        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "s-stereo-1",
                    path = mediaFile.absolutePath,
                    volumeId = "local_0",
                    fileName = mediaFile.name,
                    title = "立體聲測試歌",
                    sizeBytes = 128L,
                    modifiedAt = 1L,
                    durationMs = 120_000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 5,
                    pinyinInitial = "LTCSG",
                    bopomofoInitial = "ㄌㄊㄔㄕㄍ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 1L,
                    vocalTrack = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL.code
                )
            )
            db.songDao().updateChannelMapWithSource(
                "s-stereo-1",
                ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                "MANUAL"
            )
            assertEquals(
                VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL.code,
                db.songDao().findById("s-stereo-1")?.vocalTrack
            )

            val player = FakeKtvPlayer()
            val backend = SqliteKtvControlBackend(db, player)

            backend.setSongChannelMap("s-stereo-1", ChannelMap.STEREO_VOCAL_CANCEL)

            val updatedRow = db.songDao().findById("s-stereo-1")
            assertEquals(ChannelMap.STEREO_VOCAL_CANCEL.name, updatedRow?.channelMap)
            assertEquals(VocalTrackSetting.STEREO_VOCAL_CANCEL.code, updatedRow?.vocalTrack)

            backend.add("s-stereo-1", first = false)
            assertEquals(ChannelMap.STEREO_VOCAL_CANCEL, player.state.value.currentTrack?.channelMap)
            assertEquals(VocalTrackSetting.STEREO_VOCAL_CANCEL, player.state.value.currentTrack?.vocalTrack)

            // 再次點播同一首歌並切歌，確認重播時依然保持立體聲設定
            backend.add("s-stereo-1", first = false)
            assertTrue(backend.startNext())
            assertEquals(ChannelMap.STEREO_VOCAL_CANCEL, player.state.value.currentTrack?.channelMap)
            assertEquals(VocalTrackSetting.STEREO_VOCAL_CANCEL, player.state.value.currentTrack?.vocalTrack)
        }
    }

    @Test
    fun idlePublicPlaybackShufflesAcrossSourcesWithoutImmediateRepeat() = runBlocking {
        val dbFile = temp.newFile("public-random.db")
        val settingsFile = File(temp.root, "public-random-settings.json")
        val store = KtvSettingsStore(settingsFile)
        val songFiles = (1..8).map { i ->
            temp.newFile("pub-song-$i.mpg").apply { writeBytes(ByteArray(128)) }
        }

        KtvDatabase(dbFile).use { db ->
            songFiles.forEachIndexed { idx, f ->
                db.songDao().insertIfNew(
                    SongEntity(
                        id = "pub-${idx + 1}",
                        path = f.absolutePath,
                        volumeId = "local_0",
                        fileName = f.name,
                        title = "公播歌 ${idx + 1}",
                        sizeBytes = 128L,
                        modifiedAt = 1L,
                        durationMs = 100_000L,
                        language = "國語",
                        category = "男歌手",
                        wordCount = 4,
                        pinyinInitial = "GBG",
                        bopomofoInitial = "ㄍㄅㄍ",
                        channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                        performanceType = null,
                        available = true,
                        parseSucceeded = true,
                        addedAt = 1L,
                        playCount = if (idx < 3) (10 - idx).toLong() else 0L
                    )
                )
            }
            val player = FakeKtvPlayer()
            val backend = SqliteKtvControlBackend(db, player, store)

            // 1. 排行金曲：應只在 playCount > 0 的歌曲（pub-1..pub-3）內隨機選曲，不可抽到未點播過的歌曲
            store.save(KtvSettingsSnapshot(publicPlaybackEnabled = true, publicPlaybackSource = PublicPlaybackSource.POPULAR))
            val popularIds = mutableSetOf<String>()
            repeat(8) {
                assertTrue(backend.startNext())
                val id = player.state.value.currentTrack!!.id
                assertTrue("Expected only popular songs (pub-1..pub-3), got $id", id in setOf("pub-1", "pub-2", "pub-3"))
                popularIds.add(id)
            }
            assertEquals(3, popularIds.size)

            // 2. 我的最愛：空清單時不應回退播全部歌曲；有收藏時只在我的最愛內隨機輪播
            store.save(KtvSettingsSnapshot(publicPlaybackEnabled = true, publicPlaybackSource = PublicPlaybackSource.FAVORITES))
            assertFalse(backend.startNext())

            listOf("pub-6", "pub-7", "pub-8").forEach { id -> backend.addFavorite(id, null) }
            val favPicked = mutableSetOf<String>()
            repeat(8) {
                assertTrue(backend.startNext())
                val id = player.state.value.currentTrack!!.id
                assertTrue("Expected only favorite songs (pub-6..pub-8), got $id", id in setOf("pub-6", "pub-7", "pub-8"))
                favPicked.add(id)
            }
            assertEquals(3, favPicked.size)

            // 3. 全部曲庫：涵蓋整個曲庫且連續不重複
            store.save(KtvSettingsSnapshot(publicPlaybackEnabled = true, publicPlaybackSource = PublicPlaybackSource.ALL_SONGS))
            val allPicked = mutableListOf<String>()
            repeat(5) {
                assertTrue(backend.startNext())
                val cur = player.state.value.currentTrack
                assertTrue(cur?.isPublicPlayback == true)
                val id = cur!!.id
                if (allPicked.isNotEmpty()) {
                    assertTrue("Expected no immediate repeat in ALL_SONGS", id != allPicked.last())
                }
                allPicked.add(id)
            }
            assertEquals(5, allPicked.toSet().size)
        }
    }

    @Test
    fun readOnlyBootstrapAndFavoritesApisDoNotTriggerFavoritesChangedStorm() = runBlocking {
        val dbFile = temp.newFile("no-storm.db")
        val settingsFile = File(temp.root, "no-storm-settings.json")
        val mediaFile = temp.newFile("安靜的歌.mpg").apply { writeBytes(ByteArray(128)) }

        val port = ServerSocket(0).use { it.localPort }
        val store = KtvSettingsStore(settingsFile)
        store.save(KtvSettingsSnapshot(serverPort = port, lanPin = ""))
        val db = KtvDatabase(dbFile)
        db.songDao().insertIfNew(
            SongEntity(
                id = "s-calm",
                path = mediaFile.absolutePath,
                volumeId = "local_0",
                fileName = mediaFile.name,
                title = "安靜的歌",
                sizeBytes = 128L,
                modifiedAt = 1L,
                durationMs = 100_000L,
                language = "國語",
                category = "男歌手",
                wordCount = 4,
                pinyinInitial = "AJDG",
                bopomofoInitial = "ㄢㄐㄉㄍ",
                channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                performanceType = null,
                available = true,
                parseSucceeded = true,
                addedAt = 1L
            )
        )
        val controller = KtvController(store, db) { FakeKtvPlayer() }
        try {
            controller.start(startHttpServer = true, runInitialScan = false)
            var waited = 0
            while (controller.serverPort() <= 0 && waited < 4000) {
                delay(50)
                waited += 50
            }
            val actualPort = controller.serverPort()
            assertTrue("HTTP server did not start", actualPort > 0)

            val favChangedCount = AtomicInteger(0)
            val snapshotReceived = CompletableDeferred<Unit>()
            val wsClient = HttpClient.newHttpClient()
            val ws = wsClient.newWebSocketBuilder()
                .buildAsync(
                    URI.create("ws://127.0.0.1:$actualPort/ws/v1"),
                    object : WebSocket.Listener {
                        private val buf = StringBuilder()
                        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                            buf.append(data)
                            if (last) {
                                val msg = buf.toString()
                                buf.setLength(0)
                                val type = JSONObject(msg).optString("type")
                                if (type == "state.snapshot") snapshotReceived.complete(Unit)
                                if (type == "favorites.changed") favChangedCount.incrementAndGet()
                            }
                            webSocket.request(1)
                            return null
                        }
                    }
                ).get(3, TimeUnit.SECONDS)

            try {
                withTimeout(3_000) { snapshotReceived.await() }
                repeat(3) {
                    assertEquals(200, httpGet("http://127.0.0.1:$actualPort/api/v1/bootstrap").first)
                    assertEquals(200, httpGet("http://127.0.0.1:$actualPort/api/v1/favorite-lists").first)
                    assertEquals(200, httpGet("http://127.0.0.1:$actualPort/api/v1/favorites").first)
                }
                delay(250)
                assertEquals("Read-only endpoints must not emit favorites.changed", 0, favChangedCount.get())

                // 實際新增最愛時應正常發出 favorites.changed 通知
                val (favCode, _) = httpPost("http://127.0.0.1:$actualPort/api/v1/favorites", """{"songId":"s-calm"}""")
                assertEquals(200, favCode)
                var waitFav = 0
                while (favChangedCount.get() == 0 && waitFav < 2000) {
                    delay(50)
                    waitFav += 50
                }
                assertTrue("Expected favorites.changed on actual mutation", favChangedCount.get() >= 1)
            } finally {
                runCatching { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS) }
            }
        } finally {
            controller.close()
        }
    }

    @Test
    fun mpvSafeSecondsToMillisAndReleaseSafetyDoNotCrash() {
        assertEquals(0L, MpvKtvPlayer.safeSecondsToMillis(Double.NaN))
        assertEquals(0L, MpvKtvPlayer.safeSecondsToMillis(Double.POSITIVE_INFINITY))
        assertEquals(0L, MpvKtvPlayer.safeSecondsToMillis(Double.NEGATIVE_INFINITY))
        assertEquals(0L, MpvKtvPlayer.safeSecondsToMillis(-3.5))
        assertEquals(12_345L, MpvKtvPlayer.safeSecondsToMillis(12.345))

        val player = MpvKtvPlayer()
        player.detachVideoWindow()
        player.attachVideoWindow(123456L)
        player.release()
        // 釋放後再呼叫 listAudioDevices 與 attach/detach 應安全回傳且不崩潰
        val devicesAfterRelease = player.listAudioDevices()
        assertTrue(devicesAfterRelease.isNotEmpty())
        player.attachVideoWindow(123456L)
        player.detachVideoWindow()
    }

    @Test
    fun lanAddressResolverDistinguishesLoopbackAndWindowsLocalAreaConnection() {
        assertTrue(LanAddressResolver.isVirtualInterface("lo", "lo"))
        assertTrue(LanAddressResolver.isVirtualInterface("lo0", "Loopback Pseudo-Interface 1"))
        assertFalse(LanAddressResolver.isVirtualInterface("local0", "Local Area Connection"))
        assertFalse(LanAddressResolver.isVirtualInterface("eth0", "Local Area Connection"))
        assertFalse(LanAddressResolver.isVirtualInterface("wlan0", "Intel(R) Wi-Fi 6"))
        assertTrue(LanAddressResolver.isVirtualInterface("eth5", "Hyper-V Virtual Ethernet Adapter"))
        assertTrue(LanAddressResolver.isVirtualInterface("eth6", "vEthernet (Default Switch)"))
        assertTrue(LanAddressResolver.isVirtualInterface("vboxnet0", "VirtualBox Host-Only Ethernet Adapter"))
    }

    @Test
    fun startIdlePublicPlaybackDoesNotInterruptActivePublicSongAndInsertFirstYoutubeSupersedesResolve() = runBlocking {
        val dbFile = temp.newFile("p1-pub-yt.db")
        val settingsFile = File(temp.root, "p1-pub-yt-settings.json")
        val media1 = temp.newFile("pub_a.mpg").apply { writeBytes(ByteArray(128)) }
        val media2 = temp.newFile("pub_b.mpg").apply { writeBytes(ByteArray(128)) }

        val store = KtvSettingsStore(settingsFile)
        store.save(KtvSettingsSnapshot(publicPlaybackEnabled = true, publicPlaybackSource = PublicPlaybackSource.ALL_SONGS))

        KtvDatabase(dbFile).use { db ->
            listOf("p1" to media1, "p2" to media2).forEach { (id, f) ->
                db.songDao().insertIfNew(
                    SongEntity(
                        id = id,
                        path = f.absolutePath,
                        volumeId = "local_0",
                        fileName = f.name,
                        title = "公播測試_$id",
                        sizeBytes = 128L,
                        modifiedAt = 1L,
                        durationMs = 120_000L,
                        language = "國語",
                        category = "男歌手",
                        wordCount = 4,
                        pinyinInitial = "GBCS",
                        bopomofoInitial = "ㄍㄅㄘㄕ",
                        channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                        performanceType = null,
                        available = true,
                        parseSucceeded = true,
                        addedAt = 1L
                    )
                )
            }

            val slowStarted = CompletableDeferred<Unit>()
            val slowGate = CompletableDeferred<Unit>()
            val fakeYt = object : YouTubeCatalogService {
                override suspend fun search(query: String, nextPageToken: String?): YouTubeSearchPage =
                    YouTubeSearchPage(emptyList(), null)

                override suspend fun resolvePlayback(videoId: String, forceRefresh: Boolean): YouTubeResolvedStream {
                    if (videoId == "aaaaaaaaaaa") {
                        slowStarted.complete(Unit)
                        slowGate.await()
                    }
                    return YouTubeResolvedStream(
                        videoId = videoId,
                        title = if (videoId == "bbbbbbbbbbb") "Fast Cut-In Song" else "Slow Song",
                        uploader = "Up",
                        durationMs = 10_000L,
                        videoUrl = "https://example.invalid/$videoId.mp4",
                        separateAudioUrl = null
                    )
                }

                override fun invalidateStreamCache(videoId: String) {}
            }

            val player = FakeKtvPlayer()
            val backend = SqliteKtvControlBackend(db, player, store, youtubeService = fakeYt)

            // 1. startIdlePublicPlaybackIfNeeded 不可中斷正在播放或暫停中的公播歌曲
            assertTrue(backend.startIdlePublicPlaybackIfNeeded())
            val firstTrackId = player.state.value.currentTrack!!.id
            assertTrue(player.state.value.currentTrack!!.isPublicPlayback)
            assertFalse(backend.startIdlePublicPlaybackIfNeeded())
            assertEquals(firstTrackId, player.state.value.currentTrack!!.id)
            player.pause()
            assertFalse(backend.startIdlePublicPlaybackIfNeeded())
            assertEquals(firstTrackId, player.state.value.currentTrack!!.id)

            // 2. 慢速 YouTube 解析進行中時，插播新 YouTube 歌曲應取代先前的解析結果而不被覆蓋
            val slowJob = async {
                backend.addYouTube("aaaaaaaaaaa", "Slow Song", "Up", 10_000L, first = false)
            }
            withTimeout(2_000L) { slowStarted.await() }

            backend.addYouTube("bbbbbbbbbbb", "Fast Cut-In Song", "Up", 10_000L, first = true)
            assertEquals("Fast Cut-In Song", player.state.value.currentTrack?.title)

            slowGate.complete(Unit)
            slowJob.await()
            assertEquals("Fast Cut-In Song", player.state.value.currentTrack?.title)
        }
    }

    @Test
    fun pinAuthIsolatesClientsWithExponentialBackoffAndServerHardensOriginContentTypeChunkedAndPathLeak() = runBlocking<Unit> {
        val dbFile = temp.newFile("sec-harden.db")
        val settingsFile = File(temp.root, "sec-harden-settings.json")
        val mediaFile = temp.newFile("安全曲目.mpg").apply { writeBytes(ByteArray(128)) }

        val clock = AtomicLong(100_000L)
        val store = KtvSettingsStore(settingsFile)
        store.save(KtvSettingsSnapshot(serverPort = 0, lanPin = "1234"))
        val isolatedAuth = PinAuthManager(store) { clock.get() }

        // 1. 分 IP 鎖定 + 指數退避：IP1 連錯 5 次鎖 5 秒，但 IP2 仍可正常登入
        repeat(5) { assertEquals(null, isolatedAuth.authenticate("0000", "192.168.1.10")) }
        val lockedFirst = runCatching { isolatedAuth.authenticate("1234", "192.168.1.10") }
        assertTrue(lockedFirst.exceptionOrNull() is SecurityException)
        assertTrue(isolatedAuth.authenticate("1234", "192.168.1.20") != null)

        clock.addAndGet(5_001L)
        repeat(5) { assertEquals(null, isolatedAuth.authenticate("0000", "192.168.1.10")) }
        clock.addAndGet(6_000L) // 超過 5 秒但未達第二次 10 秒退避
        assertTrue(runCatching { isolatedAuth.authenticate("1234", "192.168.1.10") }.exceptionOrNull() is SecurityException)
        clock.addAndGet(4_001L) // 合計超過 10 秒後解鎖
        assertTrue(isolatedAuth.authenticate("1234", "192.168.1.10") != null)

        // 2. Origin/Content-Type/Chunked/token eviction/API path leak 驗證
        val port = ServerSocket(0).use { it.localPort }
        store.save(KtvSettingsSnapshot(serverPort = port, lanPin = "2468"))
        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "sec-1",
                    path = mediaFile.absolutePath,
                    volumeId = "local_0",
                    fileName = mediaFile.name,
                    title = "安全測試歌",
                    sizeBytes = 128L,
                    modifiedAt = 1L,
                    durationMs = 100_000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 5,
                    pinyinInitial = "AQCSG",
                    bopomofoInitial = "ㄢ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 1L
                )
            )
            val backend = SqliteKtvControlBackend(db, FakeKtvPlayer(), store)
            val auth = PinAuthManager(store)
            val server = KtvHttpWebSocketServer(port, backend, auth)
            server.start(KtvHttpWebSocketServer.WS_SOCKET_READ_TIMEOUT_MS, false)
            try {
                // 正確登入取得 token
                val (authCode, authBody) = httpPost("http://127.0.0.1:$port/api/v1/auth", """{"pin":"2468"}""")
                assertEquals(200, authCode)
                val token = JSONObject(authBody).getString("token")

                // /api/v1/songs 不得回傳主機實體檔案 path
                val (songsCode, songsBody) = httpGet("http://127.0.0.1:$port/api/v1/songs", token)
                assertEquals(200, songsCode)
                val songsArr = JSONArray(songsBody)
                assertEquals(1, songsArr.length())
                assertFalse("LAN JSON API must not expose local path", songsArr.getJSONObject(0).has("path"))

                // 跨站 Origin 檢查與非 JSON Content-Type 檢查
                assertFalse(KtvHttpWebSocketServer.isAllowedOrigin("https://evil.example", "127.0.0.1:$port"))
                assertTrue(KtvHttpWebSocketServer.isAllowedOrigin("http://127.0.0.1:$port", "127.0.0.1:$port"))

                val jsonPayload = """{"songId":"sec-1"}"""
                val jsonBytes = jsonPayload.toByteArray(Charsets.UTF_8)
                val badOriginReq = buildString {
                    append("POST /api/v1/queue HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Origin: https://evil.example\r\n")
                    append("Authorization: Bearer $token\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${jsonBytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                    append(jsonPayload)
                }
                val badOriginResp = Socket("127.0.0.1", port).use { sock ->
                    sock.soTimeout = 3000
                    sock.getOutputStream().write(badOriginReq.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    sock.getInputStream().bufferedReader(Charsets.UTF_8).readText()
                }
                assertTrue("Expected 403 Forbidden for cross-origin POST, got: $badOriginResp", badOriginResp.startsWith("HTTP/1.1 403"))

                val badCtConn = (URL("http://127.0.0.1:$port/api/v1/queue").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "text/plain")
                    setRequestProperty("Authorization", "Bearer $token")
                    outputStream.use { it.write("""{"songId":"sec-1"}""".toByteArray(Charsets.UTF_8)) }
                }
                val (badCtCode, _) = readHttpResponse(badCtConn)
                assertEquals(415, badCtCode)

                // Chunked HTTP POST 正確解包
                val chunkHex = Integer.toHexString(jsonBytes.size)
                val rawChunkedReq = buildString {
                    append("POST /api/v1/queue HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Authorization: Bearer $token\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("Connection: close\r\n\r\n")
                    append("$chunkHex\r\n$jsonPayload\r\n0\r\n\r\n")
                }
                val rawResp = Socket("127.0.0.1", port).use { sock ->
                    sock.soTimeout = 3000
                    sock.getOutputStream().write(rawChunkedReq.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    sock.getInputStream().bufferedReader(Charsets.UTF_8).readText()
                }
                assertTrue("Expected 200 OK for chunked request, got: $rawResp", rawResp.startsWith("HTTP/1.1 200"))

                // WS 連線後若 Token 失效，broadcast 時應立即踢除該 WS 連線
                val openLatch = CountDownLatch(1)
                val closeLatch = CountDownLatch(1)
                val wsClient = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:$port/ws/v1?token=$token"), object : WebSocket.Listener {
                        override fun onOpen(webSocket: WebSocket) {
                            openLatch.countDown()
                            webSocket.request(1)
                        }

                        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
                            closeLatch.countDown()
                            return null
                        }
                    }).get(3, TimeUnit.SECONDS)
                assertTrue(openLatch.await(2, TimeUnit.SECONDS))
                assertEquals(1, server.connectedClientCount())

                auth.invalidateTokens()
                server.broadcast("state", mapOf("test" to true))
                assertTrue("Expired token WS client should be evicted on broadcast", closeLatch.await(3, TimeUnit.SECONDS))
                assertEquals(0, server.connectedClientCount())
                runCatching { wsClient.abort() }
                Unit
            } finally {
                server.stop()
            }
        }
    }

    @Test
    fun playCountRequiresThresholdPlaybackAndDoesNotCountPublicOrQuickSkips() = runBlocking {
        val tracker = PlaybackPlayCountTracker()
        val userTrack = KtvTrack(id = "u1", sourceUri = "D:\\a.mpg", title = "測試歌", isPublicPlayback = false)
        val userTrack2 = KtvTrack(id = "u2", sourceUri = "D:\\b.mpg", title = "第二首", isPublicPlayback = false)
        val shortTrack = KtvTrack(id = "u3", sourceUri = "D:\\c.mpg", title = "短歌", isPublicPlayback = false)
        val publicTrack = KtvTrack(id = "p1", sourceUri = "D:\\p.mpg", title = "公播歌", isPublicPlayback = true)

        fun playingState(t: KtvTrack, durationMs: Long = 180_000L, pb: KtvPlaybackState = KtvPlaybackState.READY, playing: Boolean = true) =
            KtvPlayerState(currentTrack = t, playbackState = pb, isPlaying = playing, durationMs = durationMs)

        // 1. 播 2 秒就切歌不應計次
        assertEquals(null, tracker.onPlayerState(playingState(userTrack), nowMs = 1_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack), nowMs = 3_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2), nowMs = 4_000L))

        // 2. 暫停期間不計入累積時間，達到 15 秒才計一次，後續 Tick 不重複計次
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2, playing = false), nowMs = 20_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2, playing = true), nowMs = 24_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2, playing = true), nowMs = 29_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2, playing = true), nowMs = 34_000L))
        assertEquals("u2", tracker.onPlayerState(playingState(userTrack2, playing = true), nowMs = 39_000L))
        assertEquals(null, tracker.onPlayerState(playingState(userTrack2, playing = true), nowMs = 44_000L))

        // 3. 短歌（總長 8 秒）達曲長一半（4 秒）即計次
        assertEquals(null, tracker.onPlayerState(playingState(shortTrack, durationMs = 8_000L), nowMs = 50_000L))
        assertEquals("u3", tracker.onPlayerState(playingState(shortTrack, durationMs = 8_000L), nowMs = 54_500L))

        // 4. 公播歌曲無論播多久都絕不計次
        var t = 60_000L
        repeat(10) {
            t += 4_000L
            assertEquals(null, tracker.onPlayerState(playingState(publicTrack), nowMs = t))
        }

        // 5. Backend 切歌不再預扣寫 playCount / sung_history，需由 recordSongPlayed 延後記錄
        val dbFile = temp.newFile("threshold-playcount.db")
        val mediaFile = temp.newFile("threshold.mpg").apply { writeBytes(ByteArray(128)) }
        KtvDatabase(dbFile).use { db ->
            db.songDao().insertIfNew(
                SongEntity(
                    id = "s-thr",
                    path = mediaFile.absolutePath,
                    volumeId = "local_0",
                    fileName = mediaFile.name,
                    title = "門檻測試曲",
                    sizeBytes = 128L,
                    modifiedAt = 1L,
                    durationMs = 180_000L,
                    language = "國語",
                    category = "男歌手",
                    wordCount = 5,
                    pinyinInitial = "MKCSQ",
                    bopomofoInitial = "ㄇ",
                    channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL.name,
                    performanceType = null,
                    available = true,
                    parseSucceeded = true,
                    addedAt = 1L
                )
            )
            val backend = SqliteKtvControlBackend(db, FakeKtvPlayer())
            backend.add("s-thr", first = false)
            assertEquals(0L, db.songDao().findById("s-thr")!!.playCount)
            assertEquals(0, db.sungHistoryDao().count())

            backend.recordSongPlayed("s-thr", 123_456L)
            assertEquals(1L, db.songDao().findById("s-thr")!!.playCount)
            assertEquals(1, db.sungHistoryDao().count())
        }
    }

    private fun writeMinimalStereoWav(file: File, durationMs: Int) {
        val sampleRate = 16_000
        val channels = 2
        val bitsPerSample = 16
        val totalFrames = (sampleRate * durationMs) / 1000
        val dataSize = totalFrames * channels * (bitsPerSample / 8)
        val buf = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * channels * (bitsPerSample / 8))
        buf.putShort((channels * (bitsPerSample / 8)).toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        file.writeBytes(buf.array())
    }

    private fun httpGet(url: String, token: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }
        return readHttpResponse(conn)
    }

    private fun httpPost(url: String, json: String, token: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 2000
            readTimeout = 2000
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }
        return readHttpResponse(conn)
    }

    private fun readHttpResponse(conn: HttpURLConnection): Pair<Int, String> {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to body
    }
}
