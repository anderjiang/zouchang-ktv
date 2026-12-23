package com.winktv.services.songmgr

import com.winktv.data.storage.AppPaths
import com.winktv.domain.songmgr.model.ManagedSong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/** 外部命令執行結果。 */
data class CommandExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false
)

/** 外部進程執行介面（供單元測試抽換假 FFprobe 輸出）。 */
fun interface ProcessCommandRunner {
    fun run(command: List<String>, timeoutSeconds: Long): CommandExecutionResult

    fun run(
        command: List<String>,
        timeoutSeconds: Long,
        isCancelled: () -> Boolean
    ): CommandExecutionResult = run(command, timeoutSeconds)
}

/** 預設系統命令執行器：同步排空 stdout/stderr 避免 Windows Pipe 死鎖，並支援超時與取消強殺。 */
object SystemProcessCommandRunner : ProcessCommandRunner {
    private const val MAX_CAPTURED_OUTPUT_BYTES = 1024 * 1024

    override fun run(command: List<String>, timeoutSeconds: Long): CommandExecutionResult =
        run(command, timeoutSeconds) { false }

    override fun run(
        command: List<String>,
        timeoutSeconds: Long,
        isCancelled: () -> Boolean
    ): CommandExecutionResult {
        val process = ProcessBuilder(command).start()
        runCatching { process.outputStream.close() }

        var stdoutText = ""
        var stderrText = ""
        val outThread = Thread {
            stdoutText = readBoundedUtf8(process.inputStream)
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            stderrText = readBoundedUtf8(process.errorStream)
        }.apply { isDaemon = true; start() }

        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds.coerceAtLeast(1L))
        var timedOut = false
        var cancelled = false
        while (true) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs <= 0L) {
                if (!process.waitFor(0L, TimeUnit.MILLISECONDS)) {
                    timedOut = true
                }
                break
            }
            if (process.waitFor(minOf(100L, remainingMs), TimeUnit.MILLISECONDS)) {
                break
            }
        }

        if (cancelled || timedOut) {
            runCatching {
                process.descendants().forEach { descendant ->
                    runCatching { descendant.destroyForcibly() }
                }
            }
            process.destroyForcibly()
            runCatching { process.waitFor(1000L, TimeUnit.MILLISECONDS) }
            runCatching { outThread.join(500) }
            runCatching { errThread.join(500) }
            return CommandExecutionResult(-1, stdoutText, stderrText, timedOut = timedOut, cancelled = cancelled)
        }
        runCatching { outThread.join(1000) }
        runCatching { errThread.join(1000) }
        return CommandExecutionResult(process.exitValue(), stdoutText, stderrText, timedOut = false, cancelled = false)
    }

    private fun readBoundedUtf8(stream: InputStream): String = runCatching {
        stream.use { input ->
            val captured = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                val remaining = MAX_CAPTURED_OUTPUT_BYTES - captured.size()
                if (remaining > 0) {
                    captured.write(buffer, 0, minOf(read, remaining))
                }
            }
            captured.toString(StandardCharsets.UTF_8)
        }
    }.getOrDefault("")
}

data class AudioStreamInfo(
    val index: Int,
    val codecName: String,
    val channels: Int,
    val language: String? = null,
    val title: String? = null
)

enum class MediaHealthStatus(val displayLabel: String) {
    OK("正常"),
    MISSING_FILE("幽靈紀錄（檔案遺失）"),
    ZERO_BYTES("空檔案（0 Bytes）"),
    CORRUPTED_OR_UNREADABLE("毀損或無法解碼"),
    NO_AUDIO_STREAM("缺少音訊軌"),
    PROBE_TOOL_UNAVAILABLE("未找到 FFprobe（僅檢查檔案存在）");

    val isIssue: Boolean
        get() = this != OK && this != PROBE_TOOL_UNAVAILABLE
}

data class MediaProbeResult(
    val filePath: String,
    val status: MediaHealthStatus,
    val durationMs: Long? = null,
    val videoCodec: String? = null,
    val audioStreams: List<AudioStreamInfo> = emptyList(),
    val errorDetail: String? = null
)

data class IntegrityIssueItem(
    val songId: String,
    val songCode: String?,
    val title: String,
    val singerDisplay: String,
    val filePath: String,
    val status: MediaHealthStatus,
    val detail: String
)

data class IntegrityScanProgress(
    val processed: Int,
    val total: Int,
    val okCount: Int,
    val issueCount: Int,
    val currentTitle: String
)

