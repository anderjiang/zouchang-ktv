package com.winktv.services.songmgr

import com.winktv.data.songmgr.SongMgrSongRepository
import com.winktv.data.storage.AppPaths
import com.winktv.domain.songmgr.model.ManagedSong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

enum class ReplayGainStatus(val displayLabel: String) {
    ANALYZED("分析完成"),
    SKIPPED_EXISTING("略過（已有補償）"),
    MISSING_FILE("檔案遺失"),
    TOOL_UNAVAILABLE("未找到 FFmpeg"),
    FAILED("分析失敗")
}

data class ReplayGainProbeResult(
    val filePath: String,
    val status: ReplayGainStatus,
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    val suggestedVolumeOffset: Int? = null,
    val detail: String = ""
)

data class ReplayGainItemResult(
    val songId: String,
    val songCode: String?,
    val title: String,
    val singerDisplay: String,
    val filePath: String,
    val oldVolumeOffset: Int,
    val trackGainDb: Double?,
    val trackPeak: Double?,
    val suggestedVolumeOffset: Int?,
    val status: ReplayGainStatus,
    val detail: String
)

data class ReplayGainScanProgress(
    val processed: Int,
    val total: Int,
    val analyzedCount: Int,
    val failedCount: Int,
    val currentTitle: String
)

data class ReplayGainBatchReport(
    val totalProcessed: Int,
    val analyzedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val cancelled: Boolean,
    val ffmpegAvailable: Boolean,
    val items: List<ReplayGainItemResult>
) {
    fun applicableUpdates(): Map<String, Int> {
        val map = LinkedHashMap<String, Int>()
        for (item in items) {
            if (item.status == ReplayGainStatus.ANALYZED && item.suggestedVolumeOffset != null) {
                map[item.songId] = item.suggestedVolumeOffset
            }
        }
        return map
    }
}

/**
 * 參考 CrazyKTV_SongMgr 之 FFmpeg ReplayGain 自動音量平衡服務：
 * 透過 `ffmpeg -af replaygain` 偵測每首歌曲的 `track_gain (dB)`，換算為 `volumeOffset (-20..+20)` 供 Dry Run 預覽與套用。
 */
