package com.winktv.domain.parser

import com.github.promeg.pinyinhelper.Pinyin
import java.util.Locale

/** 使用 TinyPinyin 預先產生搜尋用的拼音與注音聲母首字串。 */
class TinyPinyinInitials : NameInitials {
    override fun pinyin(text: String): String = initials(text) { syllable ->
        syllable.firstOrNull()?.uppercaseChar()
    }

    override fun bopomofo(text: String): String = initials(text) { syllable ->
        val lower = syllable.lowercase(Locale.ROOT)
        if (lower.isEmpty()) return@initials null
        when {
            lower.startsWith("zh") -> 'ㄓ'
            lower.startsWith("ch") -> 'ㄔ'
            lower.startsWith("sh") -> 'ㄕ'
            lower.startsWith("yu") -> 'ㄩ'
            lower.startsWith("er") -> 'ㄦ'
            lower.startsWith("ai") -> 'ㄞ'
            lower.startsWith("ao") -> 'ㄠ'
            lower.startsWith("ang") -> 'ㄤ'
            lower.startsWith("an") -> 'ㄢ'
            lower.startsWith("ou") -> 'ㄡ'
            lower.startsWith("ei") -> 'ㄟ'
            lower.startsWith("eng") -> 'ㄥ'
            lower.startsWith("en") -> 'ㄣ'
            else -> when (lower[0]) {
                'b' -> 'ㄅ'; 'p' -> 'ㄆ'; 'm' -> 'ㄇ'; 'f' -> 'ㄈ'
                'd' -> 'ㄉ'; 't' -> 'ㄊ'; 'n' -> 'ㄋ'; 'l' -> 'ㄌ'
                'g' -> 'ㄍ'; 'k' -> 'ㄎ'; 'h' -> 'ㄏ'
                'j' -> 'ㄐ'; 'q' -> 'ㄑ'; 'x' -> 'ㄒ'
                'r' -> 'ㄖ'; 'z' -> 'ㄗ'; 'c' -> 'ㄘ'; 's' -> 'ㄙ'
                'y' -> 'ㄧ'; 'w' -> 'ㄨ'
                'a' -> 'ㄚ'; 'o' -> 'ㄛ'; 'e' -> 'ㄜ'
                else -> null
            }
        }
    }

    private fun initials(text: String, convert: (String) -> Char?): String {
        val result = StringBuilder()
        var offset = 0
        var inLatinWord = false
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            val charLen = Character.charCount(cp)
            val ch = String(Character.toChars(cp))
            if (charLen == 1 && Pinyin.isChinese(ch[0])) {
                val converted = Pinyin.toPinyin(ch, "")
                convert(converted)?.let { result.append(it) }
                inLatinWord = false
            } else if (Character.isLetterOrDigit(cp) && Character.getType(cp) != Character.OTHER_LETTER.toInt()) {
                if (!inLatinWord) {
                    result.append(ch.uppercase(Locale.ROOT))
                }
                inLatinWord = true
            } else {
                inLatinWord = false
            }
            offset += charLen
        }
        return result.toString()
    }
}
