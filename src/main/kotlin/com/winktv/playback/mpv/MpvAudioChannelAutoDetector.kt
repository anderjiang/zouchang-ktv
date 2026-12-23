package com.winktv.playback.mpv

import com.winktv.domain.parser.ChannelMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 純 Kotlin 人聲頻段聲道分類器（300 Hz ～ 3.4 kHz）：
 * 透過比較左右聲道在人聲主頻段的能量對稱性、單邊主導比例、相位相關性與 Side 能量比例，
 * 自動區分「傳統左右分離 KTV（左伴右原 / 左原右伴）」與「一般立體聲 MV（切伴唱時消人聲）」。
 */
internal class ChannelAudioAnalyzer(private val sampleRate: Int) {
    private val leftBandpass = VocalBandFilter(sampleRate)
    private val rightBandpass = VocalBandFilter(sampleRate)
    private val windowFrames = (sampleRate * WINDOW_SECONDS).toInt().coerceAtLeast(1)

    private var winEL = 0.0
    private var winER = 0.0
    private var winPLR = 0.0
    private var winEMid = 0.0
    private var winESide = 0.0
    private var winCount = 0

    private var activeWindows = 0
    private var totalEL = 0.0
    private var totalER = 0.0
    private var totalEMid = 0.0
    private var totalESide = 0.0
    private var rightStrongCount = 0
    private var leftStrongCount = 0
    private val windowCorrelations = ArrayList<Double>(128)

    fun resetSegment() {
        leftBandpass.reset()
        rightBandpass.reset()
        clearWindow()
    }

    fun feedFrame(leftNormalized: Double, rightNormalized: Double) {
        val l = leftBandpass.process(leftNormalized)
        val r = rightBandpass.process(rightNormalized)
        val mid = 0.5 * (l + r)
        val side = 0.5 * (l - r)

        winEL += l * l
        winER += r * r
        winPLR += l * r
        winEMid += mid * mid
        winESide += side * side
        winCount++

        if (winCount >= windowFrames) {
            flushWindow()
        }
    }

    fun feedPcm16Stereo(buffer: ByteBuffer, channelCount: Int = 2) {
        if (channelCount < 2) return
        val bytesPerFrame = channelCount * 2
        val frames = buffer.remaining() / bytesPerFrame
        if (frames <= 0) return
        val ordered = buffer.order(ByteOrder.LITTLE_ENDIAN)
        val extra = channelCount - 2
        repeat(frames) {
            val l = ordered.short.toDouble() * INV_PCM16_SCALE
            val r = ordered.short.toDouble() * INV_PCM16_SCALE
            repeat(extra) { ordered.short }
            feedFrame(l, r)
        }
    }

    fun classify(fallback: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL): ChannelMap? {
        if (activeWindows < MIN_ACTIVE_WINDOWS) return null

        val sideRatio = totalESide / (totalEMid + totalESide + EPS)
        if (sideRatio < MIN_STEREO_SIDE_RATIO) return null

        val meanDb = 10.0 * log10((totalER + EPS) / (totalEL + EPS))
        val medianCorr = median(windowCorrelations)
        val rightRatio = rightStrongCount.toDouble() / activeWindows
        val leftRatio = leftStrongCount.toDouble() / activeWindows

        val rightDominates = (meanDb >= 2.0 && rightRatio >= 0.30 && rightStrongCount >= leftStrongCount * 3) ||
            (rightRatio >= 0.35 && leftRatio <= 0.08 && meanDb >= 1.2)
        if (rightDominates) return ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL

        val leftDominates = (meanDb <= -2.0 && leftRatio >= 0.30 && leftStrongCount >= rightStrongCount * 3) ||
            (leftRatio >= 0.35 && rightRatio <= 0.08 && meanDb <= -1.2)
        if (leftDominates) return ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL

        if (medianCorr < 0.35) {
            return when {
                meanDb <= -0.6 -> ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL
                meanDb >= 0.6 -> ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
                else -> if (fallback == ChannelMap.STEREO_VOCAL_CANCEL) ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL else fallback
            }
        }

        val oneSideSkewed = (rightRatio >= 0.30 && leftRatio <= 0.08) || (leftRatio >= 0.30 && rightRatio <= 0.08)
        if (medianCorr >= 0.45 && abs(meanDb) <= 1.8 && !oneSideSkewed) {
            return ChannelMap.STEREO_VOCAL_CANCEL
        }

        return null
    }

