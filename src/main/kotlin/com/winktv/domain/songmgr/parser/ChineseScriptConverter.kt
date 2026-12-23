package com.winktv.domain.songmgr.parser

import com.github.houbb.opencc4j.util.ZhConverterUtil
import com.github.houbb.opencc4j.util.ZhTwConverterUtil

/** 簡繁字體轉換模式（僅套用於解析後之中繼資料，絕不修改原始檔名或路徑）。 */
enum class ScriptConversionMode(val displayLabel: String) {
    NONE("保留原字"),
    TO_TRADITIONAL("簡轉繁（標準）"),
    TO_TRADITIONAL_TW("簡轉繁（台灣慣用詞）"),
    TO_SIMPLIFIED("繁轉簡");

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: ScriptConversionMode = TO_TRADITIONAL): ScriptConversionMode =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw.trim())
            } catch (_: Exception) {
                fallback
            }
    }
}

/** 簡繁轉換抽象介面，方便單元測試或抽換實作。 */
interface ChineseScriptConverter {
    fun convert(text: String, mode: ScriptConversionMode): String
}

/** 不做任何轉換的空實作（供無外部字典相依的輕量測試使用）。 */
object IdentityScriptConverter : ChineseScriptConverter {
    override fun convert(text: String, mode: ScriptConversionMode): String = text
}

/** 基於 OpenCC4J 的簡繁轉換實作，支援標準繁體、台灣慣用詞繁體與簡體轉換。 */
class OpenCcScriptConverter : ChineseScriptConverter {
    override fun convert(text: String, mode: ScriptConversionMode): String {
        if (text.isBlank() || mode == ScriptConversionMode.NONE) return text
        return when (mode) {
            ScriptConversionMode.NONE -> text
            ScriptConversionMode.TO_TRADITIONAL -> ZhConverterUtil.toTraditional(text)
            ScriptConversionMode.TO_TRADITIONAL_TW -> ZhTwConverterUtil.toTraditional(text)
            ScriptConversionMode.TO_SIMPLIFIED -> ZhConverterUtil.toSimple(text)
        }
    }
}
