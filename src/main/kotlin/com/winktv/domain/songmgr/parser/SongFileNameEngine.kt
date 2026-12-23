package com.winktv.domain.songmgr.parser

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.EmptyNameInitials
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.NameInitials
import com.winktv.domain.parser.ParseFormat
import com.winktv.domain.parser.ParsedSongName
import java.io.File
import java.util.Locale

/** 解析信心程度，供批次匯入與預覽清單（Dry Run）篩選需人工覆核之項目。 */
enum class ParseConfidence(val displayLabel: String) {
    HIGH("高信心"),
    MEDIUM("中信心（建議確認）"),
    LOW("低信心（需人工檢查）")
}

/** 單首歌曲檔名解析結果（完全解耦於 UI 與資料庫）。 */
data class SongParseResult(
    val sourcePath: String,
    val fileName: String,
    val fileFormat: String,
    val extensionSupported: Boolean,
    val songCode: String?,
    val title: String,
    val singers: List<String>,
    val singerDisplay: String,
    val language: String?,
    val singerType: String?,
    val category: String?,
    val vocalTrack: VocalTrackSetting,
    val vocalTrackSource: ChannelMapSource,
    val wordCount: Int,
    val pinyinInitial: String,
    val bopomofoInitial: String,
    val singerPinyinInitials: List<String>,
    val singerBopomofoInitials: List<String>,
    val matchedRuleId: String?,
    val matchedRuleName: String?,
    val confidence: ParseConfidence,
    val parseSucceeded: Boolean,
    val warnings: List<String> = emptyList(),
    val missingFields: Set<RuleField> = emptySet()
) {
    val needsManualReview: Boolean
        get() = !parseSucceeded || !extensionSupported || missingFields.isNotEmpty() || confidence != ParseConfidence.HIGH

    /** 轉換為現有 winKTV `ParsedSongName`，方便無縫整合掃描器與資料庫。 */
    fun toParsedSongName(defaultChannelMap: ChannelMap = ChannelMap.LEFT_VOCAL_RIGHT_ORIGINAL): ParsedSongName {
        val mappedFormat = when {
            !parseSucceeded -> ParseFormat.FALLBACK
            language != null && singerType != null -> ParseFormat.A_LANGUAGE_TYPE_ARTIST_TITLE
            else -> ParseFormat.B_ARTIST_TITLE
        }
        return ParsedSongName(
            title = title,
            artists = singers,
            language = language,
            singerType = singerType,
            wordCount = wordCount,
            performanceType = category,
            artistPinyinInitials = singerPinyinInitials,
            artistBopomofoInitials = singerBopomofoInitials,
            channelMap = vocalTrack.toChannelMap(defaultChannelMap),
            channelMapSource = vocalTrackSource,
            pinyinInitial = pinyinInitial,
            bopomofoInitial = bopomofoInitial,
            format = mappedFormat,
            parseSucceeded = parseSucceeded,
            songCode = songCode
        )
    }
}

/** 批次預覽解析摘要統計。 */
data class BatchParsePreview(
    val items: List<SongParseResult>,
    val totalCount: Int,
    val succeededCount: Int,
    val highConfidenceCount: Int,
    val mediumConfidenceCount: Int,
    val lowConfidenceCount: Int,
    val unsupportedExtensionCount: Int,
    val ruleHitCounts: Map<String, Int>
)

/**
 * Modern SongMgr 彈性檔名解析引擎。
 * 支援多條優先權規則（簡易範本／正規表達式）、資料夾路徑解析、括號中繼資訊萃取與 OpenCC 簡繁轉換。
 */