data class IntegrityScanReport(
    val totalScanned: Int,
    val okCount: Int,
    val missingFileCount: Int,
    val corruptedCount: Int,
    val cancelled: Boolean,
    val ffprobeAvailable: Boolean,
    val issues: List<IntegrityIssueItem>,
    val updatedDurationsCount: Int,
    val scannedAt: Long = System.currentTimeMillis()
) {
    fun exportIssuesToCsv(outputFile: File) {
        outputFile.parentFile?.mkdirs()
        val content = buildString {
            append('\uFEFF')
            appendLine("歌曲ID,歌曲編號,歌名,歌手,異常狀態,異常說明,檔案路徑")
            for (item in issues) {
                append(csvCell(item.songId)).append(',')
                append(csvCell(item.songCode.orEmpty())).append(',')
                append(csvCell(item.title)).append(',')
                append(csvCell(item.singerDisplay)).append(',')
                append(csvCell(item.status.displayLabel)).append(',')
                append(csvCell(item.detail)).append(',')
                appendLine(csvCell(item.filePath))
            }
        }
        CsvExportSupport.writeTextAtomically(outputFile, content)
    }

    fun exportIssuesToJson(outputFile: File) {
        val root = JSONObject().apply {
            put("scannedAt", scannedAt)
            put("totalScanned", totalScanned)
            put("okCount", okCount)
            put("missingFileCount", missingFileCount)
            put("corruptedCount", corruptedCount)
            put("cancelled", cancelled)
            put("ffprobeAvailable", ffprobeAvailable)
            put("updatedDurationsCount", updatedDurationsCount)
            val arr = JSONArray()
            for (item in issues) {
                arr.put(
                    JSONObject().apply {
                        put("songId", item.songId)
                        put("songCode", item.songCode ?: JSONObject.NULL)
                        put("title", item.title)
                        put("singer", item.singerDisplay)
                        put("status", item.status.name)
                        put("statusLabel", item.status.displayLabel)
                        put("detail", item.detail)
                        put("filePath", item.filePath)
                    }
                )
            }
            put("issues", arr)
        }
        CsvExportSupport.writeTextAtomically(outputFile, root.toString(2))
    }

    private fun csvCell(raw: String): String = CsvExportSupport.formatCsvCell(raw)
}

/**
 * Phase 3 — FFmpeg / FFprobe 歌庫媒體完整性檢查服務：
 * 偵測檔案遺失幽靈紀錄、0 Bytes 空檔、無法解碼或缺少音訊軌的異常檔案，並擷取時長與音軌資訊。
 */
