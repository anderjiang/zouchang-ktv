package com.winktv.services.songmgr

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * SongMgr 匯出共用工具：
 * 1. RFC 4180 CSV 跳脫＋公式注入（Spreadsheet Formula Injection）防護。
 * 2. 先寫入同目錄暫存檔再原子置換目標檔案，避免寫入半途崩潰損毀備份檔。
 */
object CsvExportSupport {
    private val FORMULA_TRIGGER_CHARS = charArrayOf('=', '+', '-', '@', '\t', '\r')
    private val NUMERIC_REGEX = Regex("^[+-]?\\d+(?:\\.\\d+)?$")

    fun formatCsvCell(raw: String): String {
        val sanitized = if (raw.isNotEmpty() &&
            raw[0] in FORMULA_TRIGGER_CHARS &&
            !NUMERIC_REGEX.matches(raw.trim())
        ) {
            "'$raw"
        } else {
            raw
        }
        val needsQuote = sanitized.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (!needsQuote) sanitized else "\"${sanitized.replace("\"", "\"\"")}\""
    }

    fun writeTextAtomically(outputFile: File, content: String) {
        val parent = outputFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent ?: File("."), ".${outputFile.name}.${System.nanoTime()}.tmp")
        var moved = false
        try {
            tmpFile.writeText(content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    tmpFile.toPath(),
                    outputFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(tmpFile.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            moved = true
        } finally {
            if (!moved && tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }
}
