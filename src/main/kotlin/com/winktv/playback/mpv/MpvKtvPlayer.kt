package com.winktv.playback.mpv

import com.sun.jna.Pointer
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
import com.winktv.domain.scan.LyricLine
import com.winktv.domain.scan.LyricsParser
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.domain.youtube.YouTubeOkHttpDownloader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.roundToLong

/**
 * Windows libmpv 播放核心實作：
 * - 支援所有 KTV 格式（.mpg/.dat/.vob/.mkv/.mp4/YouTube 雙串流/外掛伴唱音軌）
 * - 支援多音軌切換、外掛伴唱切換、左右聲道分離、即時帶限中央消人聲與 rubberband 無縫升降調
 * - 透過 ASS `osd-overlay` 直接在視訊渲染層繪製 .lrc 同步歌詞與歌曲資訊橫幅
 */
class MpvKtvPlayer : KtvPlayer {
    private val lock = Any()
    private val released = AtomicBoolean(false)
    @Volatile
    private var cachedSystemVolume: Int = WindowsSystemVolume.getCachedVolumePercent()
    private val mutableState = MutableStateFlow(
        KtvPlayerState(
            engine = PlayerEngine.LIBMPV,
            systemVolume = cachedSystemVolume,
            systemVolumeMax = 100
        )
    )
    override val state: StateFlow<KtvPlayerState> = mutableState.asStateFlow()

    private val lib: LibMpvNative? = LibMpv.instance()
    private var ctx: Pointer? = null
    private var eventThread: Thread? = null

    private var playlist: List<KtvTrack> = emptyList()
    private var currentIndex: Int = -1
    private var currentTrack: KtvTrack? = null
    private var loadGeneration: Long = 0L
    private var expectedPlaylistEntryId: Long = 0L
    private var minValidPlaylistEntryId: Long = 0L

    private var vocalMode = VocalMode.ACCOMPANIMENT
    private var playbackMode = PlaybackMode.SEQUENCE
    private var channelMode = ChannelOutputMode.NORMAL
    private var keySemitones = 0
    private var resetKeyOnTrackChange = true
    private var resetVocalOnTrackChange = false
    private var defaultVocalMode = VocalMode.ACCOMPANIMENT
    private var maxAppVolume = 100
    private var appVolume = 100
    private var audioDevice = "auto"
    private var showOsdLyricsAndInfo = true

    private var isPaused = false
    private var positionMs = 0L
    private var durationMs = 0L
    private var playbackState = KtvPlaybackState.IDLE
    private var lastError: String? = null

    private var originalAudioTrackId = 1
    private var accompanimentAudioTrackId: Int? = null
    private var detectedAudioTrackIds: List<Int> = emptyList()
    private var primaryAudioChannelCount = 2
    private var audioTrackCount = 0
    private var hasSidecarAudio = false
    private var hasTextSubtitles = false
    private var useRubberband = true
    private var attachedHwnd = 0L
    private var lastAttachedHwnd = 0L
    private var voDisabled = false
    private var eventThreadStarted = false

    private var loadedLrcLines: List<LyricLine> = emptyList()
    private var lastRenderedLyric: String? = null
    private var lastBannerText: String? = null
    private var bannerExpiresAtMs: Long = 0L

    init {
        Thread({
            if (!released.get()) {
                val vol = WindowsSystemVolume.getMasterVolumePercent()
                synchronized(lock) {
                    if (!released.get() && cachedSystemVolume != vol) {
                        cachedSystemVolume = vol
                        mutableState.value = mutableState.value.copy(systemVolume = vol)
                    }
                }
            }
        }, "winktv-sysvol-init").apply { isDaemon = true }.start()

        if (lib == null) {
            lastError = "找不到 libmpv-2.dll（請執行 scripts/fetch-libmpv.ps1 下載）"
            mutableState.value = mutableState.value.copy(
                nativeAvailable = false,
                errorMessage = lastError
            )
        } else {
            initMpvInstance(lib)
        }
    }

