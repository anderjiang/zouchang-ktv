package com.winktv.domain.songmgr.parser

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 括號中繼標籤萃取結果。 */
data class BracketExtractionResult(
    val cleanedBody: String,
    val songCode: String? = null,
    val language: String? = null,
    val singerType: String? = null,
    val versionNote: String? = null,
    val vocalTrack: VocalTrackSetting = VocalTrackSetting.UNSPECIFIED,
    val wordCount: Int? = null
)

/**
 * 歌曲中繼標籤正規化、括號萃取、雜訊詞清理與多歌手拆解工具。
 * 內建繁體與簡體對照表，確保在任何簡繁轉換模式下都能正確識別語意標籤。
 */
object TagNormalizer {

    val VIDEO_EXTENSIONS: Set<String> = setOf(
        "mp4", "mkv", "mpg", "mpeg", "dat", "ts", "avi", "wmv", "mov", "flv", "vob",
        "webm", "m2ts", "mts", "m4v", "rmvb", "rm", "asf", "3gp"
    )

    val STANDALONE_AUDIO_EXTENSIONS: Set<String> = setOf(
        "mp3", "m4a", "aac", "wav", "flac", "ogg"
    )

    val DEFAULT_MEDIA_EXTENSIONS: Set<String> = VIDEO_EXTENSIONS + STANDALONE_AUDIO_EXTENSIONS

    val DEFAULT_NOISE_WORDS: Set<String> = setOf(
        "卡拉OK", "KARAOKE", "1080P", "720P", "2160P", "4K",
        "KTV", "MTV", "HD", "UHD", "FHD", "BD", "DVD", "VCD",
        "高清", "超清", "藍光", "蓝光"
    )

    private val LANGUAGE_MAP: Map<String, String> = mapOf(
        "國" to "國語", "國語" to "國語", "華" to "國語", "華語" to "國語", "中文" to "國語", "普通話" to "國語",
        "国" to "國語", "国语" to "國語", "华" to "國語", "华语" to "國語", "普通话" to "國語",
        "台" to "台語", "台語" to "台語", "臺" to "台語", "臺語" to "台語", "閩" to "台語", "閩南" to "台語", "閩南語" to "台語",
        "台语" to "台語", "闽" to "台語", "闽南" to "台語", "闽南语" to "台語",
        "粵" to "粵語", "粵語" to "粵語", "廣" to "粵語", "廣東" to "粵語", "廣東話" to "粵語",
        "粤" to "粵語", "粤语" to "粵語", "广" to "粵語", "广东" to "粵語", "广东话" to "粵語",
        "客" to "客語", "客語" to "客語", "客家" to "客語", "客家語" to "客語",
        "客语" to "客語", "客家语" to "客語",
        "英" to "英語", "英語" to "英語", "英文" to "英語", "西洋" to "英語", "歐美" to "英語",
        "英语" to "英語", "欧美" to "英語",
        "日" to "日語", "日語" to "日語", "日文" to "日語", "日语" to "日語",
        "韓" to "韓語", "韓語" to "韓語", "韓文" to "韓語", "韩" to "韓語", "韩语" to "韓語", "韩文" to "韓語",
        "兒" to "兒歌", "兒歌" to "兒歌", "兒童" to "兒歌", "儿" to "兒歌", "儿歌" to "兒歌", "儿童" to "兒歌",
        "其他" to "其他", "其它" to "其他"
    )

    private val SINGER_TYPE_MAP: Map<String, String> = mapOf(
        "男" to "男歌手", "男歌手" to "男歌手", "男聲" to "男歌手", "男声" to "男歌手", "男星" to "男歌手",
        "女" to "女歌手", "女歌手" to "女歌手", "女聲" to "女歌手", "女声" to "女歌手", "女星" to "女歌手",
        "團" to "團體", "團體" to "團體", "樂團" to "團體", "組合" to "團體", "樂隊" to "團體",
        "团" to "團體", "团体" to "團體", "乐团" to "團體", "组合" to "團體", "乐队" to "團體",
        "合" to "合唱", "合唱" to "合唱", "對" to "合唱", "對唱" to "合唱", "男女合唱" to "合唱", "男女對唱" to "合唱",
        "对" to "合唱", "对唱" to "合唱", "男女对唱" to "合唱"
    )