class SongFileNameEngine(
    profile: ParsingProfile = ParsingProfile.default(),
    private val initials: NameInitials = EmptyNameInitials,
    private val scriptConverter: ChineseScriptConverter = OpenCcScriptConverter()
) {
    val profile: ParsingProfile = profile.normalized()

    private val compiledRules: List<CompiledRule> = this.profile.rules
        .filter { it.enabled }
        .sortedBy { it.priority }
        .mapNotNull { rule ->
            val validation = RuleValidator.validate(rule)
            if (!validation.valid) null else runCatching { TemplateRuleCompiler.compile(rule) }.getOrNull()
        }

    fun parse(file: File, rootDir: File? = null): SongParseResult =
        parse(file.absolutePath, parentPath = null, rootPath = rootDir?.absolutePath)

    fun parse(
        fileNameOrPath: String,
        parentPath: String? = null,
        rootPath: String? = null
    ): SongParseResult {
        val trimmedInput = fileNameOrPath.trim()
        val hasSeparator = trimmedInput.contains('/') || trimmedInput.contains('\\')
        val normalizedSlash = trimmedInput.replace('\\', '/')
        val fileName = if (hasSeparator) normalizedSlash.substringAfterLast('/') else trimmedInput
        val extractedParent = if (hasSeparator) normalizedSlash.substringBeforeLast('/', "") else ""
        val effectiveParent = parentPath?.takeIf { it.isNotBlank() } ?: extractedParent.ifBlank { null }
        val sourcePath = when {
            hasSeparator -> trimmedInput
            !effectiveParent.isNullOrBlank() -> "${effectiveParent.trimEnd('/', '\\')}${File.separator}$fileName"
            else -> fileName
        }

        return parseWithCompiledRules(
            compiledList = compiledRules,
            sourcePath = sourcePath,
            fileName = fileName,
            parentPath = effectiveParent,
            rootPath = rootPath
        )
    }

    fun parseBatch(paths: List<String>, rootPath: String? = null): BatchParsePreview {
        val results = paths.map { parse(it, parentPath = null, rootPath = rootPath) }
        val hits = LinkedHashMap<String, Int>()
        for (r in results) {
            val key = r.matchedRuleName ?: "未命中規則（Fallback）"
            hits[key] = (hits[key] ?: 0) + 1
        }
        return BatchParsePreview(
            items = results,
            totalCount = results.size,
            succeededCount = results.count { it.parseSucceeded },
            highConfidenceCount = results.count { it.confidence == ParseConfidence.HIGH },
            mediumConfidenceCount = results.count { it.confidence == ParseConfidence.MEDIUM },
            lowConfidenceCount = results.count { it.confidence == ParseConfidence.LOW },
            unsupportedExtensionCount = results.count { !it.extensionSupported },
            ruleHitCounts = hits
        )
    }

    /** 單獨測試一條使用者編輯中的規則，於大量範例檔名上即時驗證結果。 */
    fun testRule(rule: ParsingRule, samplePaths: List<String>, rootPath: String? = null): List<SongParseResult> {
        val validation = RuleValidator.validate(rule)
        if (!validation.valid) {
            return samplePaths.map { path ->
                val fileName = path.replace('\\', '/').substringAfterLast('/')
                val (stem, ext) = TagNormalizer.splitFileExtension(fileName)
                SongParseResult(
                    sourcePath = path,
                    fileName = fileName,
                    fileFormat = ext,
                    extensionSupported = ext in profile.allowedExtensions,
                    songCode = null,
                    title = stem.ifBlank { fileName },
                    singers = listOf(UNKNOWN_SINGER),
                    singerDisplay = UNKNOWN_SINGER,
                    language = null,
                    singerType = null,
                    category = null,
                    vocalTrack = profile.defaultVocalTrack,
                    vocalTrackSource = ChannelMapSource.DEFAULT,
                    wordCount = FileNameParser.countWords(stem),
                    pinyinInitial = "",
                    bopomofoInitial = "",
                    singerPinyinInitials = listOf(""),
                    singerBopomofoInitials = listOf(""),
                    matchedRuleId = null,
                    matchedRuleName = null,
                    confidence = ParseConfidence.LOW,
                    parseSucceeded = false,
                    warnings = validation.errors
                )
            }
        }
        val compiled = TemplateRuleCompiler.compile(rule)
        return samplePaths.map { path ->
            val trimmed = path.trim()
            val hasSep = trimmed.contains('/') || trimmed.contains('\\')
            val norm = trimmed.replace('\\', '/')
            val fileName = if (hasSep) norm.substringAfterLast('/') else trimmed
            val parent = if (hasSep) norm.substringBeforeLast('/', "").ifBlank { null } else null
            parseWithCompiledRules(listOf(compiled), trimmed, fileName, parent, rootPath)
        }
    }

    private fun parseWithCompiledRules(
        compiledList: List<CompiledRule>,
        sourcePath: String,
        fileName: String,
        parentPath: String?,
        rootPath: String?
    ): SongParseResult {
        val warnings = ArrayList<String>()
        val (stem, fileFormat) = TagNormalizer.splitFileExtension(fileName)
        val extensionSupported = fileFormat.isNotEmpty() && fileFormat in profile.allowedExtensions
        if (fileFormat.isEmpty()) {
            warnings.add("檔案缺少副檔名")
        } else if (!extensionSupported) {
            warnings.add("副檔名「.$fileFormat」不在支援白名單中")
        }

        val isStandaloneAudio = TagNormalizer.isStandaloneAudioExtension(fileFormat)
        val bracketMeta = TagNormalizer.extractBracketMetadata(stem, profile.noiseWords)
        val parentSegments = extractRelativeParentSegments(parentPath, rootPath)
        val folderGuess = inferFromParentSegments(parentSegments)

        var matchedCandidate: RuleMatchCandidate? = null
        for (compiled in compiledList) {
            val candidate = tryMatchRule(compiled, stem, bracketMeta, parentSegments)
            if (candidate != null) {
                matchedCandidate = candidate
                break
            }
        }

        if (matchedCandidate == null) {
            // Fallback：無法匹配任何規則
            val fallbackRawTitle = cleanFieldText(
                TagNormalizer.removeNoiseWords(bracketMeta.cleanedBody, profile.noiseWords)
            ).ifBlank { stem.ifBlank { fileName } }
            val fallbackTitle = convertText(fallbackRawTitle)
            val rawSingers = if (folderGuess.singer != null) {
                TagNormalizer.splitSingers(folderGuess.singer)
            } else {
                listOf(UNKNOWN_SINGER)
            }
            val singers = convertSingers(rawSingers)
            val resolvedLanguage = normalizeLanguageForMode(bracketMeta.language ?: folderGuess.language)
            val resolvedSingerType = resolveSingerType(
                explicitType = bracketMeta.singerType ?: folderGuess.singerType,
                singerCount = singers.size,
                hasUnknownSinger = singers == listOf(UNKNOWN_SINGER)
            )
            val resolvedCategory = bracketMeta.versionNote?.let { convertVersionForMode(it) }
            val (vocalTrack, vocalSource) = resolveVocalTrack(
                ruleVocal = VocalTrackSetting.UNSPECIFIED,
                bracketVocal = bracketMeta.vocalTrack,
                isStandaloneAudio = isStandaloneAudio
            )
            val wordCount = bracketMeta.wordCount ?: FileNameParser.countWords(fallbackTitle)
            warnings.add("未符合任何啟用中的檔名規則，已使用預設推測結果")

            return buildResult(
                sourcePath = sourcePath,
                fileName = fileName,
                fileFormat = fileFormat,
                extensionSupported = extensionSupported,
                songCode = bracketMeta.songCode,
                title = fallbackTitle,
                singers = singers,
                language = resolvedLanguage,
                singerType = resolvedSingerType,
                category = resolvedCategory,
                vocalTrack = vocalTrack,
                vocalTrackSource = vocalSource,
                wordCount = wordCount,
                matchedRuleId = null,
                matchedRuleName = null,
                confidence = ParseConfidence.LOW,
                parseSucceeded = false,
                warnings = warnings
            )
        }

        val finalTitle = convertText(matchedCandidate.title)
        val rawSingers = when {
            matchedCandidate.singers.isNotEmpty() -> matchedCandidate.singers
            profile.enrichFromParentFolders && folderGuess.singer != null -> TagNormalizer.splitSingers(folderGuess.singer)
            else -> listOf(UNKNOWN_SINGER)
        }
        val finalSingers = convertSingers(rawSingers)
        val hasUnknownSinger = finalSingers.size == 1 && finalSingers[0] == UNKNOWN_SINGER
        if (hasUnknownSinger) {
            warnings.add("未能從檔名或資料夾解析出歌手名稱")
        }

        val rawLang = matchedCandidate.language
            ?: bracketMeta.language
            ?: if (profile.enrichFromParentFolders) folderGuess.language else null
        val finalLanguage = normalizeLanguageForMode(rawLang)

        val rawType = matchedCandidate.singerType
            ?: bracketMeta.singerType
            ?: if (profile.enrichFromParentFolders) folderGuess.singerType else null
        val finalSingerType = resolveSingerType(rawType, finalSingers.size, hasUnknownSinger)

        val rawCategory = matchedCandidate.versionNote ?: bracketMeta.versionNote
        val finalCategory = rawCategory?.let { convertVersionForMode(it) }

        val finalCode = matchedCandidate.songCode ?: bracketMeta.songCode
        if (finalCode != null && finalCode.length != profile.songCodeDigits) {
            warnings.add("歌曲編號「$finalCode」為 ${finalCode.length} 碼，與設定的 ${profile.songCodeDigits} 碼不同")
        }

        val (vocalTrack, vocalSource) = resolveVocalTrack(
            ruleVocal = matchedCandidate.vocalTrack,
            bracketVocal = bracketMeta.vocalTrack,
            isStandaloneAudio = isStandaloneAudio
        )
        val wordCount = bracketMeta.wordCount
            ?: matchedCandidate.wordCount
            ?: FileNameParser.countWords(finalTitle)

        val confidence = if (hasUnknownSinger) ParseConfidence.MEDIUM else ParseConfidence.HIGH

        return buildResult(
            sourcePath = sourcePath,
            fileName = fileName,
            fileFormat = fileFormat,
            extensionSupported = extensionSupported,
            songCode = finalCode,
            title = finalTitle,
            singers = finalSingers,
            language = finalLanguage,
            singerType = finalSingerType,
            category = finalCategory,
            vocalTrack = vocalTrack,
            vocalTrackSource = vocalSource,
            wordCount = wordCount,
            matchedRuleId = matchedCandidate.rule.id,
            matchedRuleName = matchedCandidate.rule.name,
            confidence = confidence,
            parseSucceeded = true,
            warnings = warnings
        )
    }

    private fun tryMatchRule(
        compiled: CompiledRule,
        rawStem: String,
        bracketMeta: BracketExtractionResult,
        parentSegments: List<String>
    ): RuleMatchCandidate? {
        val rule = compiled.rule
        val preparedStem = prepareStemForRule(rule, rawStem, bracketMeta.cleanedBody)
        if (preparedStem.isBlank()) return null

        val match: MatchResult = when (rule.target) {
            RuleTarget.FILENAME -> compiled.regex.matchEntire(preparedStem) ?: return null
            RuleTarget.RELATIVE_PATH -> matchRelativePath(compiled, parentSegments, preparedStem) ?: return null
        }

        var songCode: String? = null
        var language: String? = null
        var singerType: String? = null
        var rawSinger: String? = null
        var rawTitle: String? = null
        var rawVersion: String? = null
        var wordCount: Int? = null
        var vocalTrack = VocalTrackSetting.UNSPECIFIED

        for ((groupName, field) in compiled.groupMapping) {
            val captured = match.groups[groupName]?.value?.trim() ?: continue
            when (field) {
                RuleField.CODE -> {
                    val digitsOnly = captured.trim()
                    if (!CODE_DIGITS_REGEX.matches(digitsOnly)) return null
                    songCode = digitsOnly
                }
                RuleField.LANGUAGE -> {
                    val norm = TagNormalizer.normalizeLanguage(captured) ?: return null
                    language = norm
                }
                RuleField.SINGER_TYPE -> {
                    val norm = TagNormalizer.normalizeSingerType(captured) ?: return null
                    singerType = norm
                }
                RuleField.SINGER -> {
                    val cleaned = cleanFieldText(captured)
                    if (cleaned.isBlank()) return null
                    if (rule.target == RuleTarget.RELATIVE_PATH && !isPlausibleFolderSinger(cleaned)) {
                        return null
                    }
                    rawSinger = cleaned
                }
                RuleField.TITLE -> {
                    val cleaned = cleanFieldText(captured)
                    if (cleaned.isBlank()) return null
                    rawTitle = cleaned
                }
                RuleField.VERSION -> {
                    val cleaned = cleanFieldText(captured)
                    if (cleaned.isNotBlank()) {
                        rawVersion = TagNormalizer.normalizeVersionNote(cleaned) ?: cleaned
                    }
                }
                RuleField.WORD_COUNT -> {
                    val wc = TagNormalizer.parseWordCount(captured) ?: return null
                    wordCount = wc
                }
                RuleField.VOCAL -> {
                    val vocal = TagNormalizer.extractVocalTrack(captured)
                    if (vocal == VocalTrackSetting.UNSPECIFIED) return null
                    vocalTrack = vocal
                }
                RuleField.IGNORE -> Unit
            }
        }

        val finalTitle = rawTitle ?: return null
        val singers = if (rawSinger != null) TagNormalizer.splitSingers(rawSinger) else emptyList()

        return RuleMatchCandidate(
            rule = rule,
            songCode = songCode,
            title = finalTitle,
            singers = singers,
            language = language,
            singerType = singerType,
            versionNote = rawVersion,
            wordCount = wordCount,
            vocalTrack = vocalTrack
        )
    }

    private fun prepareStemForRule(rule: ParsingRule, rawStem: String, bracketCleaned: String): String {
        val base = if (rule.stripBracketsBeforeMatch) bracketCleaned else rawStem
        return if (rule.stripNoiseWordsBeforeMatch) {
            TagNormalizer.removeNoiseWords(base, profile.noiseWords)
        } else {
            base.trim()
        }
    }

    private fun matchRelativePath(
        compiled: CompiledRule,
        parentSegments: List<String>,
        preparedStem: String
    ): MatchResult? {
        if (parentSegments.isEmpty()) return null
        val allSegments = parentSegments + preparedStem
        if (compiled.rule.kind == RuleKind.TEMPLATE) {
            val expectedSegCount = compiled.rule.pattern.split('/').size
            if (allSegments.size < expectedSegCount) return null
            val candidate = allSegments.takeLast(expectedSegCount).joinToString("/")
            return compiled.regex.matchEntire(candidate)
        }
        val fullRelative = allSegments.joinToString("/")
        return compiled.regex.matchEntire(fullRelative) ?: compiled.regex.find(fullRelative)
    }

    private fun extractRelativeParentSegments(parentPath: String?, rootPath: String?): List<String> {
        if (parentPath.isNullOrBlank()) return emptyList()
        val parentSegs = parentPath.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (rootPath.isNullOrBlank()) return parentSegs
        val rootSegs = rootPath.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (rootSegs.isEmpty() || parentSegs.size < rootSegs.size) return parentSegs
        val matchesPrefix = rootSegs.indices.all { i -> parentSegs[i].equals(rootSegs[i], ignoreCase = true) }
        return if (matchesPrefix) parentSegs.drop(rootSegs.size) else parentSegs
    }

    private fun inferFromParentSegments(segments: List<String>): FolderInference {
        var language: String? = null
        var singerType: String? = null
        var singer: String? = null

        for (segment in segments.asReversed()) {
            if (TagNormalizer.isRootBoundaryFolder(segment)) {
                break
            }
            val lang = TagNormalizer.normalizeLanguage(segment)
            if (lang != null) {
                if (language == null) language = lang
                continue
            }
            val type = TagNormalizer.normalizeSingerType(segment)
            if (type != null) {
                if (singerType == null) singerType = type
                continue
            }
            if (singer == null && !TagNormalizer.isIgnoredFolderSegment(segment)) {
                singer = segment
            }
        }
        return FolderInference(language = language, singerType = singerType, singer = singer)
    }

    private fun isPlausibleFolderSinger(segment: String): Boolean {
        if (TagNormalizer.isIgnoredFolderSegment(segment)) return false
        if (TagNormalizer.normalizeLanguage(segment) != null) return false
        if (TagNormalizer.normalizeSingerType(segment) != null) return false
        return true
    }

    private fun resolveVocalTrack(
        ruleVocal: VocalTrackSetting,
        bracketVocal: VocalTrackSetting,
        isStandaloneAudio: Boolean
    ): Pair<VocalTrackSetting, ChannelMapSource> = when {
        ruleVocal != VocalTrackSetting.UNSPECIFIED -> ruleVocal to ChannelMapSource.FILENAME
        bracketVocal != VocalTrackSetting.UNSPECIFIED -> bracketVocal to ChannelMapSource.FILENAME
        isStandaloneAudio -> VocalTrackSetting.STEREO_VOCAL_CANCEL to ChannelMapSource.FILENAME
        else -> profile.defaultVocalTrack to ChannelMapSource.DEFAULT
    }

    private fun resolveSingerType(explicitType: String?, singerCount: Int, hasUnknownSinger: Boolean): String? {
        val raw = explicitType ?: if (!hasUnknownSinger && singerCount > 1) "合唱" else null
        return raw?.let { normalizeSingerTypeForMode(it) }
    }

    private fun convertText(text: String): String =
        scriptConverter.convert(text, profile.scriptConversionMode)

    private fun convertSingers(singers: List<String>): List<String> =
        singers.map { convertText(it).trim() }.filter { it.isNotEmpty() }.distinct()

    private fun normalizeLanguageForMode(language: String?): String? {
        if (language == null) return null
        return if (profile.scriptConversionMode == ScriptConversionMode.TO_SIMPLIFIED) {
            scriptConverter.convert(language, ScriptConversionMode.TO_SIMPLIFIED)
        } else {
            // 維持台灣標準語系標籤（例如避免「台語」被轉為「臺語」造成分類分裂）
            TagNormalizer.normalizeLanguage(language) ?: convertText(language)
        }
    }

    private fun normalizeSingerTypeForMode(type: String): String {
        return if (profile.scriptConversionMode == ScriptConversionMode.TO_SIMPLIFIED) {
            scriptConverter.convert(type, ScriptConversionMode.TO_SIMPLIFIED)
        } else {
            TagNormalizer.normalizeSingerType(type) ?: convertText(type)
        }
    }

    private fun convertVersionForMode(version: String): String =
        when (profile.scriptConversionMode) {
            ScriptConversionMode.TO_SIMPLIFIED -> scriptConverter.convert(version, ScriptConversionMode.TO_SIMPLIFIED)
            ScriptConversionMode.NONE -> version
            ScriptConversionMode.TO_TRADITIONAL, ScriptConversionMode.TO_TRADITIONAL_TW -> {
                TagNormalizer.normalizeVersionNote(version) ?: convertText(version)
            }
        }

    private fun buildResult(
        sourcePath: String,
        fileName: String,
        fileFormat: String,
        extensionSupported: Boolean,
        songCode: String?,
        title: String,
        singers: List<String>,
        language: String?,
        singerType: String?,
        category: String?,
        vocalTrack: VocalTrackSetting,
        vocalTrackSource: ChannelMapSource,
        wordCount: Int,
        matchedRuleId: String?,
        matchedRuleName: String?,
        confidence: ParseConfidence,
        parseSucceeded: Boolean,
        warnings: List<String>
    ): SongParseResult {
        val cleanSingers = singers.ifEmpty { listOf(UNKNOWN_SINGER) }
        val singerDisplay = cleanSingers.joinToString(" & ")
        val missingFields = LinkedHashSet<RuleField>().apply {
            if (title.isBlank()) add(RuleField.TITLE)
            if (cleanSingers.isEmpty() || (cleanSingers.size == 1 && cleanSingers[0] == UNKNOWN_SINGER)) {
                add(RuleField.SINGER)
            }
            if (language.isNullOrBlank()) add(RuleField.LANGUAGE)
        }
        return SongParseResult(
            sourcePath = sourcePath,
            fileName = fileName,
            fileFormat = fileFormat,
            extensionSupported = extensionSupported,
            songCode = songCode,
            title = title,
            singers = cleanSingers,
            singerDisplay = singerDisplay,
            language = language,
            singerType = singerType,
            category = category,
            vocalTrack = vocalTrack,
            vocalTrackSource = vocalTrackSource,
            wordCount = wordCount,
            pinyinInitial = initials.pinyin(title),
            bopomofoInitial = initials.bopomofo(title),
            singerPinyinInitials = cleanSingers.map { initials.pinyin(it) },
            singerBopomofoInitials = cleanSingers.map { initials.bopomofo(it) },
            matchedRuleId = matchedRuleId,
            matchedRuleName = matchedRuleName,
            confidence = confidence,
            parseSucceeded = parseSucceeded,
            warnings = warnings,
            missingFields = missingFields
        )
    }

    private fun cleanFieldText(raw: String): String =
        raw.trim().trim('_', '＿', '-', '－', '—', '–', ' ')

    private data class RuleMatchCandidate(
        val rule: ParsingRule,
        val songCode: String?,
        val title: String,
        val singers: List<String>,
        val language: String?,
        val singerType: String?,
        val versionNote: String?,
        val wordCount: Int?,
        val vocalTrack: VocalTrackSetting
    )

    private data class FolderInference(
        val language: String?,
        val singerType: String?,
        val singer: String?
    )

    companion object {
        const val UNKNOWN_SINGER = "未知"
        private val CODE_DIGITS_REGEX = Regex("^\\d{1,6}$")
    }
}