    private fun initMpvInstance(mpv: LibMpvNative) {
        val handle = mpv.mpv_create()
        if (handle == null) {
            lastError = "無法建立 libmpv 播放核心"
            mutableState.value = mutableState.value.copy(nativeAvailable = false, errorMessage = lastError)
            return
        }
        mpv.mpv_set_option_string(handle, "vo", "gpu")
        mpv.mpv_set_option_string(handle, "hwdec", "auto-safe")
        mpv.mpv_set_option_string(handle, "keep-open", "no")
        mpv.mpv_set_option_string(handle, "idle", "yes")
        mpv.mpv_set_option_string(handle, "osc", "no")
        mpv.mpv_set_option_string(handle, "osd-level", "0")
        mpv.mpv_set_option_string(handle, "input-default-bindings", "no")
        mpv.mpv_set_option_string(handle, "input-vo-keyboard", "no")
        mpv.mpv_set_option_string(handle, "sub-auto", "no")
        mpv.mpv_set_option_string(handle, "ytdl", "no")
        mpv.mpv_set_option_string(handle, "audio-client-name", "zouchang-ktv")
        mpv.mpv_set_option_string(handle, "user-agent", YouTubeOkHttpDownloader.DEFAULT_USER_AGENT)
        mpv.mpv_set_option_string(handle, "demuxer-lavf-o", "fflags=+genpts")
        mpv.mpv_set_option_string(handle, "network-timeout", "15")

        val rc = mpv.mpv_initialize(handle)
        if (rc < 0) {
            mpv.mpv_terminate_destroy(handle)
            lastError = "libmpv 初始化失敗：${mpv.mpv_error_string(rc) ?: rc}"
            mutableState.value = mutableState.value.copy(nativeAvailable = false, errorMessage = lastError)
            return
        }
        ctx = handle
        mpv.mpv_observe_property(handle, 1L, "time-pos", LibMpv.MPV_FORMAT_DOUBLE)
        mpv.mpv_observe_property(handle, 2L, "duration", LibMpv.MPV_FORMAT_DOUBLE)
        mpv.mpv_observe_property(handle, 3L, "pause", LibMpv.MPV_FORMAT_FLAG)

        eventThreadStarted = true
        eventThread = Thread({ runEventLoop(mpv, handle) }, "winktv-mpv-events").apply {
            isDaemon = true
            start()
        }
        applyVolumeLocked()
    }

    override fun setPlaylist(tracks: List<KtvTrack>, startIndex: Int, playWhenReady: Boolean) {
        synchronized(lock) {
            if (released.get()) return
            playlist = tracks.toList()
            if (playlist.isEmpty()) {
                loadGeneration++
                expectedPlaylistEntryId = 0L
                currentIndex = -1
                currentTrack = null
                playbackState = KtvPlaybackState.IDLE
                isPaused = false
                positionMs = 0L
                durationMs = 0L
                loadedLrcLines = emptyList()
                lastError = null
                ctx?.let { handle ->
                    lib?.let {
                        LibMpv.command(it, handle, "stop")
                        clearOverlaysLocked(it, handle)
                    }
                }
                publishStateLocked()
                return
            }
            val safeIndex = startIndex.coerceIn(0, playlist.lastIndex)
            loadTrackAtIndexLocked(safeIndex, playWhenReady)
        }
    }