    private val VERSION_KEYWORDS: List<Pair<List<String>, String>> = listOf(
        listOf("原版", "原裝", "原装", "原影", "原聲", "原声", "官方mv", "官方版", "official") to "原版",
        listOf("演唱會", "演唱会", "live", "現場", "现场", "巡演") to "演唱會",
        listOf("dj版", "dj", "舞曲", "remix", "電音", "电音") to "DJ版",
        listOf("純伴奏", "纯伴奏", "無人聲", "无人声", "伴奏版", "伴奏", "消音版", "ktv版", "卡拉ok版") to "伴奏版",
        listOf("翻唱", "cover") to "翻唱",
        listOf("教唱", "教學", "教学") to "教唱",
        listOf("串燒", "串烧", "組曲", "组曲", "medley") to "組曲",
        listOf("主題曲", "主题曲", "插曲", "片尾曲", "片頭曲", "片头曲", "ost", "電影", "电影", "電視劇", "电视剧") to "影視原聲"
    )

    private val LEFT_VOCAL_TOKENS = listOf(
        "左伴右原", "伴左原右", "左伴右唱", "伴唱左原唱右", "l伴r原",
        "左伴唱", "左伴奏", "右原唱", "左聲道", "左声道"
    )
    private val LEFT_ORIGINAL_TOKENS = listOf(
        "左原右伴", "原左伴右", "左唱右伴", "原唱左伴唱右", "l原r伴",
        "右伴唱", "右伴奏", "左原唱", "右聲道", "右声道"
    )
    private val EXACT_LEFT_VOCAL_TOKENS = setOf("l伴", "r原", "leftvocal", "lvocal")
    private val EXACT_LEFT_ORIGINAL_TOKENS = setOf("r伴", "l原", "rightvocal", "rvocal")
    private val TRACK_1_TOKENS = listOf(
        "音軌1", "音轨1", "1軌伴唱", "1轨伴唱", "track1", "t1", "音軌一", "音轨一"
    )
    private val TRACK_2_TOKENS = listOf(
        "音軌2", "音轨2", "2軌伴唱", "2轨伴唱", "track2", "t2", "音軌二", "音轨二"
    )
    private val STEREO_CANCEL_TOKENS = listOf(
        "立體聲消人聲", "立體聲去人聲", "立體聲伴唱", "立體聲", "立體音",
        "消人聲", "去人聲", "立体声消人声", "立体声去人声", "立体声", "消人声", "去人声"
    )

    private val VERSION_KEYWORD_REGEXES: List<Pair<List<Any>, String>> = VERSION_KEYWORDS.map { (keywords, canonical) ->
        val matchers: List<Any> = keywords.map { kw ->
            if (kw.all { it.code < 128 }) {
                Regex("(?<![a-z0-9])${Regex.escape(kw)}(?![a-z0-9])")
            } else {
                kw
            }
        }
        matchers to canonical
    }
    private val NOISE_WORD_REGEX_CACHE = ConcurrentHashMap<String, Regex>()

    private val IGNORED_FOLDER_NAMES = setOf(
        "storage", "mnt", "media_rw", "usb_storage", "emulated", "0", "android", "data", "obb", "media",
        "usb", "udisk", "sdcard", "external_sd", "external", "diy_ktv_songs", "diy_ktv_imported",
        "songs", "imported", "winktv", "ktv", "music", "users", "downloads", "desktop",
        "temp", "tmp", "appdata", "local", "roaming", "program files", "program files (x86)", "programdata", "windows",
        "new folder", "新增資料夾", "歌庫", "曲庫", "伴唱"
    )

