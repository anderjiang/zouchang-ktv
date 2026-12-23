package com.winktv.domain.songmgr.model

import java.util.Locale

/**
 * 邏輯重複歌曲正規化與比對工具：
 * 支援精確（含版本）、忽略括號與版本、僅比對語系＋歌名，以及常見異體字正規化。
 */
object SongDuplicateMatcher {

    private val BRACKET_SEGMENTS_REGEX = Regex("""[\(\[（【\{][^\)\]）】\}]*[\)\]）】\}]""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun normalizeText(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(
                when (ch) {
                    '\u3000' -> ' '
                    '臺' -> '台'
                    '妳' -> '你'
                    '裏' -> '裡'
                    '着' -> '著'
                    '爲' -> '為'
                    '衛' -> '衛'
                    else -> ch
                }
            )
        }
        return MULTI_SPACE_REGEX.replace(sb.toString().trim(), " ").lowercase(Locale.ROOT)
    }

    fun normalizeTitleForDedup(title: String, stripBrackets: Boolean): String {
        val base = if (stripBrackets) {
            BRACKET_SEGMENTS_REGEX.replace(title, " ")
        } else {
            title
        }
        return normalizeText(base)
    }

    fun normalizeSingersKey(singers: List<String>): String =
        singers.asSequence()
            .map { normalizeText(it) }
            .filter { it.isNotEmpty() && it != "未知" }
            .distinct()
            .sorted()
            .joinToString("|")

    fun exactLogicalKey(
        language: String?,
        singers: List<String>,
        title: String,
        versionCategory: String?
    ): String {
        val langKey = normalizeText(language.orEmpty())
        val singerKey = normalizeSingersKey(singers)
        val titleKey = normalizeTitleForDedup(title, stripBrackets = false)
        val verKey = normalizeText(versionCategory.orEmpty())
        return "$langKey||$singerKey||$titleKey||$verKey"
    }

    fun looseLogicalKey(
        language: String?,
        singers: List<String>,
        title: String
    ): String {
        val langKey = normalizeText(language.orEmpty())
        val singerKey = normalizeSingersKey(singers)
        val titleKey = normalizeTitleForDedup(title, stripBrackets = true)
        return "$langKey||$singerKey||$titleKey"
    }

    fun titleOnlyKey(language: String?, title: String): String {
        val langKey = normalizeText(language.orEmpty())
        val titleKey = normalizeTitleForDedup(title, stripBrackets = true)
        return "$langKey||$titleKey"
    }

    fun normalizePathKey(path: String): String =
        path.trim().replace('\\', '/').lowercase(Locale.ROOT)

    fun formatFileSize(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
