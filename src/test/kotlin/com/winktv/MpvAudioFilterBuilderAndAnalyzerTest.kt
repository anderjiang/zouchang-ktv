package com.winktv

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.player.ChannelOutputMode
import com.winktv.domain.player.VocalMode
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import com.winktv.playback.mpv.ChannelAudioAnalyzer
import com.winktv.playback.mpv.MpvAudioFilterBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class MpvAudioFilterBuilderAndAnalyzerTest {
    @Test
    fun selectsLeftOrRightChannelCorrectly() {
        val accLeft = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false
        )
        assertEquals("@ktv_ch:lavfi=[pan=stereo|c0=c0|c1=c0]", accLeft.afValue)

        val origRight = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ORIGINAL,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false
        )
        assertEquals("@ktv_ch:lavfi=[pan=stereo|c0=c1|c1=c1]", origRight.afValue)

        val flipped = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.FLIPPED,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false
        )
        assertEquals("@ktv_ch:lavfi=[pan=stereo|c0=c1|c1=c1]", flipped.afValue)
    }

    @Test
    fun appliesVocalCancelAndPitchShiftTogether() {
        val spec = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.STEREO_VOCAL_CANCEL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 3,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            useRubberband = true
        )
        assertNotNull(spec.channelFilter)
        assertTrue(spec.channelFilter!!.contains("highpass=f=200:p=2,lowpass=f=12000:p=2,pan=mono|c0=c0-c1"))
        assertTrue(spec.channelFilter!!.contains("lowpass=f=200:p=2,pan=mono|c0=0.5*c0+0.5*c1"))
        assertTrue(spec.channelFilter!!.contains("highpass=f=12000:p=2,pan=mono|c0=0.5*c0+0.5*c1"))
        assertTrue(spec.pitchFilter!!.contains("rubberband=pitch=1.189207"))
        assertEquals("${spec.channelFilter},${spec.pitchFilter}", spec.afValue)
    }

    @Test
    fun bypassesChannelFilterWhenMultiTrackOrStereoPassthrough() {
        val multi = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = -2,
            hasMultipleAudioTracks = true,
            hasSidecarAudio = false,
            useRubberband = false
        )
        assertNull(multi.channelFilter)
        assertTrue(multi.pitchFilter!!.contains("aresample=48000,asetrate=48000*"))
        assertTrue(multi.pitchFilter!!.contains("atempo="))

        val stereo = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.STEREO_VOCAL_CANCEL,
            channelMode = ChannelOutputMode.STEREO,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false
        )
        assertEquals("", stereo.afValue)
    }

    @Test
    fun analyzerDetectsRightDominantAndStereoMvAndRejectsMono() {
        val sr = 16_000
        val frames = sr * 2

        val rightVocal = ChannelAudioAnalyzer(sr)
        for (i in 0 until frames) {
            val t = i.toDouble() / sr
            val inst = 0.25 * sin(2.0 * PI * 500.0 * t)
            val voice = 0.55 * sin(2.0 * PI * 1100.0 * t)
            rightVocal.feedFrame(inst, inst + voice)
        }
        assertEquals(ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL, rightVocal.classify())

        val stereoMv = ChannelAudioAnalyzer(sr)
        for (i in 0 until frames) {
            val t = i.toDouble() / sr
            val center = 0.45 * sin(2.0 * PI * 1000.0 * t)
            val side = 0.12 * sin(2.0 * PI * 750.0 * t)
            stereoMv.feedFrame(center + side, center - side)
        }
        assertEquals(ChannelMap.STEREO_VOCAL_CANCEL, stereoMv.classify())

        val fakeMono = ChannelAudioAnalyzer(sr)
        for (i in 0 until frames) {
            val t = i.toDouble() / sr
            val s = 0.4 * sin(2.0 * PI * 1000.0 * t)
            fakeMono.feedFrame(s, s)
        }
        assertNull(fakeMono.classify())
    }

    @Test
    fun appliesVolumeOffsetDbFilterWithLimiterAndClamping() {
        // +25 dB 應夾限至 +20 dB 並附加 alimiter 防削波
        val boost = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 2,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            useRubberband = true,
            volumeOffsetDb = 25
        )
        assertEquals("@ktv_vol:lavfi=[volume=20dB,alimiter=limit=0.98]", boost.volumeFilter)
        assertEquals(
            "${boost.channelFilter},${boost.pitchFilter},${boost.volumeFilter}",
            boost.afValue
        )

        // -6 dB（夾限下界 -20）不需 alimiter
        val cut = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ORIGINAL,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.STEREO,
            keySemitones = 0,
            hasMultipleAudioTracks = true,
            hasSidecarAudio = false,
            volumeOffsetDb = -30
        )
        assertEquals("@ktv_vol:lavfi=[volume=-20dB]", cut.volumeFilter)
        assertEquals("@ktv_vol:lavfi=[volume=-20dB]", cut.afValue)

        // 0 dB 不產生音量濾波
        val zero = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.STEREO,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            volumeOffsetDb = 0
        )
        assertNull(zero.volumeFilter)
        assertEquals("", zero.afValue)
    }

    @Test
    fun resolvesDualAudioTrackAssignmentForTrack1AndTrack2Vocal() {
        val track1Acc = MpvAudioFilterBuilder.resolveAudioTrackAssignment(
            audioTrackIds = listOf(1, 2),
            externalAccompanimentTrackId = null,
            separateAudioUrlPresent = false,
            vocalTrack = VocalTrackSetting.TRACK_1_VOCAL
        )
        assertEquals(2, track1Acc.originalTrackId)
        assertEquals(1, track1Acc.accompanimentTrackId)

        val track2Acc = MpvAudioFilterBuilder.resolveAudioTrackAssignment(
            audioTrackIds = listOf(1, 2),
            externalAccompanimentTrackId = null,
            separateAudioUrlPresent = false,
            vocalTrack = VocalTrackSetting.TRACK_2_VOCAL
        )
        assertEquals(1, track2Acc.originalTrackId)
        assertEquals(2, track2Acc.accompanimentTrackId)

        val sidecar = MpvAudioFilterBuilder.resolveAudioTrackAssignment(
            audioTrackIds = listOf(1, 3),
            externalAccompanimentTrackId = 3,
            separateAudioUrlPresent = false,
            vocalTrack = VocalTrackSetting.UNSPECIFIED
        )
        assertEquals(1, sidecar.originalTrackId)
        assertEquals(3, sidecar.accompanimentTrackId)

        val yt = MpvAudioFilterBuilder.resolveAudioTrackAssignment(
            audioTrackIds = listOf(1, 2),
            externalAccompanimentTrackId = null,
            separateAudioUrlPresent = true,
            vocalTrack = VocalTrackSetting.TRACK_1_VOCAL
        )
        assertEquals(2, yt.originalTrackId)
        assertNull(yt.accompanimentTrackId)
    }

    @Test
    fun vocalCancelResamplesBeforeSplittingAndMonoTracksSkipChannelPanFilter() {
        val cancelPlan = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.STEREO_VOCAL_CANCEL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            isMono = false
        )
        assertNotNull(cancelPlan.channelFilter)
        assertTrue(cancelPlan.channelFilter!!.contains("aresample=48000,asplit=3"))

        val monoCancel = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.STEREO_VOCAL_CANCEL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            isMono = true
        )
        assertNull(monoCancel.channelFilter)
        assertEquals("", monoCancel.afValue)

        val monoSplit = MpvAudioFilterBuilder.build(
            vocalMode = VocalMode.ACCOMPANIMENT,
            channelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL,
            channelMode = ChannelOutputMode.NORMAL,
            keySemitones = 0,
            hasMultipleAudioTracks = false,
            hasSidecarAudio = false,
            isMono = true
        )
        assertNull(monoSplit.channelFilter)
    }
}