    private val ROOT_BOUNDARY_FOLDER_NAMES = setOf(
        "songs", "imported", "diy_ktv_songs", "diy_ktv_imported", "winktv", "ktv", "music",
        "users", "downloads", "desktop", "temp", "tmp", "appdata", "local", "roaming",
        "歌庫", "曲庫"
    )

    private val DRIVE_LETTER_REGEX = Regex("^[A-Za-z]:$")
    private val VOLUME_UUID_REGEX = Regex("^[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}$")
    private val BRACKET_REGEX = Regex("[\\[【(（]([^\\]】)）]*)[\\]】)）]")
    private val EXPLICIT_WORD_COUNT_REGEX = Regex("^(\\d{1,2})\\s*字$")
    private val BARE_WORD_COUNT_REGEX = Regex("^(\\d{1,2})$")
    private val BRACKET_CODE_REGEX = Regex("^(?:no\\.?\\s*|編號[:：]?\\s*)?(\\d{5,6})$", RegexOption.IGNORE_CASE)
    private val YEAR_REGEX = Regex("^(19\\d{2}|20\\d{2})$")
    private val VOCAL_STRIP_REGEX = Regex("[\\s\\[\\]【】()（）_＿\\-－/]+")
    private val WHITESPACE_COLLAPSE_REGEX = Regex("[\\s　]+")
    private val TOKEN_SPLIT_REGEX = Regex("[\\s/|｜,，、&]+")
    private val ARTIST_SPLIT_REGEX = Regex(
        "\\s*(?:[&、/／,，+＋]|\\s+(?:feat\\.?|ft\\.?|featuring|vs\\.?|合唱|[×xX])\\s+)\\s*",
        RegexOption.IGNORE_CASE
    )
    private const val MAX_WORD_COUNT = 30

    /** 正規化語系名稱；無法識別時回傳 null。 */
    fun normalizeLanguage(raw: String?): String? {
        val key = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return LANGUAGE_MAP[key]
    }

    /** 正規化歌手類別；無法識別時回傳 null。 */
    fun normalizeSingerType(raw: String?): String? {
        val key = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SINGER_TYPE_MAP[key]
    }

