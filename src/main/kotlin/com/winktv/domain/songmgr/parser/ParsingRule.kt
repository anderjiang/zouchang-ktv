package com.winktv.domain.songmgr.parser

import org.json.JSONArray
import org.json.JSONObject

/** 檔名解析範本支援的欄位佔位符。 */
enum class RuleField(val placeholder: String, val regexGroupName: String, val displayLabel: String) {
    CODE("code", "code", "歌曲編號"),
    LANGUAGE("language", "language", "語系"),
    SINGER_TYPE("singer_type", "singerType", "歌手類別"),
    SINGER("singer", "singer", "歌手"),
    TITLE("title", "title", "歌名"),
    VERSION("version", "version", "版本註釋"),
    WORD_COUNT("word_count", "wordCount", "字數"),
    VOCAL("vocal", "vocal", "聲道／音軌"),
    IGNORE("ignore", "ignore", "忽略欄位");

    companion object {
        fun fromPlaceholder(name: String): RuleField? =
            entries.firstOrNull { it.placeholder.equals(name.trim(), ignoreCase = true) }

        fun fromRegexGroupName(name: String): RuleField? {
            val clean = name.trim()
            if (clean.equals("ignore", ignoreCase = true) || clean.startsWith("ignore", ignoreCase = true)) {
                return IGNORE
            }
            return entries.firstOrNull {
                it.regexGroupName.equals(clean, ignoreCase = true) ||
                    it.placeholder.equals(clean, ignoreCase = true)
            }
        }
    }
}

/** 規則比對目標：純檔名（不含副檔名）或相對於歌庫根目錄之路徑（不含副檔名）。 */
enum class RuleTarget(val displayLabel: String) {
    FILENAME("僅比對檔名"),
    RELATIVE_PATH("比對資料夾與檔名路徑");

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: RuleTarget = FILENAME): RuleTarget =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw.trim())
            } catch (_: Exception) {
                fallback
            }
    }
}

/** 規則撰寫方式：簡易佔位符範本或進階正規表達式。 */
enum class RuleKind(val displayLabel: String) {
    TEMPLATE("簡易範本"),
    REGEX("正規表達式");

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: RuleKind = TEMPLATE): RuleKind =
            try {
                if (raw.isNullOrBlank()) fallback else valueOf(raw.trim())
            } catch (_: Exception) {
                fallback
            }
    }
}

/** 單條彈性檔名解析規則定義。 */
data class ParsingRule(
    val id: String,
    val name: String,
    val description: String = "",
    val kind: RuleKind = RuleKind.TEMPLATE,
    val target: RuleTarget = RuleTarget.FILENAME,
    val pattern: String,
    val enabled: Boolean = true,
    val priority: Int = 100,
    val stripBracketsBeforeMatch: Boolean = true,
    val stripNoiseWordsBeforeMatch: Boolean = true
)

/** 規則驗證結果，提供使用者設定與測試規則時即時除錯。 */
data class RuleValidationResult(
    val valid: Boolean,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
)

/** 已編譯之規則與內部群組對應表。 */
data class CompiledRule(
    val rule: ParsingRule,
    val regex: Regex,
    val groupMapping: Map<String, RuleField>
)

/** 將 `ParsingRule` 編譯為可執行的正規表達式與群組映射。 */
object TemplateRuleCompiler {

    private sealed class Token {
        data class FieldToken(val field: RuleField) : Token()
        data class LiteralToken(val text: String) : Token()
    }

    private val NAMED_GROUP_REGEX = Regex("\\(\\?<([A-Za-z][A-Za-z0-9_]*)>")
    private val NESTED_QUANTIFIER_REGEX = Regex("\\([^)]*[+*]\\)[+*?]|\\([^)]*[+*]\\)\\{")
    private const val MAX_CUSTOM_REGEX_LENGTH = 256

    fun compile(rule: ParsingRule): CompiledRule {
        return when (rule.kind) {
            RuleKind.TEMPLATE -> compileTemplate(rule)
            RuleKind.REGEX -> compileRawRegex(rule)
        }
    }

    private fun compileRawRegex(rule: ParsingRule): CompiledRule {
        require(rule.pattern.length <= MAX_CUSTOM_REGEX_LENGTH && !NESTED_QUANTIFIER_REGEX.containsMatchIn(rule.pattern)) {
            "正則表達式過長或包含高風險巢狀量詞（最多 $MAX_CUSTOM_REGEX_LENGTH 字元）"
        }
        val regex = Regex(rule.pattern)
        val mapping = LinkedHashMap<String, RuleField>()
        for (m in NAMED_GROUP_REGEX.findAll(rule.pattern)) {
            val gName = m.groupValues[1]
            val field = RuleField.fromRegexGroupName(gName)
            if (field != null) {
                mapping[gName] = field
            }
        }
        return CompiledRule(rule, regex, mapping)
    }