class ReplayGainVolumeService(
    private val runner: ProcessCommandRunner = SystemProcessCommandRunner
) {
    fun resolveFfmpegExecutable(
        configuredFfmpegPath: String = "",
        configuredFfprobePath: String = ""
    ): File? {
        val clean = configuredFfmpegPath.trim()
        if (clean.isNotEmpty() && !clean.startsWith("\\\\") && !clean.startsWith("//")) {
            findFfmpegInPath(File(clean))?.let { return it }
        }

        val probeClean = configuredFfprobePath.trim()
        if (probeClean.isNotEmpty() && !probeClean.startsWith("\\\\") && !probeClean.startsWith("//")) {
            val probeFile = File(probeClean)
            val probeDir = if (probeFile.isDirectory) probeFile else probeFile.parentFile
            if (probeDir != null && probeDir.isDirectory) {
                findFfmpegInPath(probeDir)?.let { return it }
            }
        }

        for (dir in AppPaths.nativeLibDirCandidates()) {
            findFfmpegInPath(dir)?.let { return it }
        }

        val pathEnv = System.getenv("PATH").orEmpty()
        for (entry in pathEnv.split(File.pathSeparatorChar)) {
            val dir = File(entry.trim())
            if (dir.isDirectory) {
                findFfmpegInPath(dir)?.let { return it }
            }
        }
        return null
    }

    fun probeReplayGain(
        file: File,
        ffmpegExecutable: File?,
        cancelFlag: AtomicBoolean? = null
    ): ReplayGainProbeResult {
        if (!file.isFile || !file.canRead()) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.MISSING_FILE,
                detail = "檔案不存在或無法讀取"
            )
        }
        if (ffmpegExecutable == null) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.TOOL_UNAVAILABLE,
                detail = "未找到 ffmpeg.exe，無法分析 ReplayGain 音量"
            )
        }
        if (cancelFlag?.get() == true) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "ffmpeg 分析已中斷"
            )
        }

        val cmd = listOf(
            ffmpegExecutable.absolutePath,
            "-nostdin",
            "-hide_banner",
            "-nostats",
            "-i", file.absolutePath,
            "-af", "replaygain",
            "-vn", "-sn", "-dn",
            "-f", "null",
            nullOutputSink()
        )

        val exec = try {
            runner.run(cmd, ANALYZE_TIMEOUT_SECONDS) { cancelFlag?.get() == true }
        } catch (ex: Exception) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "執行 ffmpeg 失敗：${ex.message}"
            )
        }

        if (exec.cancelled) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "ffmpeg 分析已中斷"
            )
        }
        if (exec.timedOut) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "ffmpeg 分析超時（>${ANALYZE_TIMEOUT_SECONDS} 秒）"
            )
        }

        val combined = "${exec.stderr}\n${exec.stdout}"
        val gainMatch = TRACK_GAIN_REGEX.find(combined)
        val gainDb = gainMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val peak = TRACK_PEAK_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

        if (exec.exitCode != 0 && gainDb == null) {
            val err = exec.stderr.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
                ?: "結束碼 ${exec.exitCode}"
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "ffmpeg 無法分析音訊：$err"
            )
        }

        if (gainDb == null) {
            return ReplayGainProbeResult(
                filePath = file.absolutePath,
                status = ReplayGainStatus.FAILED,
                detail = "未輸出 track_gain 資訊（可能無音訊軌）"
            )
        }

        val roundedGain = (gainDb * 100.0).roundToInt() / 100.0
        val offset = gainDbToVolumeOffset(gainDb)
        return ReplayGainProbeResult(
            filePath = file.absolutePath,
            status = ReplayGainStatus.ANALYZED,
            trackGainDb = roundedGain,
            trackPeak = peak,
            suggestedVolumeOffset = offset,
            detail = String.format(Locale.ROOT, "track_gain = %+.2f dB → 建議補償 %+d", roundedGain, offset)
        )
    }

    suspend fun analyzeSongs(
        songs: List<ManagedSong>,
        ffmpegPath: String = "",
        ffprobePath: String = "",
        skipNonZeroOffset: Boolean = false,
        cancelFlag: AtomicBoolean? = null,
        onProgress: (ReplayGainScanProgress) -> Unit = {}
    ): ReplayGainBatchReport = withContext(Dispatchers.IO) {
        val ffmpegExe = resolveFfmpegExecutable(ffmpegPath, ffprobePath)
        val results = ArrayList<ReplayGainItemResult>(songs.size)
        var processed = 0
        var analyzed = 0
        var skipped = 0
        var failed = 0
        var cancelled = false

        for (song in songs) {
            if (!currentCoroutineContext().isActive || cancelFlag?.get() == true) {
                cancelled = true
                break
            }

            val itemResult = if (skipNonZeroOffset && song.volumeOffset != 0) {
                skipped++
                ReplayGainItemResult(
                    songId = song.id,
                    songCode = song.songCode,
                    title = song.title,
                    singerDisplay = song.singerDisplay,
                    filePath = song.filePath,
                    oldVolumeOffset = song.volumeOffset,
                    trackGainDb = null,
                    trackPeak = null,
                    suggestedVolumeOffset = null,
                    status = ReplayGainStatus.SKIPPED_EXISTING,
                    detail = "已設定音量補償（${song.volumeOffset}），依選項略過"
                )
            } else {
                val probe = probeReplayGain(File(song.filePath), ffmpegExe, cancelFlag)
                if (cancelFlag?.get() == true || !currentCoroutineContext().isActive) {
                    cancelled = true
                    break
                }
                when (probe.status) {
                    ReplayGainStatus.ANALYZED -> analyzed++
                    ReplayGainStatus.SKIPPED_EXISTING -> skipped++
                    ReplayGainStatus.MISSING_FILE,
                    ReplayGainStatus.TOOL_UNAVAILABLE,
                    ReplayGainStatus.FAILED -> failed++
                }
                ReplayGainItemResult(
                    songId = song.id,
                    songCode = song.songCode,
                    title = song.title,
                    singerDisplay = song.singerDisplay,
                    filePath = song.filePath,
                    oldVolumeOffset = song.volumeOffset,
                    trackGainDb = probe.trackGainDb,
                    trackPeak = probe.trackPeak,
                    suggestedVolumeOffset = probe.suggestedVolumeOffset,
                    status = probe.status,
                    detail = probe.detail
                )
            }

            results.add(itemResult)
            processed++
            onProgress(
                ReplayGainScanProgress(
                    processed = processed,
                    total = songs.size,
                    analyzedCount = analyzed,
                    failedCount = failed,
                    currentTitle = song.title
                )
            )
        }

        ReplayGainBatchReport(
            totalProcessed = processed,
            analyzedCount = analyzed,
            skippedCount = skipped,
            failedCount = failed,
            cancelled = cancelled,
            ffmpegAvailable = ffmpegExe != null,
            items = results
        )
    }

    private fun findFfmpegInPath(candidate: File): File? {
        if (candidate.isFile) return candidate.takeIf { FFMPEG_BIN_REGEX.matches(it.name) }
        if (candidate.isDirectory) {
            File(candidate, "ffmpeg.exe").takeIf { it.isFile }?.let { return it }
            File(candidate, "ffmpeg").takeIf { it.isFile }?.let { return it }
        }
        return null
    }

    private fun nullOutputSink(): String {
        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        return if (os.contains("win")) "NUL" else "/dev/null"
    }

    companion object {
        private const val ANALYZE_TIMEOUT_SECONDS = 60L
        private val FFMPEG_BIN_REGEX = Regex("^ffmpeg([._-][a-z0-9_-]+)?(\\.exe)?$", RegexOption.IGNORE_CASE)
        private val TRACK_GAIN_REGEX = Regex("""track_gain\s*=\s*([+-]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
        private val TRACK_PEAK_REGEX = Regex("""track_peak\s*=\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        fun gainDbToVolumeOffset(gainDb: Double): Int =
            gainDb.roundToInt().coerceIn(
                SongMgrSongRepository.MIN_VOLUME_OFFSET,
                SongMgrSongRepository.MAX_VOLUME_OFFSET
            )
    }
}