    /** 正規化版本註釋／歌曲類別（如原版、演唱會、DJ版）；無法識別時回傳 null。 */
    fun normalizeVersionNote(raw: String?): String? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = clean.lowercase(Locale.ROOT)
        for ((matchers, canonical) in VERSION_KEYWORD_REGEXES) {
            val matched = matchers.any { m ->
                when (m) {
                    is Regex -> m.containsMatchIn(lower)
                    is String -> lower == m || lower.contains(m)
                    else -> false
                }
            }
            if (matched) return canonical
        }
        return null
    }

    /** 從文字或標籤判斷伴唱聲道／音軌設定。 */
    fun extractVocalTrack(raw: String?): VocalTrackSetting {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return VocalTrackSetting.UNSPECIFIED
        val compact = clean.replace(VOCAL_STRIP_REGEX, "").lowercase(Locale.ROOT)
        if (compact.isEmpty()) return VocalTrackSetting.UNSPECIFIED
        return when {
            compact in EXACT_LEFT_VOCAL_TOKENS -> VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
            compact in EXACT_LEFT_ORIGINAL_TOKENS -> VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL
            LEFT_VOCAL_TOKENS.any { compact.contains(it) } -> VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
            LEFT_ORIGINAL_TOKENS.any { compact.contains(it) } -> VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL
            TRACK_1_TOKENS.any { compact.contains(it) } -> VocalTrackSetting.TRACK_1_VOCAL
            TRACK_2_TOKENS.any { compact.contains(it) } -> VocalTrackSetting.TRACK_2_VOCAL
            STEREO_CANCEL_TOKENS.any { compact.contains(it) } -> VocalTrackSetting.STEREO_VOCAL_CANCEL
            else -> VocalTrackSetting.UNSPECIFIED
        }
    }

    /** 解析字數標記（支援 `"4"` 或 `"4字"`），有效範圍 1..30。 */
    fun parseWordCount(raw: String?): Int? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val explicit = EXPLICIT_WORD_COUNT_REGEX.find(clean)?.groupValues?.get(1)?.toIntOrNull()
        val bare = BARE_WORD_COUNT_REGEX.find(clean)?.groupValues?.get(1)?.toIntOrNull()
        return (explicit ?: bare)?.takeIf { it in 1..MAX_WORD_COUNT }
    }

    /** 拆解合唱或多歌手字串，保持原順序去重且不誤拆 `X-Japan`、`EXO` 等名稱。 */
    fun splitSingers(raw: String): List<String> =
        raw.split(ARTIST_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /**
     * 萃取檔名中的括號中繼標籤（語系、類別、版本、聲道、字數、5-6 碼編號、雜訊詞）。
     * 若括號內容不屬於任何已知中繼標籤（例如歌名副標 `(Taylor's Version)`），將保留在 `cleanedBody` 中。
     */
    fun extractBracketMetadata(
        stem: String,
        noiseWords: Set<String> = DEFAULT_NOISE_WORDS
    ): BracketExtractionResult {
        var songCode: String? = null
        var language: String? = null
        var singerType: String? = null
        var versionNote: String? = null
        var vocalTrack = VocalTrackSetting.UNSPECIFIED
        var wordCount: Int? = null

        val lowerNoise = noiseWords.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()

        val cleanedBody = BRACKET_REGEX.replace(stem) { match ->
            val inside = match.groupValues[1].trim()
            if (inside.isEmpty()) return@replace " "

            // 若括號內含分隔符，優先嘗試拆分為複合標籤（例如 [粵語 消人聲 1080P] 或 [國語/演唱會]）
            val subTokens = inside.split(TOKEN_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            if (subTokens.size > 1) {
                val outcomes = subTokens.map { classifyBracketToken(it, lowerNoise) }
                if (outcomes.all { it != null }) {
                    for (item in outcomes) {
                        if (item == null) continue
                        if (item.songCode != null && songCode == null) songCode = item.songCode
                        if (item.language != null) language = item.language
                        if (item.singerType != null) singerType = item.singerType
                        if (item.versionNote != null && versionNote == null) versionNote = item.versionNote
                        if (item.vocalTrack != VocalTrackSetting.UNSPECIFIED) vocalTrack = item.vocalTrack
                        if (item.wordCount != null) wordCount = item.wordCount
                    }
                    return@replace " "
                }
            }

            val singleOutcome = classifyBracketToken(inside, lowerNoise)
            if (singleOutcome != null) {
                if (singleOutcome.songCode != null && songCode == null) songCode = singleOutcome.songCode
                if (singleOutcome.language != null) language = singleOutcome.language
                if (singleOutcome.singerType != null) singerType = singleOutcome.singerType
                if (singleOutcome.versionNote != null && versionNote == null) versionNote = singleOutcome.versionNote
                if (singleOutcome.vocalTrack != VocalTrackSetting.UNSPECIFIED) vocalTrack = singleOutcome.vocalTrack
                if (singleOutcome.wordCount != null) wordCount = singleOutcome.wordCount
                return@replace " "
            }

            // 非已知中繼標籤，保留原括號以免破壞歌名副標
            match.value
        }

        return BracketExtractionResult(
            cleanedBody = cleanedBody.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim(),
            songCode = songCode,
            language = language,
            singerType = singerType,
            versionNote = versionNote,
            vocalTrack = vocalTrack,
            wordCount = wordCount
        )
    }

    private data class TokenClassification(
        val songCode: String? = null,
        val language: String? = null,
        val singerType: String? = null,
        val versionNote: String? = null,
        val vocalTrack: VocalTrackSetting = VocalTrackSetting.UNSPECIFIED,
        val wordCount: Int? = null,
        val isNoise: Boolean = false
    )

    private fun classifyBracketToken(token: String, lowerNoise: Set<String>): TokenClassification? {
        val lower = token.lowercase(Locale.ROOT)
        if (lower in lowerNoise) return TokenClassification(isNoise = true)

        val vocal = extractVocalTrack(token)
        if (vocal != VocalTrackSetting.UNSPECIFIED) {
            return TokenClassification(vocalTrack = vocal)
        }

        val lang = normalizeLanguage(token)
        if (lang != null) return TokenClassification(language = lang)

        val type = normalizeSingerType(token)
        if (type != null) return TokenClassification(singerType = type)

        val version = normalizeVersionNote(token)
        if (version != null) return TokenClassification(versionNote = version)

        val wc = parseWordCount(token)
        if (wc != null) return TokenClassification(wordCount = wc)

        if (!YEAR_REGEX.matches(token)) {
            val codeMatch = BRACKET_CODE_REGEX.find(token)
            if (codeMatch != null) {
                return TokenClassification(songCode = codeMatch.groupValues[1])
            }
        }
        return null
    }

    /** 移除獨立詞邊界的雜訊詞（例如 1080P、KTV、卡拉OK），並整理空白。 */
    fun removeNoiseWords(text: String, noiseWords: Set<String> = DEFAULT_NOISE_WORDS): String {
        if (text.isBlank() || noiseWords.isEmpty()) return text.trim()
        var result = text
        val sorted = noiseWords.map { it.trim() }.filter { it.isNotEmpty() }.sortedByDescending { it.length }
        for (word in sorted) {
            val regex = NOISE_WORD_REGEX_CACHE.computeIfAbsent(word) { w ->
                val isAsciiOnly = w.all { it.code < 128 }
                if (isAsciiOnly) {
                    Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(w)}(?![A-Za-z0-9])")
                } else {
                    Regex("(?i)(?:^|(?<=[\\s_\\-－—\\[\\]【】()（）.,|/]))${Regex.escape(w)}(?:$|(?=[\\s_\\-－—\\[\\]【】()（）.,|/]))")
                }
            }
            result = result.replace(regex, " ")
        }
        return result.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
    }

    /** 判斷資料夾名稱是否屬於磁碟機、UUID 或系統預設目錄（推斷歌手時應跳過）。 */
    fun isIgnoredFolderSegment(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower in IGNORED_FOLDER_NAMES ||
            DRIVE_LETTER_REGEX.matches(trimmed) ||
            VOLUME_UUID_REGEX.matches(trimmed)
    }

    /** 判斷資料夾是否屬於歌庫根目錄或系統目錄邊界（推斷上層欄位時應在此停止）。 */
    fun isRootBoundaryFolder(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        return lower in ROOT_BOUNDARY_FOLDER_NAMES ||
            DRIVE_LETTER_REGEX.matches(trimmed) ||
            VOLUME_UUID_REGEX.matches(trimmed)
    }

    fun isStandaloneAudioExtension(ext: String): Boolean =
        ext.trim().lowercase(Locale.ROOT) in STANDALONE_AUDIO_EXTENSIONS

    fun splitFileExtension(fileName: String): Pair<String, String> {
        val trimmed = fileName.trim()
        val dotIdx = trimmed.lastIndexOf('.')
        return if (dotIdx > 0 && dotIdx < trimmed.length - 1) {
            val ext = trimmed.substring(dotIdx + 1).lowercase(Locale.ROOT)
            if (ext.length in 1..6 && ext.all { it.isLetterOrDigit() }) {
                trimmed.substring(0, dotIdx) to ext
            } else {
                trimmed to ""
            }
        } else {
            trimmed to ""
        }
    }
}