    private fun compileTemplate(rule: ParsingRule): CompiledRule {
        val tokens = tokenizeTemplate(rule.pattern)
        val groupMapping = LinkedHashMap<String, RuleField>()
        val sb = StringBuilder("^")
        var groupIndex = 0

        for (i in tokens.indices) {
            val token = tokens[i]
            when (token) {
                is Token.FieldToken -> {
                    val groupName = "g${groupIndex++}"
                    groupMapping[groupName] = token.field
                    val nextToken = tokens.getOrNull(i + 1)
                    val isLastToken = i == tokens.lastIndex
                    val hasMoreFields = tokens.drop(i + 1).any { it is Token.FieldToken }
                    val expr = fieldCapturePattern(
                        field = token.field,
                        target = rule.target,
                        nextLiteral = (nextToken as? Token.LiteralToken)?.text,
                        isLastToken = isLastToken,
                        hasMoreFields = hasMoreFields
                    )
                    sb.append("(?<").append(groupName).append('>').append(expr).append(')')
                }
                is Token.LiteralToken -> {
                    sb.append(compileLiteral(token.text))
                }
            }
        }

        sb.append('$')
        return CompiledRule(rule, Regex(sb.toString()), groupMapping)
    }

    private fun fieldCapturePattern(
        field: RuleField,
        target: RuleTarget,
        nextLiteral: String?,
        isLastToken: Boolean,
        hasMoreFields: Boolean
    ): String {
        if (field == RuleField.CODE) return "\\d{1,6}"
        if (field == RuleField.WORD_COUNT) return "\\d{1,2}\\s*字?"

        if (target == RuleTarget.RELATIVE_PATH) {
            return if (isLastToken || !hasMoreFields && nextLiteral == null) {
                "[^/]+"
            } else {
                "[^/]+?"
            }
        }

        val firstNextChar = nextLiteral?.firstOrNull()
        return when {
            firstNextChar == ']' || firstNextChar == '】' -> "[^\\[\\]【】]+?"
            firstNextChar == ')' || firstNextChar == '）' -> "[^()（）]+?"
            isLastToken -> ".+"
            !hasMoreFields && nextLiteral == null -> ".+"
            else -> ".+?"
        }
    }

    private fun compileLiteral(literal: String): String {
        val sb = StringBuilder()
        var idx = 0
        while (idx < literal.length) {
            // 優先偵測帶空白的連字號（例如 " - "），避免把 "A-Lin - 晴天" 誤切在 A-Lin 中間
            if (literal[idx] == ' ' || literal[idx] == '\t') {
                var wsEnd = idx
                while (wsEnd < literal.length && (literal[wsEnd] == ' ' || literal[wsEnd] == '\t')) {
                    wsEnd++
                }
                if (wsEnd < literal.length && literal[wsEnd] in charArrayOf('-', '－', '—', '–')) {
                    var afterWs = wsEnd + 1
                    while (afterWs < literal.length && (literal[afterWs] == ' ' || literal[afterWs] == '\t')) {
                        afterWs++
                    }
                    if (afterWs > wsEnd + 1) {
                        sb.append("\\s+[-－—–]\\s+")
                        idx = afterWs
                        continue
                    }
                }
                sb.append("\\s+")
                idx = wsEnd
                continue
            }

            val ch = literal[idx]
            when (ch) {
                '_' -> sb.append("[_＿]")
                '-', '－', '—', '–' -> sb.append("\\s*[-－—–]\\s*")
                '/' -> sb.append('/')
                '[' -> sb.append("[\\[【]")
                ']' -> sb.append("[\\]】]")
                '(' -> sb.append("[(（]")
                ')' -> sb.append("[)）]")
                '|' -> sb.append("\\s*[|｜]\\s*")
                '.' -> {
                    if (idx + 1 < literal.length && literal[idx + 1] == ' ') {
                        sb.append("\\.\\s*")
                        idx++
                    } else {
                        sb.append("\\.")
                    }
                }
                else -> sb.append(Regex.escape(ch.toString()))
            }
            idx++
        }
        return sb.toString()
    }

    private fun tokenizeTemplate(pattern: String): List<Token> {
        val tokens = ArrayList<Token>()
        var idx = 0
        while (idx < pattern.length) {
            val open = pattern.indexOf('{', idx)
            if (open < 0) {
                val tail = pattern.substring(idx)
                if (tail.isNotEmpty()) tokens.add(Token.LiteralToken(tail))
                break
            }
            if (open > idx) {
                tokens.add(Token.LiteralToken(pattern.substring(idx, open)))
            }
            val close = pattern.indexOf('}', open + 1)
            require(close >= 0) { "範本語法錯誤：缺少成對的 '}'。" }
            val name = pattern.substring(open + 1, close).trim()
            val field = RuleField.fromPlaceholder(name)
                ?: throw IllegalArgumentException("未知的範本佔位符：{$name}")
            tokens.add(Token.FieldToken(field))
            idx = close + 1
        }
        return tokens
    }
}

