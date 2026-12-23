package com.winktv.domain.player

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import kotlinx.coroutines.flow.StateFlow

enum class VocalMode { ACCOMPANIMENT, ORIGINAL }
enum class PlayerEngine { LIBMPV }
enum class KtvPlaybackState { IDLE, BUFFERING, READY, ENDED, ERROR }
enum class PlaybackMode { SEQUENCE, LOOP_SINGLE }
enum class ChannelOutputMode { NORMAL, FLIPPED, STEREO, VOCAL_CANCEL }

data class AudioDeviceOption(
    val name: String,
    val description: String
)

data class KtvTrack(
    val id: String,
    val sourceUri: String,
    val title: String,
    val channelMap: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
    val accompanimentPath: String? = null,
    val separateAudioUrl: String? = null,
    val lyricsPath: String? = null,
    val artists: List<String> = emptyList(),
    val language: String? = null,
    val category: String? = null,
    val wordCount: Int = 0,
    val isPublicPlayback: Boolean = false,
    val isYouTube: Boolean = false,
    val vocalTrack: VocalTrackSetting = VocalTrackSetting.UNSPECIFIED,
    val volumeOffsetDb: Int = 0,
    val initialKeySemitones: Int? = null,
    val preferredKeySemitones: Int? = null
)

data class KtvPlayerState(
    val engine: PlayerEngine = PlayerEngine.LIBMPV,
    val playbackState: KtvPlaybackState = KtvPlaybackState.IDLE,
    val isPlaying: Boolean = false,
    val currentTrack: KtvTrack? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val vocalMode: VocalMode = VocalMode.ACCOMPANIMENT,
    val keySemitones: Int = 0,
    val appVolume: Int = 100,
    val maxAppVolume: Int = 100,
    val systemVolume: Int = 0,
    val systemVolumeMax: Int = 100,
    val playbackMode: PlaybackMode = PlaybackMode.SEQUENCE,
    val channelMode: ChannelOutputMode = ChannelOutputMode.NORMAL,
    val vocalSwitchSupported: Boolean = true,
    val audioTrackCount: Int = 0,
    val hasSidecarAudio: Boolean = false,
    val hasLyrics: Boolean = false,
    val audioDevice: String = "auto",
    val nativeAvailable: Boolean = true,
    val errorMessage: String? = null
)

/** Windows KTV 播放引擎介面；實作層可替換為 libmpv 或測試假物件。 */
interface KtvPlayer {
    val state: StateFlow<KtvPlayerState>
    fun setPlaylist(tracks: List<KtvTrack>, startIndex: Int = 0, playWhenReady: Boolean = true)
    fun play()
    fun pause()
    fun togglePlayPause()
    fun next()
    fun replay()
    fun seekTo(positionMs: Long)
    fun setPlaybackMode(mode: PlaybackMode)
    fun setVocalMode(mode: VocalMode)
    fun setChannelMode(mode: ChannelOutputMode)
    fun setCurrentTrackChannelMap(channelMap: ChannelMap)
    fun setCurrentTrackPreferredKey(semitones: Int?) {}
    fun selectAudioTrack(trackIndex1Based: Int) {}
    fun setKeySemitones(semitones: Int)
    fun setResetKeyOnTrackChange(enabled: Boolean)
    fun setResetVocalOnTrackChange(enabled: Boolean, defaultMode: VocalMode = VocalMode.ACCOMPANIMENT)
    fun setAppVolume(volume: Int)
    fun setMaxAppVolume(maxVolume: Int)
    fun setSystemVolume(volume: Int)
    fun adjustSystemVolume(delta: Int)
    fun listAudioDevices(): List<AudioDeviceOption>
    fun setAudioDevice(deviceName: String)
    fun setShowOsdLyricsAndInfo(enabled: Boolean)
    fun updateLyricsOverlay(text: String?)
    fun updateSongBanner(text: String?)
    fun attachVideoWindow(hwnd: Long)
    fun detachVideoWindow()
    fun refreshSystemVolume()
    fun release()
}
