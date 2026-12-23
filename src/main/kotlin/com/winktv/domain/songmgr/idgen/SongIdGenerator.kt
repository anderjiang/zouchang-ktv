package com.winktv.domain.songmgr.idgen

import com.winktv.domain.songmgr.model.LanguageCodeRange
import com.winktv.domain.songmgr.model.SongMgrSettings
import com.winktv.domain.songmgr.parser.TagNormalizer
import java.util.Locale

/** 歌曲編號配發結果，包含格式化編號與是否填補既有空號之標記。 */
data class SongIdAllocationResult(
    val code: String,
    val numericValue: Int,
    val rangeUsed: LanguageCodeRange,
    val filledGap: Boolean
)

/** 指定語系或區間編號已全數用盡時拋出。 */
class SongIdExhaustedException(message: String) : IllegalStateException(message)

/**
 * 歌曲編號生成器（純 Core 層，零 DB 相依）：
 * 支援 5 碼／6 碼設定、依語系或自訂區間配發不重複編號，並自動優先填補中間被刪除的空號。
 */
class SongIdGenerator(
    val digits: Int = 5,
    val languageRanges: List<LanguageCodeRange> = SongMgrSettings.defaultCodeRanges(digits)
) {
    init {
        require(digits == 5 || digits == 6) { "歌曲編號位數僅支援 5 碼或 6 碼，目前為：$digits" }
    }

    private val minGlobalCode: Int = if (digits == 6) 100_000 else 10_000
    private val maxGlobalCode: Int = if (digits == 6) 999_999 else 99_999

    /** 依語系解析對應的編號區間；若未命中則回退至「其他」或全域預設區間。 */
    fun resolveRange(language: String?): LanguageCodeRange {
        val raw = language?.trim()?.takeIf { it.isNotEmpty() }
        val normalized = TagNormalizer.normalizeLanguage(raw) ?: raw

        if (normalized != null) {
            languageRanges.firstOrNull { it.language.equals(normalized, ignoreCase = true) }?.let { return it }
        }
        if (raw != null && !raw.equals(normalized, ignoreCase = true)) {
            languageRanges.firstOrNull { it.language.equals(raw, ignoreCase = true) }?.let { return it }
        }
        languageRanges.firstOrNull { it.language == "其他" }?.let { return it }
        return LanguageCodeRange("預設", minGlobalCode, maxGlobalCode)
    }

    /** 計算下一個可用編號，若區間中間有空號則優先填補最小空號。 */
    fun nextCode(language: String?, usedCodes: Set<String>): SongIdAllocationResult {
        val range = resolveRange(language)
        val usedInRange = collectUsedNumbersInRange(usedCodes, range)
        val maxUsed = usedInRange.maxOrNull()

        var candidate = -1
        for (n in range.startCode..range.endCode) {
            if (n !in usedInRange) {
                candidate = n
                break
            }
        }
        if (candidate < 0) {
            throw SongIdExhaustedException(
                "語系「${range.language}」編號區間（${formatCode(range.startCode)}..${formatCode(range.endCode)}）已全數用盡"
            )
        }

        val filledGap = maxUsed != null && candidate < maxUsed
        return SongIdAllocationResult(
            code = formatCode(candidate),
            numericValue = candidate,
            rangeUsed = range,
            filledGap = filledGap
        )
    }

    /** 批次配發多首歌曲編號，確保本批與既有編號絕不重複且優先填補空號。 */
    fun allocateBatch(languages: List<String?>, initialUsedCodes: Set<String>): List<SongIdAllocationResult> {
        val workingUsed = HashSet<String>(initialUsedCodes.size + languages.size)
        workingUsed.addAll(initialUsedCodes)
        return languages.map { lang ->
            val allocated = nextCode(lang, workingUsed)
            workingUsed.add(allocated.code)
            allocated
        }
    }

    /** 查詢目前區間內最大已用編號之前的可用空號清單（用於報表或人工挑號）。 */
    fun findAvailableGaps(language: String?, usedCodes: Set<String>, limit: Int = 50): List<String> {
        if (limit <= 0) return emptyList()
        val range = resolveRange(language)
        val usedInRange = collectUsedNumbersInRange(usedCodes, range)
        val maxUsed = usedInRange.maxOrNull() ?: return emptyList()
        val gaps = ArrayList<String>()
        for (n in range.startCode until maxUsed) {
            if (n !in usedInRange) {
                gaps.add(formatCode(n))
                if (gaps.size >= limit) break
            }
        }
        return gaps
    }

    fun isValidCode(code: String?): Boolean {
        val clean = code?.trim() ?: return false
        return clean.length == digits && clean.all { it in '0'..'9' }
    }

    fun formatCode(number: Int): String {
        require(number > 0) { "歌曲編號必須為正整數：$number" }
        val formatted = String.format(Locale.ROOT, "%0${digits}d", number)
        require(formatted.length == digits) { "編號 $number 超出 $digits 碼範圍" }
        return formatted
    }

    private fun collectUsedNumbersInRange(usedCodes: Set<String>, range: LanguageCodeRange): Set<Int> {
        if (usedCodes.isEmpty()) return emptySet()
        val set = HashSet<Int>()
        for (raw in usedCodes) {
            val clean = raw.trim()
            if (clean.isEmpty() || !clean.all { it in '0'..'9' }) continue
            val value = clean.toIntOrNull() ?: continue
            if (value in range.startCode..range.endCode) {
                set.add(value)
            }
        }
        return set
    }
}