/** 規則驗證器，回傳繁體中文錯誤與建議訊息。 */
object RuleValidator {

    private val PLACEHOLDER_REGEX = Regex("\\{([^}]*)\\}")
    private val NAMED_GROUP_REGEX = Regex("\\(\\?<([A-Za-z][A-Za-z0-9_]*)>")

    fun validate(rule: ParsingRule): RuleValidationResult {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()

        if (rule.id.isBlank()) errors.add("規則 ID 不可空白。")
        if (rule.name.isBlank()) errors.add("規則名稱不可空白。")
        if (rule.pattern.isBlank()) {
            errors.add("規則樣式（Pattern）不可空白。")
            return RuleValidationResult(false, errors, warnings)
        }

        when (rule.kind) {
            RuleKind.TEMPLATE -> validateTemplate(rule, errors, warnings)
            RuleKind.REGEX -> validateRegex(rule, errors, warnings)
        }

        if (rule.target == RuleTarget.RELATIVE_PATH && !rule.pattern.contains('/')) {
            warnings.add("此規則目標為「資料夾與檔名路徑」，但樣式中未包含 '/' 分隔資料夾。")
        }

        if (errors.isEmpty()) {
            try {
                TemplateRuleCompiler.compile(rule)
            } catch (ex: Exception) {
                errors.add("規則編譯失敗：${ex.message ?: "未知錯誤"}")
            }
        }

        return RuleValidationResult(errors.isEmpty(), errors, warnings)
    }

    private fun validateTemplate(
        rule: ParsingRule,
        errors: MutableList<String>,
        warnings: MutableList<String>
    ) {
        val pattern = rule.pattern
        var depth = 0
        for (ch in pattern) {
            if (ch == '{') {
                depth++
                if (depth > 1) {
                    errors.add("範本不支援巢狀大括號 '{'。")
                    break
                }
            } else if (ch == '}') {
                depth--
                if (depth < 0) {
                    errors.add("範本語法錯誤：出現多餘的 '}'。")
                    break
                }
            }
        }
        if (depth > 0) {
            errors.add("範本語法錯誤：缺少成對的 '}'。")
        }

        val fields = ArrayList<RuleField>()
        for (match in PLACEHOLDER_REGEX.findAll(pattern)) {
            val rawName = match.groupValues[1].trim()
            if (rawName.isEmpty()) {
                errors.add("範本中包含空的佔位符 '{}'。")
                continue
            }
            val field = RuleField.fromPlaceholder(rawName)
            if (field == null) {
                errors.add("不支援的佔位符 '{$rawName}'。可用欄位：${RuleField.entries.joinToString(", ") { "{${it.placeholder}}" }}")
            } else {
                fields.add(field)
            }
        }

        if (RuleField.TITLE !in fields) {
            errors.add("解析規則至少必須包含 {title}（歌名）欄位。")
        }
        if (RuleField.SINGER !in fields) {
            warnings.add("未指定 {singer}（歌手）欄位，將嘗試從父資料夾推斷歌手。")
        }
    }

    private fun validateRegex(
        rule: ParsingRule,
        errors: MutableList<String>,
        warnings: MutableList<String>
    ) {
        try {
            Regex(rule.pattern)
        } catch (ex: Exception) {
            errors.add("正規表達式語法錯誤：${ex.message ?: "無效的 Regex"}")
            return
        }

        val mappedFields = NAMED_GROUP_REGEX.findAll(rule.pattern)
            .mapNotNull { RuleField.fromRegexGroupName(it.groupValues[1]) }
            .toSet()

        if (RuleField.TITLE !in mappedFields) {
            errors.add("正規表達式至少必須包含 (?<title>...) 具名群組。")
        }
        if (RuleField.SINGER !in mappedFields) {
            warnings.add("未定義 (?<singer>...) 群組，將嘗試從父資料夾推斷歌手。")
        }
    }
}

/**
 * 彈性解析設定檔：儲存規則清單、簡繁轉換模式、副檔名白名單、雜訊詞與編號位數設定。
 * 可獨立序列化為 JSON 供 SQLite `settings` 資料表或設定檔儲存。
 */
