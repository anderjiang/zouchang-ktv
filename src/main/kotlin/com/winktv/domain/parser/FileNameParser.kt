package com.winktv.domain.parser

import java.io.File
import java.util.Locale

/** 檔名解析結果；掃描器將此結果存入歌曲與歌手資料表。 */
data class ParsedSongName(
    val title: String,
    val artists: List<String>,
    val language: String?,
    val singerType: String?,
    val wordCount: Int,
    val performanceType: String?,
    val artistPinyinInitials: List<String>,
    val artistBopomofoInitials: List<String>,
    val channelMap: ChannelMap,
    val channelMapSource: ChannelMapSource = ChannelMapSource.DEFAULT,
    val pinyinInitial: String,
    val bopomofoInitial: String,
    val format: ParseFormat,
    val parseSucceeded: Boolean,
    val songCode: String? = null
)

enum class ChannelMapSource {
    /** 掃描時無明確標記，允許背景抽樣自動判定。 */
    DEFAULT,
    /** 檔名明確標記（或純音訊檔預設），不需自動猜測。 */
    FILENAME,
    /** 經由背景音訊抽樣自動判定並快取。 */
    AUTO,
    /** 使用者手動指定，永遠保留不被自動判定覆寫。 */
    MANUAL;

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: ChannelMapSource = DEFAULT): ChannelMapSource =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw)
            } catch (_: Exception) {
                fallback
            }
    }
}

enum class ChannelMap {
    LEFT_VOCAL_RIGHT_ORIGINAL,
    LEFT_ORIGINAL_RIGHT_VOCAL,
    STEREO_VOCAL_CANCEL,
    DEFAULT;

    fun displayLabel(): String = when (this) {
        LEFT_ORIGINAL_RIGHT_VOCAL -> "左原唱 / 右伴唱"
        STEREO_VOCAL_CANCEL -> "立體聲（伴唱消人聲）"
        LEFT_VOCAL_RIGHT_ORIGINAL, DEFAULT -> "左伴唱 / 右原唱"
    }

    fun shortLabel(): String = when (this) {
        LEFT_ORIGINAL_RIGHT_VOCAL -> "左原右伴"
        STEREO_VOCAL_CANCEL -> "立體聲"
        LEFT_VOCAL_RIGHT_ORIGINAL, DEFAULT -> "左伴右原"
    }

    /** 三態一鍵循環：左伴右原 → 左原右伴 → 立體聲（伴唱消人聲） → 左伴右原。 */
    fun nextCycle(): ChannelMap = when (this) {
        LEFT_VOCAL_RIGHT_ORIGINAL, DEFAULT -> LEFT_ORIGINAL_RIGHT_VOCAL
        LEFT_ORIGINAL_RIGHT_VOCAL -> STEREO_VOCAL_CANCEL
        STEREO_VOCAL_CANCEL -> LEFT_VOCAL_RIGHT_ORIGINAL
    }

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: ChannelMap = LEFT_VOCAL_RIGHT_ORIGINAL): ChannelMap =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw)
            } catch (_: Exception) {
                fallback
            }
    }
}

enum class ParseFormat { A_LANGUAGE_TYPE_ARTIST_TITLE, B_ARTIST_TITLE, FALLBACK }

/** 可注入輕量拼音實作，讓解析核心可獨立單元測試。 */
interface NameInitials {
    fun pinyin(text: String): String
    fun bopomofo(text: String): String
}

object EmptyNameInitials : NameInitials {
    override fun pinyin(text: String) = ""
    override fun bopomofo(text: String) = ""
}