    private fun flushWindow() {
        val n = winCount.toDouble()
        val eL = winEL / n
        val eR = winER / n
        val eMid = winEMid / n
        val eSide = winESide / n
        val pLR = winPLR / n
        clearWindow()

        if (maxOf(eL, eR) < SILENCE_ENERGY_THRESHOLD) return

        activeWindows++
        totalEL += eL
        totalER += eR
        totalEMid += eMid
        totalESide += eSide

        val db = 10.0 * log10((eR + EPS) / (eL + EPS))
        if (db >= STRONG_IMBALANCE_DB) rightStrongCount++
        else if (db <= -STRONG_IMBALANCE_DB) leftStrongCount++

        val corr = (pLR / (sqrt(eL * eR) + EPS)).coerceIn(-1.0, 1.0)
        windowCorrelations.add(corr)
    }

    private fun clearWindow() {
        winEL = 0.0
        winER = 0.0
        winPLR = 0.0
        winEMid = 0.0
        winESide = 0.0
        winCount = 0
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }

    private class VocalBandFilter(sampleRate: Int) {
        private val fs = sampleRate.toDouble()
        private val hpEnabled = fs > 1_200.0
        private val lpEnabled = fs > 8_000.0

        private val hpB0: Double
        private val hpB1: Double
        private val hpB2: Double
        private val hpA1: Double
        private val hpA2: Double

        private val lpB0: Double
        private val lpB1: Double
        private val lpB2: Double
        private val lpA1: Double
        private val lpA2: Double

        private var hpZ1 = 0.0
        private var hpZ2 = 0.0
        private var lpZ1 = 0.0
        private var lpZ2 = 0.0

        init {
            val q = 1.0 / sqrt(2.0)
            if (hpEnabled) {
                val w0 = 2.0 * PI * 300.0 / fs
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                hpB0 = ((1.0 + cosW0) * 0.5) / a0
                hpB1 = -(1.0 + cosW0) / a0
                hpB2 = ((1.0 + cosW0) * 0.5) / a0
                hpA1 = (-2.0 * cosW0) / a0
                hpA2 = (1.0 - alpha) / a0
            } else {
                hpB0 = 1.0; hpB1 = 0.0; hpB2 = 0.0; hpA1 = 0.0; hpA2 = 0.0
            }
            if (lpEnabled) {
                val w0 = 2.0 * PI * 3_400.0 / fs
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)
                val a0 = 1.0 + alpha
                lpB0 = ((1.0 - cosW0) * 0.5) / a0
                lpB1 = (1.0 - cosW0) / a0
                lpB2 = ((1.0 - cosW0) * 0.5) / a0
                lpA1 = (-2.0 * cosW0) / a0
                lpA2 = (1.0 - alpha) / a0
            } else {
                lpB0 = 1.0; lpB1 = 0.0; lpB2 = 0.0; lpA1 = 0.0; lpA2 = 0.0
            }
        }

        fun reset() {
            hpZ1 = 0.0; hpZ2 = 0.0
            lpZ1 = 0.0; lpZ2 = 0.0
        }