class MediaIntegrityService(
    private val runner: ProcessCommandRunner = SystemProcessCommandRunner
) {
    fun resolveFfprobeExecutable(configuredPath: String = ""): File? {
        val clean = configuredPath.trim()
        if (clean.isNotEmpty() && !clean.startsWith("\\\\") && !clean.startsWith("//")) {
            val f = File(clean)
            if (f.isFile && FFPROBE_BIN_REGEX.matches(f.name)) return f
            if (f.isDirectory) {
                File(f, "ffprobe.exe").takeIf { it.isFile }?.let { return it }
                File(f, "ffprobe").takeIf { it.isFile }?.let { return it }
            }
        }

        for (dir in AppPaths.nativeLibDirCandidates()) {
            File(dir, "ffprobe.exe").takeIf { it.isFile }?.let { return it }
            File(dir, "ffprobe").takeIf { it.isFile }?.let { return it }
        }

        val pathEnv = System.getenv("PATH").orEmpty()
        for (entry in pathEnv.split(File.pathSeparatorChar)) {
            val dir = File(entry.trim())
            if (!dir.isDirectory) continue
            File(dir, "ffprobe.exe").takeIf { it.isFile }?.let { return it }
            File(dir, "ffprobe").takeIf { it.isFile }?.let { return it }
        }
        return null
    }

    fun probeFile(
        file: File,
        ffprobeExecutable: File?,
        cancelFlag: AtomicBoolean? = null
    ): MediaProbeResult {
        if (!file.isFile || !file.canRead()) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.MISSING_FILE,
                errorDetail = "檔案不存在或無法讀取（幽靈紀錄）"
            )
        }
        if (file.length() <= 0L) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.ZERO_BYTES,
                errorDetail = "檔案大小為 0 Bytes"
            )
        }
        if (ffprobeExecutable == null) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.PROBE_TOOL_UNAVAILABLE,
                errorDetail = "未找到 ffprobe.exe，僅驗證實體檔案存在"
            )
        }
        if (cancelFlag?.get() == true) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "ffprobe 掃描已中斷"
            )
        }

        val cmd = listOf(
            ffprobeExecutable.absolutePath,
            "-v", "error",
            "-show_format",
            "-show_streams",
            "-print_format", "json",
            file.absolutePath
        )

        val exec = try {
            runner.run(cmd, PROBE_TIMEOUT_SECONDS) { cancelFlag?.get() == true }
        } catch (ex: Exception) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "呼叫 ffprobe 失敗：${ex.message}"
            )
        }

        if (exec.cancelled) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "ffprobe 掃描已中斷"
            )
        }
        if (exec.timedOut) {
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "ffprobe 解析超時（>${PROBE_TIMEOUT_SECONDS} 秒）"
            )
        }
        if (exec.exitCode != 0 || exec.stdout.isBlank()) {
            val err = exec.stderr.trim().ifEmpty { "結束碼 ${exec.exitCode}" }
            return MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "無法解碼：$err"
            )
        }

        return try {
            val json = JSONObject(exec.stdout)
            val formatObj = json.optJSONObject("format")
            val durationSec = formatObj?.optString("duration", "")?.toDoubleOrNull()
            val durationMs = durationSec?.takeIf { it > 0.0 }?.let { (it * 1000.0).roundToLong() }

            val streamsArr = json.optJSONArray("streams")
            if (streamsArr == null || streamsArr.length() == 0) {
                return MediaProbeResult(
                    filePath = file.absolutePath,
                    status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                    errorDetail = "檔案未包含任何有效視訊或音訊串流"
                )
            }

            var videoCodec: String? = null
            val audioStreams = ArrayList<AudioStreamInfo>()
            for (i in 0 until streamsArr.length()) {
                val st = streamsArr.optJSONObject(i) ?: continue
                when (st.optString("codec_type", "")) {
                    "video" -> if (videoCodec == null) {
                        videoCodec = st.optString("codec_name", "").ifBlank { null }
                    }
                    "audio" -> {
                        val tags = st.optJSONObject("tags")
                        audioStreams.add(
                            AudioStreamInfo(
                                index = st.optInt("index", i),
                                codecName = st.optString("codec_name", "unknown"),
                                channels = st.optInt("channels", 0),
                                language = tags?.optString("language", "")?.ifBlank { null },
                                title = tags?.optString("title", "")?.ifBlank { null }
                            )
                        )
                    }
                }
            }

            if (audioStreams.isEmpty()) {
                return MediaProbeResult(
                    filePath = file.absolutePath,
                    status = MediaHealthStatus.NO_AUDIO_STREAM,
                    durationMs = durationMs,
                    videoCodec = videoCodec,
                    errorDetail = "檔案缺少音訊軌（無法伴唱）"
                )
            }

            MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.OK,
                durationMs = durationMs,
                videoCodec = videoCodec,
                audioStreams = audioStreams
            )
        } catch (ex: Exception) {
            MediaProbeResult(
                filePath = file.absolutePath,
                status = MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                errorDetail = "解析 ffprobe 輸出 JSON 失敗：${ex.message}"
            )
        }
    }

    suspend fun scanLibrary(
        songs: List<ManagedSong>,
        ffprobePath: String = "",
        onDurationDetected: (suspend (songId: String, durationMs: Long) -> Unit)? = null,
        cancelFlag: AtomicBoolean? = null,
        onProgress: (IntegrityScanProgress) -> Unit = {}
    ): IntegrityScanReport = withContext(Dispatchers.IO) {
        val ffprobeExe = resolveFfprobeExecutable(ffprobePath)
        val issues = ArrayList<IntegrityIssueItem>()
        var processed = 0
        var okCount = 0
        var missingCount = 0
        var corruptedCount = 0
        var updatedDurations = 0
        var cancelled = false

        for (song in songs) {
            if (!currentCoroutineContext().isActive || cancelFlag?.get() == true) {
                cancelled = true
                break
            }

            val probe = probeFile(File(song.filePath), ffprobeExe, cancelFlag)
            if (cancelFlag?.get() == true || !currentCoroutineContext().isActive) {
                cancelled = true
                break
            }
            processed++

            when (probe.status) {
                MediaHealthStatus.OK, MediaHealthStatus.PROBE_TOOL_UNAVAILABLE -> {
                    okCount++
                    if (probe.durationMs != null && song.durationMs == null && onDurationDetected != null) {
                        runCatching {
                            onDurationDetected(song.id, probe.durationMs)
                            updatedDurations++
                        }
                    }
                }
                MediaHealthStatus.MISSING_FILE -> {
                    missingCount++
                    issues.add(
                        IntegrityIssueItem(
                            songId = song.id,
                            songCode = song.songCode,
                            title = song.title,
                            singerDisplay = song.singerDisplay,
                            filePath = song.filePath,
                            status = probe.status,
                            detail = probe.errorDetail ?: probe.status.displayLabel
                        )
                    )
                }
                MediaHealthStatus.ZERO_BYTES,
                MediaHealthStatus.CORRUPTED_OR_UNREADABLE,
                MediaHealthStatus.NO_AUDIO_STREAM -> {
                    corruptedCount++
                    issues.add(
                        IntegrityIssueItem(
                            songId = song.id,
                            songCode = song.songCode,
                            title = song.title,
                            singerDisplay = song.singerDisplay,
                            filePath = song.filePath,
                            status = probe.status,
                            detail = probe.errorDetail ?: probe.status.displayLabel
                        )
                    )
                }
            }

            onProgress(
                IntegrityScanProgress(
                    processed = processed,
                    total = songs.size,
                    okCount = okCount,
                    issueCount = issues.size,
                    currentTitle = song.title
                )
            )
        }

        IntegrityScanReport(
            totalScanned = processed,
            okCount = okCount,
            missingFileCount = missingCount,
            corruptedCount = corruptedCount,
            cancelled = cancelled,
            ffprobeAvailable = ffprobeExe != null,
            issues = issues,
            updatedDurationsCount = updatedDurations
        )
    }

    companion object {
        private const val PROBE_TIMEOUT_SECONDS = 15L
        private val FFPROBE_BIN_REGEX = Regex("^ffprobe([._-][a-z0-9_-]+)?(\\.exe)?$", RegexOption.IGNORE_CASE)
    }
}
