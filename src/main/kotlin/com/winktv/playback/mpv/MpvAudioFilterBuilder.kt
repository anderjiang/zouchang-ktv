package com.winktv.playback.mpv

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.ChannelOutputMode
import com.winktv.domain.player.VocalMode
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import java.util.Locale
import kotlin.math.pow

/**
 * 純演算法建構 libmpv `af`（音訊濾波鏈）字串：
 * 1. 左右聲道分離（左伴右原 / 左原右伴 / 反轉左右）
 * 2. 帶限中央消人聲（200 Hz 以下保留 0.5*(L+R) 鼓點貝斯 + 200~12kHz L-R 消主唱 + 12kHz 以上保留高頻空氣感）
 * 3. 即時無縫升降調（-6 ~ +6 半音，優先使用 rubberband，不支援時降級為 asetrate+atempo）
 */
object MpvAudioFilterBuilder {
    private const val FILTER_LEFT_MONO = "@ktv_ch:lavfi=[pan=stereo|c0=c0|c1=c0]"
    private const val FILTER_RIGHT_MONO = "@ktv_ch:lavfi=[pan=stereo|c0=c1|c1=c1]"

    // 對應 Android KtvAudioDsp VocalCancelFilter：
    // [a] 200Hz~12kHz 帶通 L - R (消中央人聲)，
    // [b] 200Hz 以下低通 0.5*(L+R) (保留鼓點貝斯)，
    // [c] 12kHz 以上高通 0.5*(L+R) (保留高頻空氣感)，相加後加上限幅器與雙聲道輸出。
    private const val FILTER_VOCAL_CANCEL =
        "@ktv_ch:lavfi=[aresample=48000,asplit=3[a][b][c];" +
            "[a]highpass=f=200:p=2,lowpass=f=12000:p=2,pan=mono|c0=c0-c1[c0];" +
            "[b]lowpass=f=200:p=2,pan=mono|c0=0.5*c0+0.5*c1[c1];" +
            "[c]highpass=f=12000:p=2,pan=mono|c0=0.5*c0+0.5*c1[c2];" +
            "[c0][c1][c2]amix=inputs=3:normalize=0,alimiter=limit=0.95,pan=stereo|c0=c0|c1=c0]"

    data class AudioTrackAssignment(
        val originalTrackId: Int,
        val accompanimentTrackId: Int?
    )

    data class FilterSpec(
        val channelFilter: String?,
        val pitchFilter: String?,
        val volumeFilter: String? = null,
        val afValue: String
    )

    fun resolveAudioTrackAssignment(
        audioTrackIds: List<Int>,
        externalAccompanimentTrackId: Int?,
        separateAudioUrlPresent: Boolean,
        vocalTrack: VocalTrackSetting
    ): AudioTrackAssignment {
        if (separateAudioUrlPresent) {
            return AudioTrackAssignment(
                originalTrackId = audioTrackIds.lastOrNull() ?: 1,
                accompanimentTrackId = null
            )
        }
        if (externalAccompanimentTrackId != null) {
            val origId = audioTrackIds.firstOrNull { it != externalAccompanimentTrackId }
                ?: (audioTrackIds.firstOrNull() ?: 1)
            return AudioTrackAssignment(
                originalTrackId = origId,
                accompanimentTrackId = externalAccompanimentTrackId
            )
        }
        if (audioTrackIds.size >= 2) {
            return if (vocalTrack == VocalTrackSetting.TRACK_1_VOCAL) {
                AudioTrackAssignment(
                    originalTrackId = audioTrackIds[1],
                    accompanimentTrackId = audioTrackIds[0]
                )
            } else {
                AudioTrackAssignment(
                    originalTrackId = audioTrackIds[0],
                    accompanimentTrackId = audioTrackIds[1]
                )
            }
        }
        return AudioTrackAssignment(
            originalTrackId = audioTrackIds.firstOrNull() ?: 1,
            accompanimentTrackId = null
        )
    }