        fun process(input: Double): Double {
            var x = input
            if (hpEnabled) {
                val y = hpB0 * x + hpZ1
                hpZ1 = hpB1 * x - hpA1 * y + hpZ2
                hpZ2 = hpB2 * x - hpA2 * y
                x = y
            }
            if (lpEnabled) {
                val y = lpB0 * x + lpZ1
                lpZ1 = lpB1 * x - lpA1 * y + lpZ2
                lpZ2 = lpB2 * x - lpA2 * y
                x = y
            }
            return x
        }
    }

    companion object {
        private const val WINDOW_SECONDS = 0.10
        private const val MIN_ACTIVE_WINDOWS = 8
        private const val SILENCE_ENERGY_THRESHOLD = 3.2e-5
        private const val MIN_STEREO_SIDE_RATIO = 0.008
        private const val STRONG_IMBALANCE_DB = 2.0
        private const val INV_PCM16_SCALE = 1.0 / 32_768.0
        private const val EPS = 1e-12
    }
}

/**
 * Windows 背景抽樣自動聲道判定器：
 * 利用無頭 libmpv (`vo=null`, `ao=pcm`, 16kHz s16 stereo) 抽取歌曲中段（30% / 52% / 74%）各 2.5 秒 PCM，
 * 送入 ChannelAudioAnalyzer 判定，無須額外攜帶 ffmpeg.exe。
 */
object MpvAudioChannelAutoDetector {
    private const val SAMPLE_RATE = 16_000
    private const val MIN_DURATION_SEC = 10.0
    private const val SHORT_SONG_THRESHOLD_SEC = 30.0
    private const val SEGMENT_SECONDS = 2.5
    private const val MAX_PCM_BYTES_PER_SEGMENT = 300_000

    private val detectMutex = Mutex()

    suspend fun detect(
        filePath: String,
        fallback: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
    ): ChannelMap? = withContext(Dispatchers.IO) {
        val file = File(filePath)
        if (!file.isFile || !file.canRead()) return@withContext null
        val lib = LibMpv.instance() ?: return@withContext null
        val jobContext = coroutineContext
        detectMutex.withLock {
            if (jobContext[Job]?.isActive == false) return@withLock null
            detectBlocking(lib, filePath, fallback) {
                jobContext[Job]?.isActive == false
            }
        }
    }

    private fun detectBlocking(
        lib: LibMpvNative,
        filePath: String,
        fallback: ChannelMap,
        isCancelled: () -> Boolean
    ): ChannelMap? {
        val tmpPcm = Files.createTempFile("winktv-ch-", ".pcm").toFile()
        return try {
            // 先快速探測歌曲總長度與音軌數
            val probeDuration = probeFileDurationAndCheckSingleTrack(lib, filePath, isCancelled) ?: return null
            if (probeDuration < MIN_DURATION_SEC) return null

            val ratios = if (probeDuration < SHORT_SONG_THRESHOLD_SEC) {
                doubleArrayOf(0.25, 0.60)
            } else {
                doubleArrayOf(0.30, 0.52, 0.74)
            }

            val analyzer = ChannelAudioAnalyzer(SAMPLE_RATE)
            for (ratio in ratios) {
                if (isCancelled()) return null
                val startSec = (probeDuration * ratio).coerceIn(0.0, probeDuration - 1.0)
                if (tmpPcm.exists()) tmpPcm.delete()
                val ok = decodePcmSegment(lib, filePath, startSec, SEGMENT_SECONDS, tmpPcm, isCancelled)
                if (ok && tmpPcm.isFile && tmpPcm.length() > 0) {
                    analyzer.resetSegment()
                    val bytes = FileInputStream(tmpPcm).use { it.readNBytes(MAX_PCM_BYTES_PER_SEGMENT) }
                    analyzer.feedPcm16Stereo(ByteBuffer.wrap(bytes, 0, bytes.size), 2)
                }
            }
            if (isCancelled()) null else analyzer.classify(fallback)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { tmpPcm.delete() }
        }
    }

