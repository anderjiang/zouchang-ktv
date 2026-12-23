package com.winktv.domain.scan

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class LyricLine(val startMs: Long, val text: String, val endMs: Long? = null)

/** 安全解析側掛 `.lrc` / `.srt` / `.ass` 歌詞檔；檔案不存在、過大或格式異常時降級為空列表。 */
object LyricsParser {
    private const val MAX_LYRICS_BYTES = 2 * 1024 * 1024L
    private val LRC_TIME_REGEX = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val LRC_OFFSET_REGEX = Regex("\\[offset\\s*:\\s*([+-]?\\d+)\\]", RegexOption.IGNORE_CASE)
    private val SRT_TIME_REGEX = Regex("(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})")
    private val ASS_TIME_REGEX = Regex("^(\\d+):(\\d{2}):(\\d{2})[.:](\\d{2})$")

    fun parseFile(path: String?): List<LyricLine> {
        if (path.isNullOrBlank()) return emptyList()
        return try {
            val file = File(path)
            if (!file.isFile || !file.canRead() || file.length() > MAX_LYRICS_BYTES) return emptyList()
            val content = decodeText(file.readBytes())
            when (file.extension.lowercase()) {
                "srt" -> parseSrt(content)
                "ass", "ssa" -> parseAss(content)
                else -> parseLrc(content)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        for (charsetName in listOf("UTF-8", "MS950", "Big5", "GBK")) {
            val charset = try { Charset.forName(charsetName) } catch (_: Exception) { continue }
            try {
                val decoder = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                return decoder.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: Exception) {
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun parseLrc(content: String): List<LyricLine> {
        val result = ArrayList<LyricLine>()
        var offsetMs = 0L
        content.lineSequence().forEach { rawLine ->
            LRC_OFFSET_REGEX.find(rawLine)?.let { offsetMatch ->
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: offsetMs
            }
            val matches = LRC_TIME_REGEX.findAll(rawLine).toList()
            if (matches.isEmpty()) return@forEach
            val text = rawLine.replace(LRC_TIME_REGEX, "").trim()
            for (match in matches) {
                val min = match.groupValues[1].toLongOrNull() ?: continue
                val sec = match.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = match.groupValues[3]
                val ms = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val shiftedMs = (min * 60_000L + sec * 1_000L + ms - offsetMs).coerceAtLeast(0L)
                result.add(LyricLine(shiftedMs, text))
            }
        }
        return result.sortedBy { it.startMs }
    }

    fun parseSrt(content: String): List<LyricLine> {
        val result = ArrayList<LyricLine>()
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        val blocks = normalized.split(Regex("\\n(?:\\s*\\n)+"))
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeIndex = lines.indexOfFirst { SRT_TIME_REGEX.containsMatchIn(it) }
            if (timeIndex < 0) continue
            val match = SRT_TIME_REGEX.find(lines[timeIndex]) ?: continue
            val startMs = toMs(
                match.groupValues[1].toLongOrNull() ?: 0L,
                match.groupValues[2].toLongOrNull() ?: 0L,
                match.groupValues[3].toLongOrNull() ?: 0L,
                match.groupValues[4].toLongOrNull() ?: 0L
            )
            val rawEndMs = toMs(
                match.groupValues[5].toLongOrNull() ?: 0L,
                match.groupValues[6].toLongOrNull() ?: 0L,
                match.groupValues[7].toLongOrNull() ?: 0L,
                match.groupValues[8].toLongOrNull() ?: 0L
            )
            val endMs = rawEndMs.takeIf { it > startMs }
            val text = lines.drop(timeIndex + 1).joinToString(" ").replace(Regex("<[^>]+>"), "").trim()
            if (text.isNotEmpty()) result.add(LyricLine(startMs, text, endMs))
        }
        return result.sortedBy { it.startMs }
    }

    fun parseAss(content: String): List<LyricLine> {
        val result = ArrayList<LyricLine>()
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("Dialogue:", ignoreCase = true)) return@forEach
            val payload = line.substringAfter(':', "").trimStart()
            val parts = payload.split(',', limit = 10)
            if (parts.size < 10) return@forEach
            val startMatch = ASS_TIME_REGEX.find(parts[1].trim()) ?: return@forEach
            val h = startMatch.groupValues[1].toLongOrNull() ?: return@forEach
            val m = startMatch.groupValues[2].toLongOrNull() ?: return@forEach
            val s = startMatch.groupValues[3].toLongOrNull() ?: return@forEach
            val cs = startMatch.groupValues[4].toLongOrNull() ?: 0L
            val startMs = toMs(h, m, s, cs * 10L)
            val endMs = ASS_TIME_REGEX.find(parts[2].trim())?.let { endMatch ->
                val eh = endMatch.groupValues[1].toLongOrNull()
                val em = endMatch.groupValues[2].toLongOrNull()
                val es = endMatch.groupValues[3].toLongOrNull()
                val ecs = endMatch.groupValues[4].toLongOrNull() ?: 0L
                if (eh != null && em != null && es != null) {
                    toMs(eh, em, es, ecs * 10L).takeIf { it > startMs }
                } else null
            }
            val text = parts[9]
                .replace(Regex("\\{[^}]*\\}"), "")
                .replace("\\N", " ")
                .replace("\\n", " ")
                .replace("\\h", " ")
                .trim()
            if (text.isNotEmpty()) result.add(LyricLine(startMs, text, endMs))
        }
        return result.sortedBy { it.startMs }
    }

    fun findLineAt(lines: List<LyricLine>, positionMs: Long): LyricLine? {
        if (lines.isEmpty()) return null
        var low = 0
        var high = lines.lastIndex
        var best: LyricLine? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            val item = lines[mid]
            if (item.startMs <= positionMs) {
                best = item
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best?.takeIf { it.endMs == null || positionMs < it.endMs }
    }

    private fun toMs(h: Long, m: Long, s: Long, ms: Long): Long =
        ((h * 3600L + m * 60L + s) * 1000L) + ms
}