    override fun play() {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            LibMpv.setFlagProperty(mpv, handle, "pause", false)
            isPaused = false
            publishStateLocked()
        }
    }

    override fun pause() {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            LibMpv.setFlagProperty(mpv, handle, "pause", true)
            isPaused = true
            publishStateLocked()
        }
    }

    override fun togglePlayPause() {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            val nextPaused = !isPaused
            LibMpv.setFlagProperty(mpv, handle, "pause", nextPaused)
            isPaused = nextPaused
            publishStateLocked()
        }
    }

    override fun next() {
        synchronized(lock) {
            if (playlist.isEmpty()) return
            val nextIndex = currentIndex + 1
            if (nextIndex < playlist.size) {
                loadTrackAtIndexLocked(nextIndex, true)
            } else {
                ctx?.let { handle ->
                    lib?.let {
                        LibMpv.command(it, handle, "stop")
                        clearOverlaysLocked(it, handle)
                    }
                }
                playbackState = KtvPlaybackState.ENDED
                isPaused = false
                publishStateLocked()
            }
        }
    }

    override fun replay() {
        synchronized(lock) {
            currentTrack ?: return
            if (playbackState == KtvPlaybackState.ERROR || playbackState == KtvPlaybackState.ENDED || playbackState == KtvPlaybackState.IDLE) {
                loadTrackAtIndexLocked(currentIndex.coerceAtLeast(0), true)
                return
            }
            val handle = ctx ?: return
            val mpv = lib ?: return
            LibMpv.command(mpv, handle, "seek", "0", "absolute")
            LibMpv.setFlagProperty(mpv, handle, "pause", false)
            positionMs = 0L
            isPaused = false
            lastRenderedLyric = null
            publishStateLocked()
        }
    }

    override fun seekTo(positionMs: Long) {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            val targetSec = (positionMs.coerceAtLeast(0L) / 1000.0)
            LibMpv.command(mpv, handle, "seek", String.format(java.util.Locale.US, "%.3f", targetSec), "absolute")
            this.positionMs = positionMs.coerceAtLeast(0L)
            publishStateLocked()
        }
    }

    override fun setPlaybackMode(mode: PlaybackMode) {
        synchronized(lock) {
            playbackMode = mode
            ctx?.let { handle ->
                lib?.mpv_set_property_string(handle, "loop-file", if (mode == PlaybackMode.LOOP_SINGLE) "inf" else "no")
            }
            publishStateLocked()
        }
    }

    override fun setVocalMode(mode: VocalMode) {
        synchronized(lock) {
            if (!computeVocalSwitchSupportedLocked()) return
            vocalMode = mode
            applyAudioPipelineLocked()
            publishStateLocked()
        }
    }

    override fun setChannelMode(mode: ChannelOutputMode) {
        synchronized(lock) {
            channelMode = mode
            applyAudioPipelineLocked()
            publishStateLocked()
        }
    }

    override fun setCurrentTrackChannelMap(channelMap: ChannelMap) {
        synchronized(lock) {
            val track = currentTrack ?: return
            currentTrack = track.copy(channelMap = channelMap)
            applyAudioPipelineLocked()
            publishStateLocked()
        }
    }

    override fun setCurrentTrackPreferredKey(semitones: Int?) {
        synchronized(lock) {
            val track = currentTrack ?: return
            currentTrack = track.copy(preferredKeySemitones = semitones?.coerceIn(-6, 6))
            publishStateLocked()
        }
    }

    override fun selectAudioTrack(trackIndex1Based: Int) {
        if (trackIndex1Based < 1) return
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            val track = currentTrack
            val targetAid = detectedAudioTrackIds.getOrNull(trackIndex1Based - 1) ?: trackIndex1Based
            LibMpv.setLongProperty(mpv, handle, "aid", targetAid.toLong())
            val spec = MpvAudioFilterBuilder.build(
                vocalMode = vocalMode,
                channelMap = track?.channelMap ?: ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
                channelMode = channelMode,
                keySemitones = keySemitones,
                hasMultipleAudioTracks = true,
                hasSidecarAudio = hasSidecarAudio,
                useRubberband = useRubberband,
                volumeOffsetDb = track?.volumeOffsetDb ?: 0,
                isMono = (primaryAudioChannelCount == 1)
            )
            mpv.mpv_set_property_string(handle, "af", spec.afValue)
            vocalMode = when {
                accompanimentAudioTrackId != null && targetAid == accompanimentAudioTrackId -> VocalMode.ACCOMPANIMENT
                targetAid == originalAudioTrackId -> VocalMode.ORIGINAL
                trackIndex1Based == 1 -> VocalMode.ORIGINAL
                else -> VocalMode.ACCOMPANIMENT
            }
            publishStateLocked()
        }
    }

    override fun setKeySemitones(semitones: Int) {
        synchronized(lock) {
            keySemitones = semitones.coerceIn(-6, 6)
            applyAudioPipelineLocked()
            publishStateLocked()
        }
    }

    override fun setResetKeyOnTrackChange(enabled: Boolean) {
        synchronized(lock) {
            resetKeyOnTrackChange = enabled
        }
    }

    override fun setResetVocalOnTrackChange(enabled: Boolean, defaultMode: VocalMode) {
        synchronized(lock) {
            resetVocalOnTrackChange = enabled
            defaultVocalMode = defaultMode
        }
    }

    override fun setAppVolume(volume: Int) {
        synchronized(lock) {
            appVolume = volume.coerceIn(0, maxAppVolume)
            applyVolumeLocked()
            publishStateLocked()
        }
    }

    override fun setMaxAppVolume(maxVolume: Int) {
        synchronized(lock) {
            maxAppVolume = maxVolume.coerceIn(30, 100)
            if (appVolume > maxAppVolume) appVolume = maxAppVolume
            applyVolumeLocked()
            publishStateLocked()
        }
    }

    override fun setSystemVolume(volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        synchronized(lock) {
            cachedSystemVolume = clamped
            mutableState.value = mutableState.value.copy(systemVolume = clamped)
        }
        WindowsSystemVolume.setMasterVolumePercentAsync(clamped)
    }

    override fun adjustSystemVolume(delta: Int) {
        val current = WindowsSystemVolume.getMasterVolumePercent()
        setSystemVolume((current + delta).coerceIn(0, 100))
    }

    override fun refreshSystemVolume() {
        val current = WindowsSystemVolume.getMasterVolumePercent()
        synchronized(lock) {
            if (cachedSystemVolume != current) {
                cachedSystemVolume = current
                mutableState.value = mutableState.value.copy(systemVolume = current)
            }
        }
    }

    override fun listAudioDevices(): List<AudioDeviceOption> {
        val mpv = lib ?: return listOf(AudioDeviceOption("auto", "系統預設輸出裝置"))
        val rawJson = synchronized(lock) {
            if (released.get()) return@synchronized null
            val handle = ctx ?: return@synchronized null
            LibMpv.getStringProperty(mpv, handle, "audio-device-list")
        } ?: return listOf(AudioDeviceOption("auto", "系統預設輸出裝置"))
        return runCatching {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    val desc = obj.optString("description", "").trim()
                    if (name.isNotEmpty()) {
                        add(AudioDeviceOption(name, desc.ifEmpty { name }))
                    }
                }
            }.ifEmpty { listOf(AudioDeviceOption("auto", "系統預設輸出裝置")) }
        }.getOrElse {
            listOf(AudioDeviceOption("auto", "系統預設輸出裝置"))
        }
    }

    override fun setAudioDevice(deviceName: String) {
        val clean = deviceName.trim().ifEmpty { "auto" }
        synchronized(lock) {
            audioDevice = clean
            ctx?.let { handle ->
                lib?.mpv_set_property_string(handle, "audio-device", clean)
            }
            publishStateLocked()
        }
    }

    override fun setShowOsdLyricsAndInfo(enabled: Boolean) {
        synchronized(lock) {
            showOsdLyricsAndInfo = enabled
            val handle = ctx
            val mpv = lib
            if (handle != null && mpv != null) {
                mpv.mpv_set_property_string(handle, "sub-visibility", if (enabled) "yes" else "no")
                if (!enabled) {
                    clearOverlaysLocked(mpv, handle)
                } else {
                    refreshLyricOverlayLocked(mpv, handle)
                }
            }
        }
    }

    override fun updateLyricsOverlay(text: String?) {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            if (!showOsdLyricsAndInfo || text.isNullOrBlank()) {
                LibMpv.command(mpv, handle, "osd-overlay", "1", "none", "")
                return
            }
            val ass = "{\\an2\\fs34\\b1\\bord2.5\\shad1\\c&HFFFFFF&\\3c&H1E1B4B&\\pos(640,685)}${escapeAss(text)}"
            LibMpv.command(mpv, handle, "osd-overlay", "1", "ass-events", ass, "1280", "720")
        }
    }

    override fun updateSongBanner(text: String?) {
        synchronized(lock) {
            val handle = ctx ?: return
            val mpv = lib ?: return
            if (!showOsdLyricsAndInfo || text.isNullOrBlank()) {
                lastBannerText = null
                LibMpv.command(mpv, handle, "osd-overlay", "2", "none", "")
                return
            }
            lastBannerText = text
            bannerExpiresAtMs = System.currentTimeMillis() + 4_500L
            val ass = "{\\an7\\fs24\\b1\\bord2\\shad1\\c&H38BDF8&\\3c&H0A1336&\\pos(32,28)}${escapeAss(text)}"
            LibMpv.command(mpv, handle, "osd-overlay", "2", "ass-events", ass, "1280", "720")
        }
    }

    override fun attachVideoWindow(hwnd: Long) {
        synchronized(lock) {
            if (hwnd == 0L || released.get()) return
            if (hwnd == attachedHwnd && !voDisabled) return
            val prevActiveHwnd = lastAttachedHwnd
            val needVoReset = voDisabled || (prevActiveHwnd != 0L && prevActiveHwnd != hwnd)
            attachedHwnd = hwnd
            lastAttachedHwnd = hwnd
            val handle = ctx ?: return
            val mpv = lib ?: return
            // 雙螢幕切換、detach 后重連或真正跨視窗更換 HWND 時，先確保關閉 VO 再切換 wid 與重啟 gpu swapchain，避免黑屏
            if (needVoReset) {
                if (!voDisabled) {
                    mpv.mpv_set_property_string(handle, "vo", "null")
                }
                LibMpv.setLongProperty(mpv, handle, "wid", hwnd)
                mpv.mpv_set_property_string(handle, "vo", "gpu")
                voDisabled = false
            } else {
                LibMpv.setLongProperty(mpv, handle, "wid", hwnd)
            }
        }
    }

    override fun detachVideoWindow() {
        synchronized(lock) {
            attachedHwnd = 0L
            voDisabled = true
            val handle = ctx ?: return
            val mpv = lib ?: return
            mpv.mpv_set_property_string(handle, "vo", "null")
            LibMpv.setLongProperty(mpv, handle, "wid", 0L)
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        val handle: Pointer?
        val thread: Thread?
        val ownsDestroyInEventThread: Boolean
        val mpv = lib
        synchronized(lock) {
            handle = ctx
            ctx = null
            thread = eventThread
            eventThread = null
            ownsDestroyInEventThread = eventThreadStarted
        }
        if (handle != null && mpv != null) {
            runCatching { LibMpv.commandAsync(mpv, handle, 0L, "quit") }
            runCatching { mpv.mpv_wakeup(handle) }
        }
        if (thread != null && Thread.currentThread() !== thread) {
            runCatching { thread.join(3_000L) }
        }
        // 僅在事件執行緒尚未啟動時於此銷毀 handle；若已啟動則由 runEventLoop finally 獨佔釋放，杜絕 3 秒超時引發 UAF
        if (handle != null && mpv != null && !ownsDestroyInEventThread) {
            runCatching { mpv.mpv_terminate_destroy(handle) }
        }
    }

    private fun loadTrackAtIndexLocked(index: Int, playWhenReady: Boolean) {
        val track = playlist.getOrNull(index) ?: return
        loadGeneration++
        minValidPlaylistEntryId = maxOf(minValidPlaylistEntryId, expectedPlaylistEntryId)
        expectedPlaylistEntryId = 0L
        currentIndex = index
        currentTrack = track
        if (track.initialKeySemitones != null) {
            keySemitones = track.initialKeySemitones.coerceIn(-6, 6)
        } else if (resetKeyOnTrackChange) {
            keySemitones = 0
        }
        if (resetVocalOnTrackChange) vocalMode = defaultVocalMode
        channelMode = ChannelOutputMode.NORMAL

        positionMs = 0L
        durationMs = 0L
        isPaused = !playWhenReady
        lastError = null
        playbackState = KtvPlaybackState.BUFFERING
        originalAudioTrackId = 1
        accompanimentAudioTrackId = null
        detectedAudioTrackIds = emptyList()
        primaryAudioChannelCount = 2
        audioTrackCount = 0
        hasSidecarAudio = !track.accompanimentPath.isNullOrBlank()
        hasTextSubtitles = false
        lastRenderedLyric = null
        loadedLrcLines = loadSidecarLrcIfPresent(track.lyricsPath)

        val handle = ctx
        val mpv = lib
        if (handle == null || mpv == null) {
            playbackState = KtvPlaybackState.ERROR
            lastError = "libmpv 尚未載入"
            publishStateLocked()
            return
        }

        if (attachedHwnd != 0L) {
            if (voDisabled) {
                LibMpv.setLongProperty(mpv, handle, "wid", attachedHwnd)
                mpv.mpv_set_property_string(handle, "vo", "gpu")
                voDisabled = false
            } else {
                LibMpv.setLongProperty(mpv, handle, "wid", attachedHwnd)
            }
        }
        mpv.mpv_set_property_string(handle, "loop-file", if (playbackMode == PlaybackMode.LOOP_SINGLE) "inf" else "no")
        mpv.mpv_set_property_string(handle, "audio-device", audioDevice)
        mpv.mpv_set_property_string(handle, "aid", "auto")
        mpv.mpv_set_property_string(handle, "af", "")
        mpv.mpv_set_property_string(handle, "audio-files", "")
        mpv.mpv_set_property_string(handle, "sub-files", "")
        LibMpv.setFlagProperty(mpv, handle, "pause", !playWhenReady)
        clearOverlaysLocked(mpv, handle)

        val rc = LibMpv.command(mpv, handle, "loadfile", track.sourceUri, "replace")
        if (rc < 0) {
            playbackState = KtvPlaybackState.ERROR
            lastError = "載入媒體失敗：${mpv.mpv_error_string(rc) ?: rc}"
        } else {
            val entryId = LibMpv.getLongProperty(mpv, handle, "playlist/0/id") ?: 0L
            expectedPlaylistEntryId = entryId
            if (entryId > minValidPlaylistEntryId) {
                minValidPlaylistEntryId = entryId
            }
        }
        publishStateLocked()
    }

    private fun runEventLoop(mpv: LibMpvNative, handle: Pointer) {
        try {
            while (!released.get()) {
                val ev = runCatching { mpv.mpv_wait_event(handle, 0.25) }.getOrNull() ?: continue
                if (ev.event_id == LibMpv.MPV_EVENT_SHUTDOWN) break
                if (released.get()) break
                try {
                    when (ev.event_id) {
                        LibMpv.MPV_EVENT_NONE -> {
                            synchronized(lock) {
                                if (released.get() || ctx !== handle) return@synchronized
                                if (lastBannerText != null && System.currentTimeMillis() >= bannerExpiresAtMs) {
                                    lastBannerText = null
                                    LibMpv.command(mpv, handle, "osd-overlay", "2", "none", "")
                                }
                            }
                        }
                        LibMpv.MPV_EVENT_START_FILE -> onStartFile(handle, ev.data)
                        LibMpv.MPV_EVENT_FILE_LOADED -> onFileLoaded(mpv, handle)
                        LibMpv.MPV_EVENT_END_FILE -> onEndFile(mpv, handle, ev.data)
                        LibMpv.MPV_EVENT_PROPERTY_CHANGE -> onPropertyChange(mpv, handle, ev.data)
                    }
                } catch (t: Throwable) {
                    logger.log(Level.WARNING, "mpv event dispatch error (event_id=${ev.event_id})", t)
                }
            }
        } finally {
            runCatching { mpv.mpv_terminate_destroy(handle) }
        }
    }

    private fun onStartFile(handle: Pointer, data: Pointer?) {
        if (data == null) return
        val startInfo = MpvEventStartFile(data)
        synchronized(lock) {
            if (released.get() || ctx !== handle) return
            if (expectedPlaylistEntryId == 0L && startInfo.playlist_entry_id > minValidPlaylistEntryId) {
                expectedPlaylistEntryId = startInfo.playlist_entry_id
                minValidPlaylistEntryId = maxOf(minValidPlaylistEntryId, startInfo.playlist_entry_id)
            }
        }
    }

    private fun onFileLoaded(mpv: LibMpvNative, handle: Pointer) {
        val loadGen: Long
        val expectedEntryId: Long
        val track: KtvTrack
        val sidecarAudio: String?
        val extraAudioUrl: String?
        val lrcPath: String?
        val showOsd: Boolean
        synchronized(lock) {
            if (released.get() || ctx !== handle) return
            track = currentTrack ?: return
            loadGen = loadGeneration
            expectedEntryId = expectedPlaylistEntryId
            sidecarAudio = track.accompanimentPath?.takeIf { File(it).isFile }
            extraAudioUrl = track.separateAudioUrl
            lrcPath = track.lyricsPath
            showOsd = showOsdLyricsAndInfo
        }

        if (expectedEntryId > 0L) {
            val activeEntryId = LibMpv.getLongProperty(mpv, handle, "playlist/0/id") ?: 0L
            if (activeEntryId > 0L && activeEntryId != expectedEntryId) {
                return
            }
        }

        // 在鎖外執行可能耗時的 audio-add / sub-add（特別是 YouTube 遠端純音軌串流）
        if (extraAudioUrl != null && !released.get() && loadGeneration == loadGen) {
            val rc = LibMpv.command(mpv, handle, "audio-add", extraAudioUrl, "select")
            if (rc < 0 && !released.get() && loadGeneration == loadGen) {
                logger.log(Level.WARNING, "mpv audio-add (separateAudioUrl) failed rc=$rc for ${track.title}")
            }
        }
        if (sidecarAudio != null && !released.get() && loadGeneration == loadGen) {
            val rc = LibMpv.command(mpv, handle, "audio-add", sidecarAudio, "auto")
            if (rc < 0 && !released.get() && loadGeneration == loadGen) {
                logger.log(Level.WARNING, "mpv audio-add (sidecar) failed rc=$rc for ${track.title}")
            }
        }
        var addedSubtitles = false
        if (!lrcPath.isNullOrBlank() && !released.get() && loadGeneration == loadGen) {
            val ext = File(lrcPath).extension.lowercase()
            if (ext == "srt" || ext == "ass" || ext == "ssa") {
                val subRc = LibMpv.command(mpv, handle, "sub-add", lrcPath, "select")
                if (subRc >= 0) {
                    if (!released.get()) {
                        mpv.mpv_set_property_string(handle, "sub-visibility", if (showOsd) "yes" else "no")
                    }
                    addedSubtitles = true
                }
            }
        }

        synchronized(lock) {
            if (released.get() || ctx !== handle || loadGeneration != loadGen || currentTrack == null) return
            hasTextSubtitles = addedSubtitles
            inspectAudioTracksLocked(mpv, handle, sidecarAudio)
            applyAudioPipelineLocked()

            durationMs = safeSecondsToMillis(LibMpv.getDoubleProperty(mpv, handle, "duration") ?: 0.0)
            playbackState = KtvPlaybackState.READY
            lastError = null
            if (showOsdLyricsAndInfo) {
                val artistLabel = track.artists.joinToString(" / ").ifBlank { "未知歌手" }
                updateSongBanner("♪ ${track.title}  —  $artistLabel")
            }
            publishStateLocked()
        }
    }

    private fun onEndFile(mpv: LibMpvNative, handle: Pointer, data: Pointer?) {
        if (data == null) return
        val endInfo = MpvEventEndFile(data)
        synchronized(lock) {
            if (released.get() || ctx !== handle) return
            if (currentTrack == null) return
            if (endInfo.playlist_entry_id > 0L && endInfo.playlist_entry_id < minValidPlaylistEntryId) {
                return
            }
            if (expectedPlaylistEntryId > 0L &&
                endInfo.playlist_entry_id > 0L &&
                endInfo.playlist_entry_id != expectedPlaylistEntryId
            ) {
                return
            }
            when (endInfo.reason) {
                LibMpv.MPV_END_FILE_REASON_REDIRECT -> {
                    if (endInfo.playlist_insert_id > 0L) {
                        expectedPlaylistEntryId = endInfo.playlist_insert_id
                        minValidPlaylistEntryId = maxOf(minValidPlaylistEntryId, endInfo.playlist_insert_id)
                    }
                }
                LibMpv.MPV_END_FILE_REASON_EOF -> {
                    playbackState = KtvPlaybackState.ENDED
                    isPaused = false
                    clearOverlaysLocked(mpv, handle)
                    publishStateLocked()
                }
                LibMpv.MPV_END_FILE_REASON_ERROR -> {
                    playbackState = KtvPlaybackState.ERROR
                    isPaused = false
                    val errText = mpv.mpv_error_string(endInfo.error) ?: "檔案無法播放 (${endInfo.error})"
                    lastError = errText
                    publishStateLocked()
                }
            }
        }
    }

    private fun onPropertyChange(mpv: LibMpvNative, handle: Pointer, data: Pointer?) {
        if (data == null) return
        val prop = MpvEventProperty(data)
        val propName = prop.name ?: return
        val propData = prop.data ?: return
        synchronized(lock) {
            if (released.get() || ctx !== handle) return
            when (propName) {
                "time-pos" -> if (prop.format == LibMpv.MPV_FORMAT_DOUBLE) {
                    if (playbackState == KtvPlaybackState.BUFFERING) return
                    val sec = propData.getDouble(0)
                    positionMs = safeSecondsToMillis(sec)
                    refreshLyricOverlayLocked(mpv, handle)
                    if (lastBannerText != null && System.currentTimeMillis() >= bannerExpiresAtMs) {
                        lastBannerText = null
                        LibMpv.command(mpv, handle, "osd-overlay", "2", "none", "")
                    }
                    publishStateLocked()
                }
                "duration" -> if (prop.format == LibMpv.MPV_FORMAT_DOUBLE) {
                    if (playbackState == KtvPlaybackState.BUFFERING) return
                    val sec = propData.getDouble(0)
                    durationMs = safeSecondsToMillis(sec)
                    publishStateLocked()
                }
                "pause" -> if (prop.format == LibMpv.MPV_FORMAT_FLAG) {
                    isPaused = propData.getInt(0) != 0
                    publishStateLocked()
                }
            }
        }
    }

    private fun inspectAudioTracksLocked(mpv: LibMpvNative, handle: Pointer, sidecarAudioPath: String?) {
        val count = LibMpv.getLongProperty(mpv, handle, "track-list/count")?.toInt() ?: 0
        val audioIds = ArrayList<Int>()
        var externalAccId: Int? = null
        var firstChannels = 2

        for (i in 0 until count) {
            val type = LibMpv.getStringProperty(mpv, handle, "track-list/$i/type") ?: continue
            if (type != "audio") continue
            val id = LibMpv.getLongProperty(mpv, handle, "track-list/$i/id")?.toInt() ?: continue
            val isExternal = LibMpv.getStringProperty(mpv, handle, "track-list/$i/external") == "yes"
            val extFilename = LibMpv.getStringProperty(mpv, handle, "track-list/$i/external-filename")
            val ch = LibMpv.getLongProperty(mpv, handle, "track-list/$i/demux-channel-count")?.toInt() ?: 2
            if (audioIds.isEmpty()) firstChannels = ch
            audioIds.add(id)
            if (sidecarAudioPath != null && isExternal && extFilename != null &&
                File(extFilename).name.equals(File(sidecarAudioPath).name, ignoreCase = true)
            ) {
                externalAccId = id
            }
        }

        // 若是 YouTube 分離串流，外掛的那條音軌其實是主音軌，不算雙音軌
        val effectiveTracks = if (currentTrack?.separateAudioUrl != null) 1 else audioIds.size
        detectedAudioTrackIds = audioIds.toList()
        audioTrackCount = effectiveTracks
        primaryAudioChannelCount = firstChannels
        hasSidecarAudio = externalAccId != null

        val assignment = MpvAudioFilterBuilder.resolveAudioTrackAssignment(
            audioTrackIds = audioIds,
            externalAccompanimentTrackId = externalAccId,
            separateAudioUrlPresent = currentTrack?.separateAudioUrl != null,
            vocalTrack = currentTrack?.vocalTrack ?: VocalTrackSetting.UNSPECIFIED
        )
        originalAudioTrackId = assignment.originalTrackId
        accompanimentAudioTrackId = assignment.accompanimentTrackId
    }

    private fun applyAudioPipelineLocked() {
        val handle = ctx ?: return
        val mpv = lib ?: return
        val track = currentTrack ?: return
        val hasMultiTrack = audioTrackCount >= 2

        // 1. 切換音軌（多音軌或外掛伴唱）；單音軌則切回主音軌避免遺留先前的 aid
        if (hasMultiTrack || accompanimentAudioTrackId != null) {
            val targetAid = if (vocalMode == VocalMode.ORIGINAL) {
                originalAudioTrackId
            } else {
                accompanimentAudioTrackId ?: originalAudioTrackId
            }
            LibMpv.setLongProperty(mpv, handle, "aid", targetAid.toLong())
        } else if (audioTrackCount > 0) {
            LibMpv.setLongProperty(mpv, handle, "aid", originalAudioTrackId.toLong())
        }

        // 2. 建構與套用濾波器（聲道分離 / 中央消人聲 / 升降調 / ReplayGain 音量補償）
        val isMono = primaryAudioChannelCount == 1
        val spec = MpvAudioFilterBuilder.build(
            vocalMode = vocalMode,
            channelMap = track.channelMap,
            channelMode = channelMode,
            keySemitones = keySemitones,
            hasMultipleAudioTracks = hasMultiTrack,
            hasSidecarAudio = hasSidecarAudio,
            useRubberband = useRubberband,
            volumeOffsetDb = track.volumeOffsetDb,
            isMono = isMono
        )
        val rc = mpv.mpv_set_property_string(handle, "af", spec.afValue)
        if (rc < 0 && keySemitones != 0 && useRubberband) {
            // 若當前 FFmpeg 編譯無 librubberband，自動降級至 asetrate+atempo
            useRubberband = false
            val fallbackSpec = MpvAudioFilterBuilder.build(
                vocalMode = vocalMode,
                channelMap = track.channelMap,
                channelMode = channelMode,
                keySemitones = keySemitones,
                hasMultipleAudioTracks = hasMultiTrack,
                hasSidecarAudio = hasSidecarAudio,
                useRubberband = false,
                volumeOffsetDb = track.volumeOffsetDb,
                isMono = isMono
            )
            mpv.mpv_set_property_string(handle, "af", fallbackSpec.afValue)
        }
    }

    private fun applyVolumeLocked() {
        val handle = ctx ?: return
        val mpv = lib ?: return
        val effective = appVolume.coerceIn(0, maxAppVolume).toDouble()
        LibMpv.setDoubleProperty(mpv, handle, "volume", effective)
    }

    private fun refreshLyricOverlayLocked(mpv: LibMpvNative, handle: Pointer) {
        if (!showOsdLyricsAndInfo || loadedLrcLines.isEmpty()) return
        val lineText = LyricsParser.findLineAt(loadedLrcLines, positionMs)?.text
        if (lineText == lastRenderedLyric) return
        lastRenderedLyric = lineText
        if (lineText.isNullOrBlank()) {
            LibMpv.command(mpv, handle, "osd-overlay", "1", "none", "")
        } else {
            val ass = "{\\an2\\fs34\\b1\\bord2.5\\shad1\\c&HFFFFFF&\\3c&H1E1B4B&\\pos(640,685)}${escapeAss(lineText)}"
            LibMpv.command(mpv, handle, "osd-overlay", "1", "ass-events", ass, "1280", "720")
        }
    }

    private fun clearOverlaysLocked(mpv: LibMpvNative, handle: Pointer) {
        lastRenderedLyric = null
        lastBannerText = null
        LibMpv.command(mpv, handle, "osd-overlay", "1", "none", "")
        LibMpv.command(mpv, handle, "osd-overlay", "2", "none", "")
    }

    private fun loadSidecarLrcIfPresent(path: String?): List<LyricLine> {
        if (path.isNullOrBlank()) return emptyList()
        val ext = File(path).extension.lowercase()
        return if (ext == "lrc") LyricsParser.parseFile(path) else emptyList()
    }

    private fun computeVocalSwitchSupportedLocked(): Boolean {
        currentTrack ?: return true
        if (audioTrackCount >= 2 || hasSidecarAudio) return true
        if (primaryAudioChannelCount == 1) return false
        return true
    }

    private fun publishStateLocked() {
        val track = currentTrack
        mutableState.value = KtvPlayerState(
            engine = PlayerEngine.LIBMPV,
            playbackState = playbackState,
            isPlaying = playbackState == KtvPlaybackState.READY && !isPaused,
            currentTrack = track,
            positionMs = positionMs,
            durationMs = durationMs,
            vocalMode = vocalMode,
            keySemitones = keySemitones,
            appVolume = appVolume,
            maxAppVolume = maxAppVolume,
            systemVolume = cachedSystemVolume,
            systemVolumeMax = 100,
            playbackMode = playbackMode,
            channelMode = channelMode,
            vocalSwitchSupported = computeVocalSwitchSupportedLocked(),
            audioTrackCount = audioTrackCount,
            hasSidecarAudio = hasSidecarAudio,
            hasLyrics = !track?.lyricsPath.isNullOrBlank() || hasTextSubtitles,
            audioDevice = audioDevice,
            nativeAvailable = ctx != null,
            errorMessage = lastError
        )
    }

    private fun escapeAss(text: String): String =
        text.replace("\\", "\\\\")
            .replace("{", "\\{")
            .replace("}", "\\}")
            .replace("\r\n", "\\N")
            .replace("\n", "\\N")

    companion object {
        private val logger = Logger.getLogger(MpvKtvPlayer::class.java.name)

        internal fun safeSecondsToMillis(sec: Double): Long =
            if (sec.isFinite() && sec >= 0.0) (sec * 1000.0).roundToLong() else 0L
    }
}