data class ParsingProfile(
    val rules: List<ParsingRule> = PresetParsingRules.defaultRules(),
    val scriptConversionMode: ScriptConversionMode = ScriptConversionMode.TO_TRADITIONAL,
    val allowedExtensions: Set<String> = TagNormalizer.DEFAULT_MEDIA_EXTENSIONS,
    val noiseWords: Set<String> = TagNormalizer.DEFAULT_NOISE_WORDS,
    val defaultVocalTrack: VocalTrackSetting = VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL,
    val enrichFromParentFolders: Boolean = true,
    val songCodeDigits: Int = 5
) {
    fun normalized(): ParsingProfile {
        val digits = if (songCodeDigits == 6) 6 else 5
        val cleanExts = allowedExtensions.map { it.trim().trimStart('.').lowercase() }.filter { it.isNotEmpty() }.toSet()
        val cleanNoise = noiseWords.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return copy(
            allowedExtensions = cleanExts.ifEmpty { TagNormalizer.DEFAULT_MEDIA_EXTENSIONS },
            noiseWords = cleanNoise,
            songCodeDigits = digits
        )
    }

    fun toJson(): String {
        val clean = normalized()
        val root = JSONObject().apply {
            put("scriptConversionMode", clean.scriptConversionMode.name)
            put("allowedExtensions", JSONArray(clean.allowedExtensions.sorted()))
            put("noiseWords", JSONArray(clean.noiseWords.sorted()))
            put("defaultVocalTrack", clean.defaultVocalTrack.name)
            put("enrichFromParentFolders", clean.enrichFromParentFolders)
            put("songCodeDigits", clean.songCodeDigits)
            val rulesArray = JSONArray()
            for (rule in clean.rules) {
                rulesArray.put(
                    JSONObject().apply {
                        put("id", rule.id)
                        put("name", rule.name)
                        put("description", rule.description)
                        put("kind", rule.kind.name)
                        put("target", rule.target.name)
                        put("pattern", rule.pattern)
                        put("enabled", rule.enabled)
                        put("priority", rule.priority)
                        put("stripBracketsBeforeMatch", rule.stripBracketsBeforeMatch)
                        put("stripNoiseWordsBeforeMatch", rule.stripNoiseWordsBeforeMatch)
                    }
                )
            }
            put("rules", rulesArray)
        }
        return root.toString(2)
    }

    companion object {
        fun default(): ParsingProfile = ParsingProfile()

        fun fromJson(raw: String): ParsingProfile {
            if (raw.isBlank()) return default()
            val obj = JSONObject(raw)
            val rulesArr = obj.optJSONArray("rules")
            val rules = if (rulesArr != null) {
                buildList {
                    for (i in 0 until rulesArr.length()) {
                        val item = rulesArr.optJSONObject(i) ?: continue
                        add(
                            ParsingRule(
                                id = item.optString("id", "rule_$i"),
                                name = item.optString("name", "自訂規則 $i"),
                                description = item.optString("description", ""),
                                kind = RuleKind.fromNameOrDefault(item.optString("kind", ""), RuleKind.TEMPLATE),
                                target = RuleTarget.fromNameOrDefault(item.optString("target", ""), RuleTarget.FILENAME),
                                pattern = item.optString("pattern", ""),
                                enabled = item.optBoolean("enabled", true),
                                priority = item.optInt("priority", 100),
                                stripBracketsBeforeMatch = item.optBoolean("stripBracketsBeforeMatch", true),
                                stripNoiseWordsBeforeMatch = item.optBoolean("stripNoiseWordsBeforeMatch", true)
                            )
                        )
                    }
                }
            } else {
                PresetParsingRules.defaultRules()
            }

            return ParsingProfile(
                rules = rules,
                scriptConversionMode = ScriptConversionMode.fromNameOrDefault(
                    obj.optString("scriptConversionMode", ""),
                    ScriptConversionMode.TO_TRADITIONAL
                ),
                allowedExtensions = jsonArrayToSet(obj.optJSONArray("allowedExtensions"))
                    .ifEmpty { TagNormalizer.DEFAULT_MEDIA_EXTENSIONS },
                noiseWords = if (obj.has("noiseWords")) {
                    jsonArrayToSet(obj.optJSONArray("noiseWords"))
                } else {
                    TagNormalizer.DEFAULT_NOISE_WORDS
                },
                defaultVocalTrack = VocalTrackSetting.fromNameOrDefault(
                    obj.optString("defaultVocalTrack", ""),
                    VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL
                ),
                enrichFromParentFolders = obj.optBoolean("enrichFromParentFolders", true),
                songCodeDigits = obj.optInt("songCodeDigits", 5)
            ).normalized()
        }

        private fun jsonArrayToSet(arr: JSONArray?): Set<String> {
            if (arr == null) return emptySet()
            val set = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val value = arr.optString(i, "").trim()
                if (value.isNotEmpty()) set.add(value)
            }
            return set
        }
    }
}