class FileNameParser(
    private val initials: NameInitials = EmptyNameInitials,
    private val noiseWords: Set<String> = DEFAULT_NOISE_WORDS,
    private val defaultChannelMap: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL
) {
    fun parse(file: File, parentPath: String? = file.parent): ParsedSongName =
        parse(file.name, parentPath)

    fun parse(fileName: String, parentPath: String? = null): ParsedSongName {
        val trimmed = fileName.trim()
        val isAudioFile = isStandaloneAudioFileName(trimmed)
        val stem = removeMediaExtension(trimmed)
        val (channel, channelSource) = extractChannelMap(stem, isAudioFile)
        val tags = extractTags(stem)
        val (songCode, cleaned) = extractLeadingSongCode(removeNoise(tags.body))
        val formatA = parseFormatA(cleaned)
        val formatB = if (formatA == null) parseFormatB(cleaned) else null
        val parsed = formatA ?: formatB

        if (parsed == null) {
            val folder = inferFolder(parentPath)
            val title = stem.ifBlank { fileName }
            val artists = listOf(folder.artist ?: UNKNOWN_ARTIST)
            return ParsedSongName(
                title = title,
                artists = artists,
                language = tags.language ?: folder.language,
                singerType = tags.singerType,
                wordCount = tags.wordCount ?: countWords(title),
                performanceType = tags.performanceType,
                artistPinyinInitials = artists.map { initials.pinyin(it) },
                artistBopomofoInitials = artists.map { initials.bopomofo(it) },
                channelMap = channel,
                channelMapSource = channelSource,
                pinyinInitial = initials.pinyin(title),
                bopomofoInitial = initials.bopomofo(title),
                format = ParseFormat.FALLBACK,
                parseSucceeded = false,
                songCode = null
            )
        }

        val title = parsed.title.trim().trim('_', '＿', '-', '－', '—', ' ')
        val artists = splitArtists(parsed.artist).ifEmpty { listOf(UNKNOWN_ARTIST) }
        return ParsedSongName(
            title = title.ifBlank { stem },
            artists = artists,
            language = tags.language ?: parsed.language,
            singerType = tags.singerType ?: parsed.singerType,
            wordCount = tags.wordCount ?: countWords(title),
            performanceType = tags.performanceType,
            artistPinyinInitials = artists.map { initials.pinyin(it) },
            artistBopomofoInitials = artists.map { initials.bopomofo(it) },
            channelMap = channel,
            channelMapSource = channelSource,
            pinyinInitial = initials.pinyin(title),
            bopomofoInitial = initials.bopomofo(title),
            format = parsed.format,
            parseSucceeded = true,
            songCode = songCode
        )
    }

    private data class ParsedCore(
        val artist: String,
        val title: String,
        val language: String?,
        val singerType: String?,
        val format: ParseFormat
    )

    private data class Tags(
        val body: String,
        val wordCount: Int?,
        val language: String?,
        val singerType: String?,
        val performanceType: String?
    )

    private data class FolderGuess(val language: String?, val artist: String?)

    private val compiledNoiseRegexes: List<Regex> = if (noiseWords === DEFAULT_NOISE_WORDS) {
        DEFAULT_COMPILED_NOISE_REGEXES
    } else {
        compileNoiseRegexes(noiseWords)
    }

    private fun parseFormatA(value: String): ParsedCore? {
        val parts = value.split(FORMAT_A_SPLIT_REGEX, limit = 4)
        if (parts.size < 4) return null
        val language = LANGUAGES[parts[0].trim()] ?: return null
        val singerType = SINGER_TYPES[parts[1].trim()] ?: return null
        val artist = parts[2].trim()
        val title = parts[3].trim()
        if (artist.isBlank() || title.isBlank()) return null
        return ParsedCore(artist, title, language, singerType, ParseFormat.A_LANGUAGE_TYPE_ARTIST_TITLE)
    }

    private fun parseFormatB(value: String): ParsedCore? {
        val match = FORMAT_B_SPACED_REGEX.find(value) ?: FORMAT_B_REGEX.find(value) ?: return null
        val artist = match.groupValues[1].trim()
        val title = match.groupValues[2].trim()
        if (artist.isBlank() || title.isBlank()) return null
        return ParsedCore(artist, title, null, null, ParseFormat.B_ARTIST_TITLE)
    }

    private fun extractTags(source: String): Tags {
        var wordCount: Int? = null
        var language: String? = null
        var singerType: String? = null
        var performance: String? = null
        val lowerNoiseWords = noiseWords.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        val withoutBrackets = BRACKET_CONTENT.replace(source) { match ->
            val text = match.groupValues[1].trim()
            val isRoundParen = match.value.startsWith("(") || match.value.startsWith("（")
            var matchedTag = false

            val explicitWordMatch = EXPLICIT_WORD_COUNT_REGEX.find(text)
            val bareNumberMatch = if (!isRoundParen) BARE_NUMBER_REGEX.find(text) else null
            val number = explicitWordMatch?.groupValues?.get(1)?.toIntOrNull()
                ?: bareNumberMatch?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..MAX_BARE_WORD_COUNT }
            if (number != null) {
                wordCount = number
                matchedTag = true
            }
            if (text in LANGUAGE_TAGS) {
                language = LANGUAGE_TAGS[text]
                matchedTag = true
            }
            if (text in PERFORMANCE_TAGS) {
                performance = PERFORMANCE_TAGS[text]
                matchedTag = true
            }
            if (text in CATEGORY_TAGS) {
                singerType = CATEGORY_TAGS[text]
                matchedTag = true
            }
            val compact = text.replace(CHANNEL_STRIP_REGEX, "")
            if (compact.isNotEmpty() && CHANNEL_TAG_KEYWORDS.any { compact.contains(it) }) {
                matchedTag = true
            }
            if (text.lowercase(Locale.ROOT) in lowerNoiseWords) {
                matchedTag = true
            }
            if (matchedTag) " " else match.value
        }
        var body = withoutBrackets
        val suffixCount = SUFFIX_WORD_COUNT_REGEX.find(body)
        if (suffixCount != null) {
            val candidateCount = suffixCount.groupValues[1].toIntOrNull()
            val candidateBody = body.removeRange(suffixCount.range).trim()
            if (candidateCount != null && candidateCount in 1..MAX_BARE_WORD_COUNT &&
                (parseFormatA(candidateBody) != null || parseFormatB(candidateBody) != null)
            ) {
                if (wordCount == null) wordCount = candidateCount
                body = candidateBody
            }
        }
        return Tags(body, wordCount, language, singerType, performance)
    }

    private fun extractChannelMap(source: String, isAudioFile: Boolean): Pair<ChannelMap, ChannelMapSource> {
        val compact = source.replace(CHANNEL_STRIP_REGEX, "")
        val leftVocal = listOf("左伴右原", "伴左原右", "左伴右唱", "伴唱左原唱右")
        val leftOriginal = listOf("左原右伴", "原左伴右", "左唱右伴", "原唱左伴唱右")
        val stereoVocalCancel = listOf("立體聲消人聲", "立體聲去人聲", "立體聲伴唱", "立體聲", "立體音", "消人聲", "去人聲")
        return when {
            leftVocal.any { compact.contains(it) } -> ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL to ChannelMapSource.FILENAME
            leftOriginal.any { compact.contains(it) } -> ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL to ChannelMapSource.FILENAME
            stereoVocalCancel.any { compact.contains(it) } -> ChannelMap.STEREO_VOCAL_CANCEL to ChannelMapSource.FILENAME
            isAudioFile -> ChannelMap.STEREO_VOCAL_CANCEL to ChannelMapSource.FILENAME
            else -> defaultChannelMap to ChannelMapSource.DEFAULT
        }
    }

    private fun removeNoise(value: String): String {
        var result = value
        for (regex in compiledNoiseRegexes) {
            result = result.replace(regex, " ")
        }
        return result.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
    }

    private fun splitArtists(value: String): List<String> =
        value.split(ARTIST_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun inferFolder(path: String?): FolderGuess {
        if (path.isNullOrBlank()) return FolderGuess(null, null)
        val segments = path.split('/', '\\').filter { it.isNotBlank() }
        var language: String? = null
        var artist: String? = null
        for (segment in segments.asReversed()) {
            val normalized = segment.trim()
            val lower = normalized.lowercase(Locale.ROOT)
            val segLang = LANGUAGES[normalized] ?: LANGUAGE_TAGS[normalized]
            if (language == null && segLang != null) {
                language = segLang
            }
            if (artist == null &&
                segLang == null &&
                lower !in SYSTEM_FOLDERS &&
                !DRIVE_LETTER_REGEX.matches(normalized) &&
                !VOLUME_UUID_REGEX.matches(normalized)
            ) {
                artist = normalized
            }
        }
        return FolderGuess(language, artist)
    }

    private fun extractLeadingSongCode(value: String): Pair<String?, String> {
        val numbered = LEADING_SONG_CODE_A_REGEX.find(value)
        if (numbered != null) {
            val code = numbered.groupValues[1]
            val rest = numbered.groupValues[2].trim()
            if (parseFormatA(rest) != null) return code to rest
        }
        val m = LEADING_SONG_CODE_B_REGEX.find(value)
        if (m != null) return m.groupValues[1] to m.groupValues[2]
        return null to value
    }

    private fun removeMediaExtension(name: String): String =
        name.replace(MEDIA_EXTENSION_REGEX, "")

    private fun isStandaloneAudioFileName(name: String): Boolean =
        STANDALONE_AUDIO_EXTENSION_REGEX.containsMatchIn(name)

    companion object {
        const val UNKNOWN_ARTIST = "未知"
        val LANGUAGES = mapOf(
            "國" to "國語", "國語" to "國語", "華" to "國語", "華語" to "國語", "中文" to "國語", "普通話" to "國語",
            "台" to "台語", "台語" to "台語", "臺" to "台語", "臺語" to "台語", "閩" to "台語", "閩南" to "台語", "閩南語" to "台語",
            "粵" to "粵語", "粵語" to "粵語", "廣" to "粵語", "廣東" to "粵語", "廣東話" to "粵語",
            "客" to "客語", "客語" to "客語", "客家" to "客語", "客家語" to "客語",
            "英" to "英語", "英語" to "英語", "英文" to "英語",
            "日" to "日語", "日語" to "日語", "日文" to "日語",
            "韓" to "韓語", "韓語" to "韓語", "韓文" to "韓語",
            "其他" to "其他", "其它" to "其他"
        )
        val SINGER_TYPES = mapOf(
            "男" to "男歌手", "男歌手" to "男歌手", "男聲" to "男歌手",
            "女" to "女歌手", "女歌手" to "女歌手", "女聲" to "女歌手",
            "合" to "合唱", "合唱" to "合唱", "對" to "合唱", "對唱" to "合唱",
            "男女合唱" to "合唱", "男女對唱" to "合唱",
            "團" to "團體", "團體" to "團體", "樂團" to "團體", "組合" to "團體"
        )
        private val LANGUAGE_TAGS = mapOf(
            "國語" to "國語", "台語" to "台語", "粵語" to "粵語", "客語" to "客語",
            "英語" to "英語", "日語" to "日語", "韓語" to "韓語"
        )
        private val CATEGORY_TAGS = mapOf(
            "男" to "男歌手", "女" to "女歌手", "男歌手" to "男歌手", "女歌手" to "女歌手",
            "團體" to "團體", "合唱" to "合唱", "男女合唱" to "合唱", "對唱" to "合唱", "男女對唱" to "合唱"
        )
        private val PERFORMANCE_TAGS = mapOf(
            "男女合唱" to "男女合唱", "男女對唱" to "男女對唱", "對唱" to "對唱",
            "男" to "男", "女" to "女", "合唱" to "合唱"
        )
        private val SYSTEM_FOLDERS = setOf(
            "storage", "mnt", "media_rw", "usb_storage", "emulated", "0", "android", "data", "obb", "media",
            "usb", "udisk", "sdcard", "external_sd", "external", "diy_ktv_songs", "diy_ktv_imported",
            "songs", "imported", "winktv", "ktv", "music", "users"
        )
        private val DRIVE_LETTER_REGEX = Regex("^[A-Za-z]:$")
        private val BRACKET_CONTENT = Regex("[\\[【(（]([^\\]】)）]*)[\\]】)）]")
        private val FORMAT_A_SPLIT_REGEX = Regex("[_＿]")
        private val FORMAT_B_SPACED_REGEX = Regex("^(.+?)\\s+[-－—]\\s+(.+)$")
        private val FORMAT_B_REGEX = Regex("^(.+?)\\s*[-－—]\\s*(.+)$")
        private val CHANNEL_TAG_KEYWORDS = listOf(
            "左伴右原", "伴左原右", "左伴右唱", "伴唱左原唱右",
            "左原右伴", "原左伴右", "左唱右伴", "原唱左伴唱右",
            "立體聲消人聲", "立體聲去人聲", "立體聲伴唱", "立體聲", "立體音", "消人聲", "去人聲"
        )
        private val EXPLICIT_WORD_COUNT_REGEX = Regex("^(\\d+)\\s*字$")
        private val BARE_NUMBER_REGEX = Regex("^(\\d+)$")
        private val SUFFIX_WORD_COUNT_REGEX = Regex("(?:[_＿]|\\s)(\\d{1,2})\\s*$")
        private val CHANNEL_STRIP_REGEX = Regex("[\\s\\[\\]【】()（）]")
        private val WHITESPACE_COLLAPSE_REGEX = Regex("[\\s　]+")
        private val ARTIST_SPLIT_REGEX = Regex("\\s*[&、/,+]\\s*")
        private val VOLUME_UUID_REGEX = Regex("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}")
        private val LEADING_SONG_CODE_A_REGEX = Regex("^(\\d{1,6})[._＿\\-－\\s]+(.+)$")
        private val LEADING_SONG_CODE_B_REGEX = Regex("^(\\d{1,6})[._＿]\\s*(.+?\\s*[-－—]\\s*.+)$")
        private val MIGHT_HAVE_SONG_CODE_REGEX = Regex("^\\d{1,6}[._＿\\-－\\s]")
        private val MEDIA_EXTENSION_REGEX =
            Regex("\\.(mp4|mkv|mpg|mpeg|dat|ts|avi|wmv|mov|flv|vob|webm|m2ts|mts|m4v|rmvb|rm|asf|3gp|mp3|m4a|aac|wav|flac|ogg)$", RegexOption.IGNORE_CASE)
        private val STANDALONE_AUDIO_EXTENSION_REGEX =
            Regex("\\.(mp3|m4a|aac|wav|flac|ogg)$", RegexOption.IGNORE_CASE)
        private val DEFAULT_NOISE_WORDS = setOf("卡拉OK", "KARAOKE", "1080P", "720P", "4K", "KTV", "MTV", "HD")
        private val DEFAULT_COMPILED_NOISE_REGEXES = compileNoiseRegexes(DEFAULT_NOISE_WORDS)
        private const val MAX_BARE_WORD_COUNT = 30

        private fun compileNoiseRegexes(words: Set<String>): List<Regex> =
            words.filter { it.isNotBlank() }
                .sortedByDescending { it.length }
                .map { word -> Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(word)}(?![A-Za-z0-9])") }

        fun mightHaveSongCode(fileName: String): Boolean =
            MIGHT_HAVE_SONG_CODE_REGEX.containsMatchIn(fileName.trim())

        /** 中文字各算一字；連續拉丁字母／數字視為一個英文單字。 */
        fun countWords(title: String): Int {
            var count = 0
            var inLatinWord = false
            var offset = 0
            while (offset < title.length) {
                val cp = title.codePointAt(offset)
                val type = Character.getType(cp)
                val latinOrDigit = Character.isLetterOrDigit(cp) && (cp < 128 || type == Character.DECIMAL_DIGIT_NUMBER.toInt())
                if (latinOrDigit) {
                    if (!inLatinWord) count++
                    inLatinWord = true
                } else if ((cp == '\''.code || cp == 0x2019) && inLatinWord) {
                    val nextOffset = offset + Character.charCount(cp)
                    val next = if (nextOffset < title.length) title.codePointAt(nextOffset) else -1
                    if (next < 0 || !Character.isLetterOrDigit(next)) inLatinWord = false
                } else {
                    inLatinWord = false
                    if (Character.isLetter(cp) || type == Character.OTHER_LETTER.toInt()) count++
                }
                offset += Character.charCount(cp)
            }
            return count
        }
    }
}