    private fun probeFileDurationAndCheckSingleTrack(
        lib: LibMpvNative,
        filePath: String,
        isCancelled: () -> Boolean
    ): Double? {
        val ctx = lib.mpv_create() ?: return null
        return try {
            lib.mpv_set_option_string(ctx, "vo", "null")
            lib.mpv_set_option_string(ctx, "ao", "null")
            lib.mpv_set_option_string(ctx, "vid", "no")
            lib.mpv_set_option_string(ctx, "ytdl", "no")
            lib.mpv_set_option_string(ctx, "sub-auto", "no")
            lib.mpv_set_option_string(ctx, "demuxer-lavf-o", "fflags=+genpts")
            lib.mpv_set_option_string(ctx, "pause", "yes")
            if (lib.mpv_initialize(ctx) < 0) return null
            if (LibMpv.command(lib, ctx, "loadfile", filePath, "replace") < 0) return null

            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                val ev = lib.mpv_wait_event(ctx, 0.15) ?: continue
                if (ev.event_id == LibMpv.MPV_EVENT_FILE_LOADED) {
                    val trackCount = LibMpv.getLongProperty(lib, ctx, "track-list/count")?.toInt() ?: 0
                    var audioTracks = 0
                    var firstAudioChannels = 0L
                    for (i in 0 until trackCount) {
                        val type = LibMpv.getStringProperty(lib, ctx, "track-list/$i/type")
                        if (type == "audio") {
                            audioTracks++
                            if (firstAudioChannels == 0L) {
                                firstAudioChannels = LibMpv.getLongProperty(lib, ctx, "track-list/$i/demux-channel-count") ?: 2L
                            }
                        }
                    }
                    if (audioTracks != 1 || firstAudioChannels < 2L) return null
                    return LibMpv.getDoubleProperty(lib, ctx, "duration")
                }
                if (ev.event_id == LibMpv.MPV_EVENT_END_FILE || ev.event_id == LibMpv.MPV_EVENT_SHUTDOWN) {
                    return null
                }
            }
            null
        } finally {
            runCatching { lib.mpv_terminate_destroy(ctx) }
        }
    }

    private fun decodePcmSegment(
        lib: LibMpvNative,
        filePath: String,
        startSec: Double,
        lengthSec: Double,
        outFile: File,
        isCancelled: () -> Boolean
    ): Boolean {
        val ctx = lib.mpv_create() ?: return false
        return try {
            lib.mpv_set_option_string(ctx, "vo", "null")
            lib.mpv_set_option_string(ctx, "vid", "no")
            lib.mpv_set_option_string(ctx, "ao", "pcm")
            lib.mpv_set_option_string(ctx, "ao-pcm-waveheader", "no")
            lib.mpv_set_option_string(ctx, "ao-pcm-file", outFile.absolutePath)
            lib.mpv_set_option_string(ctx, "audio-channels", "stereo")
            lib.mpv_set_option_string(ctx, "audio-samplerate", SAMPLE_RATE.toString())
            lib.mpv_set_option_string(ctx, "audio-format", "s16")
            lib.mpv_set_option_string(ctx, "ytdl", "no")
            lib.mpv_set_option_string(ctx, "sub-auto", "no")
            lib.mpv_set_option_string(ctx, "demuxer-lavf-o", "fflags=+genpts")
            lib.mpv_set_option_string(ctx, "start", String.format(Locale.US, "%.2f", startSec))
            lib.mpv_set_option_string(ctx, "length", String.format(Locale.US, "%.2f", lengthSec))
            if (lib.mpv_initialize(ctx) < 0) return false
            if (LibMpv.command(lib, ctx, "loadfile", filePath, "replace") < 0) return false

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                val ev = lib.mpv_wait_event(ctx, 0.15) ?: continue
                if (ev.event_id == LibMpv.MPV_EVENT_END_FILE) {
                    val reason = ev.data?.let { MpvEventEndFile(it).reason }
                    return reason != LibMpv.MPV_END_FILE_REASON_ERROR
                }
                if (ev.event_id == LibMpv.MPV_EVENT_SHUTDOWN) {
                    return false
                }
            }
            false
        } finally {
            runCatching { lib.mpv_terminate_destroy(ctx) }
        }
    }
}