    fun build(
        vocalMode: VocalMode,
        channelMap: ChannelMap,
        channelMode: ChannelOutputMode,
        keySemitones: Int,
        hasMultipleAudioTracks: Boolean,
        hasSidecarAudio: Boolean,
        useRubberband: Boolean = true,
        volumeOffsetDb: Int = 0,
        isMono: Boolean = false
    ): FilterSpec {
        val channelFilter = resolveChannelFilter(
            vocalMode = vocalMode,
            channelMap = channelMap,
            channelMode = channelMode,
            hasMultipleAudioTracks = hasMultipleAudioTracks,
            hasSidecarAudio = hasSidecarAudio,
            isMono = isMono
        )
        val clampedPitch = keySemitones.coerceIn(-6, 6)
        val pitchFilter = if (clampedPitch != 0) {
            buildPitchFilter(clampedPitch, useRubberband)
        } else {
            null
        }
        val volumeFilter = buildVolumeFilter(volumeOffsetDb)
        val combined = listOfNotNull(channelFilter, pitchFilter, volumeFilter).joinToString(",")
        return FilterSpec(
            channelFilter = channelFilter,
            pitchFilter = pitchFilter,
            volumeFilter = volumeFilter,
            afValue = combined
        )
    }

    fun buildVolumeFilter(volumeOffsetDb: Int): String? {
        val clamped = volumeOffsetDb.coerceIn(-20, 20)
        if (clamped == 0) return null
        return if (clamped > 0) {
            "@ktv_vol:lavfi=[volume=${clamped}dB,alimiter=limit=0.98]"
        } else {
            "@ktv_vol:lavfi=[volume=${clamped}dB]"
        }
    }

    fun resolveChannelFilter(
        vocalMode: VocalMode,
        channelMap: ChannelMap,
        channelMode: ChannelOutputMode,
        hasMultipleAudioTracks: Boolean,
        hasSidecarAudio: Boolean,
        isMono: Boolean = false
    ): String? {
        if (isMono && !hasMultipleAudioTracks && !hasSidecarAudio) {
            return null
        }
        if ((hasMultipleAudioTracks || hasSidecarAudio) && channelMode == ChannelOutputMode.NORMAL) {
            // 多音軌／外掛伴奏歌曲於正常模式下直接切換 aid 音軌，不覆寫聲道濾波。
            return null
        }

        return when (channelMode) {
            ChannelOutputMode.STEREO -> null
            ChannelOutputMode.VOCAL_CANCEL -> FILTER_VOCAL_CANCEL
            ChannelOutputMode.NORMAL -> {
                if (channelMap == ChannelMap.STEREO_VOCAL_CANCEL) {
                    if (vocalMode == VocalMode.ACCOMPANIMENT) FILTER_VOCAL_CANCEL else null
                } else {
                    pickSideFilter(vocalMode = vocalMode, channelMap = channelMap, flipped = false)
                }
            }
            ChannelOutputMode.FLIPPED -> {
                pickSideFilter(vocalMode = vocalMode, channelMap = channelMap, flipped = true)
            }
        }
    }

    private fun pickSideFilter(
        vocalMode: VocalMode,
        channelMap: ChannelMap,
        flipped: Boolean
    ): String {
        val originalOnLeft = channelMap == ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
        var wantLeft = if (vocalMode == VocalMode.ORIGINAL) originalOnLeft else !originalOnLeft
        if (flipped) wantLeft = !wantLeft
        return if (wantLeft) FILTER_LEFT_MONO else FILTER_RIGHT_MONO
    }

    fun buildPitchFilter(semitones: Int, useRubberband: Boolean = true): String {
        val clamped = semitones.coerceIn(-6, 6)
        val scale = 2.0.pow(clamped / 12.0)
        val scaleStr = String.format(Locale.US, "%.6f", scale)
        return if (useRubberband) {
            "@ktv_pitch:lavfi=[rubberband=pitch=$scaleStr]"
        } else {
            val invScaleStr = String.format(Locale.US, "%.6f", 1.0 / scale)
            "@ktv_pitch:lavfi=[aresample=48000,asetrate=48000*$scaleStr,aresample=48000,atempo=$invScaleStr]"
        }
    }
}
