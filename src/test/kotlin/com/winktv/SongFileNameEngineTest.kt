package com.winktv

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.ParseFormat
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.songmgr.parser.ParseConfidence
import com.winktv.domain.songmgr.parser.ParsingProfile
import com.winktv.domain.songmgr.parser.ParsingRule
import com.winktv.domain.songmgr.parser.PresetPack
import com.winktv.domain.songmgr.parser.PresetParsingRules
import com.winktv.domain.songmgr.parser.RuleField
import com.winktv.domain.songmgr.parser.RuleKind
import com.winktv.domain.songmgr.parser.RuleTarget
import com.winktv.domain.songmgr.parser.RuleValidator
import com.winktv.domain.songmgr.parser.ScriptConversionMode
import com.winktv.domain.songmgr.parser.SongFileNameEngine
import com.winktv.domain.songmgr.parser.TagNormalizer
import com.winktv.domain.songmgr.parser.TemplateRuleCompiler
import com.winktv.domain.songmgr.parser.VocalTrackSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongFileNameEngineTest {

    private val engine = SongFileNameEngine(
        profile = ParsingProfile.default(),
        initials = TinyPinyinInitials()
    )

    @Test
    fun parsesStandardMultiColumnFormatsAndCrazyKtv() {
        // 1. 編號_語系_類別_歌手_歌名（5碼與6碼）
        val r1 = engine.parse("10023_國_男_周杰倫_晴天 [左原右伴].mpg")
        assertTrue(r1.parseSucceeded)
        assertEquals(ParseConfidence.HIGH, r1.confidence)
        assertEquals("10023", r1.songCode)
        assertEquals("國語", r1.language)
        assertEquals("男歌手", r1.singerType)
        assertEquals(listOf("周杰倫"), r1.singers)
        assertEquals("晴天", r1.title)
        assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, r1.vocalTrack)
        assertEquals(ChannelMapSource.FILENAME, r1.vocalTrackSource)
        assertEquals("mpg", r1.fileFormat)

        // 2. 6碼編號 + 連字號
        val r2 = engine.parse("100234-台語-女歌手-江蕙-家後 [原版].mkv")
        assertTrue(r2.parseSucceeded)
        assertEquals("100234", r2.songCode)
        assertEquals("台語", r2.language)
        assertEquals("女歌手", r2.singerType)
        assertEquals(listOf("江蕙"), r2.singers)
        assertEquals("家後", r2.title)
        assertEquals("原版", r2.category)
        assertTrue(r2.warnings.any { it.contains("6 碼") })

        // 3. 方括號四欄
        val r3 = engine.parse("[粵語][男][陳奕迅][浮誇].mp4")
        assertTrue(r3.parseSucceeded)
        assertEquals("粵語", r3.language)
        assertEquals("男歌手", r3.singerType)
        assertEquals(listOf("陳奕迅"), r3.singers)
        assertEquals("浮誇", r3.title)

        // 4. CrazyKTV 五欄
        val r4 = engine.parse("國語-周杰倫-七里香-3-左伴右原.mkv")
        assertTrue(r4.parseSucceeded)
        assertEquals("國語", r4.language)
        assertEquals(listOf("周杰倫"), r4.singers)
        assertEquals("七里香", r4.title)
        assertEquals(3, r4.wordCount)
        assertEquals(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL, r4.vocalTrack)

        // 5. 三欄（語系_歌手_歌名）
        val r5 = engine.parse("台語_伍佰_浪人情歌.dat")
        assertTrue(r5.parseSucceeded)
        assertEquals("台語", r5.language)
        assertEquals(listOf("伍佰"), r5.singers)
        assertEquals("浪人情歌", r5.title)
    }

    @Test
    fun parsesClassicFormatsAndPreservesHyphenatedSingers() {
        val dash = engine.parse("A-Lin - 有一種悲傷 [1080P].mp4")
        assertTrue(dash.parseSucceeded)
        assertEquals(listOf("A-Lin"), dash.singers)
        assertEquals("有一種悲傷", dash.title)

        val codedDash = engine.parse("00881 - 鄧紫棋 - 光年之外.mkv")
        assertTrue(codedDash.parseSucceeded)
        assertEquals("00881", codedDash.songCode)
        assertEquals(listOf("鄧紫棋"), codedDash.singers)
        assertEquals("光年之外", codedDash.title)

        val dotDash = engine.parse("05120.五月天 - 突然好想你.mp4")
        assertTrue(dotDash.parseSucceeded)
        assertEquals("05120", dotDash.songCode)
        assertEquals(listOf("五月天"), dotDash.singers)
        assertEquals("突然好想你", dotDash.title)

        val underscore = engine.parse("張學友_吻別.mpg")
        assertTrue(underscore.parseSucceeded)
        assertEquals(listOf("張學友"), underscore.singers)
        assertEquals("吻別", underscore.title)
    }

    @Test
    fun titleFirstPresetParsesTitleBeforeSinger() {
        val titleFirstEngine = SongFileNameEngine(
            profile = PresetParsingRules.profileFor(PresetPack.TITLE_FIRST),
            initials = TinyPinyinInitials()
        )
        val result = titleFirstEngine.parse("晴天 - 周杰倫 [國語].mp4")
        assertTrue(result.parseSucceeded)
        assertEquals("晴天", result.title)
        assertEquals(listOf("周杰倫"), result.singers)
        assertEquals("國語", result.language)
    }

    @Test
    fun supportsCustomTemplateAndRegexRules() {
        val customTemplate = ParsingRule(
            id = "custom_pipe",
            name = "管線分隔四欄",
            kind = RuleKind.TEMPLATE,
            pattern = "{code} | {singer} | {title} | {version} | {ignore}",
            priority = 1
        )
        val customRegex = ParsingRule(
            id = "custom_regex",
            name = "正則括號格式",
            kind = RuleKind.REGEX,
            pattern = "^\\[(?<code>\\d{5})\\]\\s*(?<singer>.+?)《(?<title>.+?)》$",
            priority = 2,
            stripBracketsBeforeMatch = false
        )
        val customEngine = SongFileNameEngine(
            profile = ParsingProfile(rules = listOf(customTemplate, customRegex))
        )

        val pipeRes = customEngine.parse("12345 | 五月天 | 倔強 | 演唱會 | 2024重製.mp4")
        assertTrue(pipeRes.parseSucceeded)
        assertEquals("12345", pipeRes.songCode)
        assertEquals(listOf("五月天"), pipeRes.singers)
        assertEquals("倔強", pipeRes.title)
        assertEquals("演唱會", pipeRes.category)

        val regexRes = customEngine.parse("[54321]梁靜茹《勇氣》.mkv")
        assertTrue(regexRes.parseSucceeded)
        assertEquals("54321", regexRes.songCode)
        assertEquals(listOf("梁靜茹"), regexRes.singers)
        assertEquals("勇氣", regexRes.title)
    }

    @Test
    fun validatesRulesAndReportsTraditionalChineseDiagnostics() {
        val invalidTemplate = ParsingRule(
            id = "",
            name = "",
            kind = RuleKind.TEMPLATE,
            pattern = "{singer} - {unknown_field}"
        )
        val res1 = RuleValidator.validate(invalidTemplate)
        assertFalse(res1.valid)
        assertTrue(res1.errors.any { it.contains("規則 ID") })
        assertTrue(res1.errors.any { it.contains("規則名稱") })
        assertTrue(res1.errors.any { it.contains("unknown_field") })
        assertTrue(res1.errors.any { it.contains("{title}") })

        val invalidRegex = ParsingRule(
            id = "bad_rx",
            name = "錯誤正則",
            kind = RuleKind.REGEX,
            pattern = "(?<title>.*["
        )
        val res2 = RuleValidator.validate(invalidRegex)
        assertFalse(res2.valid)
        assertTrue(res2.errors.any { it.contains("正規表達式語法錯誤") })

        val missingSlashWarning = RuleValidator.validate(
            ParsingRule(
                id = "warn_path",
                name = "缺少斜線的路徑規則",
                target = RuleTarget.RELATIVE_PATH,
                pattern = "{singer} - {title}"
            )
        )
        assertTrue(missingSlashWarning.valid)
        assertTrue(missingSlashWarning.warnings.any { it.contains("'/'") })
    }

    @Test
    fun parsesRelativeFolderPathsAndIgnoresSystemFolders() {
        val folderEngine = SongFileNameEngine(
            profile = PresetParsingRules.profileFor(PresetPack.FOLDER_STRUCTURED)
        )

        // Windows 路徑 + 根目錄裁剪
        val winRes = folderEngine.parse(
            fileNameOrPath = "D:\\KTV\\國語\\男歌手\\周杰倫\\花海.mp4",
            rootPath = "D:\\KTV"
        )
        assertTrue(winRes.parseSucceeded)
        assertEquals("國語", winRes.language)
        assertEquals("男歌手", winRes.singerType)
        assertEquals(listOf("周杰倫"), winRes.singers)
        assertEquals("花海", winRes.title)

        // Unix 路徑且無 rootPath（自動取尾段）
        val longRes = folderEngine.parse("/mnt/nas/ktv_archive/台語/江蕙/落雨聲.mkv")
        assertTrue(longRes.parseSucceeded)
        assertEquals("台語", longRes.language)
        assertEquals(listOf("江蕙"), longRes.singers)
        assertEquals("落雨聲", longRes.title)

        // 系統資料夾不應誤當成歌手
        val sysRes = folderEngine.parse("D:\\winKTV\\data\\Songs\\無名老歌.dat")
        assertFalse(sysRes.parseSucceeded)
        assertEquals(ParseConfidence.LOW, sysRes.confidence)
        assertEquals(listOf(SongFileNameEngine.UNKNOWN_SINGER), sysRes.singers)
        assertNull(sysRes.language)

        // 語系資料夾不應誤當成歌手
        val langFolderOnly = folderEngine.parse("D:\\Songs\\國語\\七里香.mp4")
        assertFalse(langFolderOnly.parseSucceeded)
        assertEquals("國語", langFolderOnly.language)
        assertEquals(listOf(SongFileNameEngine.UNKNOWN_SINGER), langFolderOnly.singers)
    }

    @Test
    fun enrichesLanguageAndSingerTypeFromParentFolders() {
        val res = engine.parse("D:\\歌庫\\粵語\\女歌手\\王菲 - 紅豆.mp4")
        assertTrue(res.parseSucceeded)
        assertEquals("粵語", res.language)
        assertEquals("女歌手", res.singerType)
        assertEquals(listOf("王菲"), res.singers)
        assertEquals("紅豆", res.title)
    }

    @Test
    fun convertsChineseScriptsViaOpenCcWithoutMutatingSourceFileName() {
        val rawPath = "D:\\Songs\\周杰伦 - 晴天 [演唱会].mp4"

        val toTrad = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.TO_TRADITIONAL)
        ).parse(rawPath)
        assertEquals("周杰伦 - 晴天 [演唱会].mp4", toTrad.fileName)
        assertEquals(rawPath, toTrad.sourcePath)
        assertEquals(listOf("周杰倫"), toTrad.singers)
        assertEquals("晴天", toTrad.title)
        assertEquals("演唱會", toTrad.category)

        val toTw = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.TO_TRADITIONAL_TW)
        ).parse("软件 - 互联网.mp4")
        assertEquals(listOf("軟體"), toTw.singers)
        assertEquals("網際網路", toTw.title)

        // 確保「台语」在 TW 模式下仍統一正規化為「台語」
        val twLang = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.TO_TRADITIONAL_TW)
        ).parse("台语_江蕙_家后.mp4")
        assertEquals("台語", twLang.language)

        val toSimp = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.TO_SIMPLIFIED)
        ).parse("張學友 - 吻別 [演唱會].mp4")
        assertEquals(listOf("张学友"), toSimp.singers)
        assertEquals("吻别", toSimp.title)
        assertEquals("演唱会", toSimp.category)

        val keepOrig = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.NONE)
        ).parse("周杰伦 - 晴天.mp4")
        assertEquals(listOf("周杰伦"), keepOrig.singers)
    }

    @Test
    fun splitsDuetSingersAndProtectsHyphenOrXInBandNames() {
        val feat = engine.parse("周杰倫 feat. 費玉清 - 千里之外.mkv")
        assertEquals(listOf("周杰倫", "費玉清"), feat.singers)
        assertEquals("合唱", feat.singerType)

        val multi = engine.parse("五月天 & 劉若英、鄧紫棋 ／ 周杰倫 - 後來.mp4")
        assertEquals(listOf("五月天", "劉若英", "鄧紫棋", "周杰倫"), multi.singers)
        assertEquals("合唱", multi.singerType)
        assertEquals(listOf("A", "B", "C"), TagNormalizer.splitSingers("A / B + C"))

        val band = engine.parse("X-Japan - Endless Rain.mkv")
        assertEquals(listOf("X-Japan"), band.singers)
        assertEquals("Endless Rain", band.title)

        val exo = engine.parse("EXO - Love Shot.mp4")
        assertEquals(listOf("EXO"), exo.singers)
    }

    @Test
    fun extractsVersionNotesAndPreservesUnknownTitleParentheses() {
        val live = engine.parse("五月天 - 倔強 [Live].mp4")
        assertEquals("倔強", live.title)
        assertEquals("演唱會", live.category)

        val dj = engine.parse("謝金燕 - 姐姐 (DJ版).mp4")
        assertEquals("姐姐", dj.title)
        assertEquals("DJ版", dj.category)

        val subtitle = engine.parse("Taylor Swift - Love Story (Taylor's Version) [1080P].mp4")
        assertEquals("Love Story (Taylor's Version)", subtitle.title)
        assertNull(subtitle.category)
    }

    @Test
    fun detectsVocalTracksAndStandaloneAudioDefault() {
        val t1 = engine.parse("周杰倫 - 晴天 [音軌1].mkv")
        assertEquals(VocalTrackSetting.TRACK_1_VOCAL, t1.vocalTrack)
        assertEquals(ChannelMapSource.FILENAME, t1.vocalTrackSource)

        val t2 = engine.parse("周杰倫 - 晴天 [Track 2].mkv")
        assertEquals(VocalTrackSetting.TRACK_2_VOCAL, t2.vocalTrack)

        val stereo = engine.parse("鄧麗君 - 月亮代表我的心.mp3")
        assertEquals(VocalTrackSetting.STEREO_VOCAL_CANCEL, stereo.vocalTrack)
        assertEquals(ChannelMapSource.FILENAME, stereo.vocalTrackSource)

        val composite = engine.parse("張惠妹 - 三天三夜 [左伴右原 1080P].mpg")
        assertEquals(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL, composite.vocalTrack)
        assertEquals("三天三夜", composite.title)
    }

    @Test
    fun warnsOnUnsupportedExtensionsAndRoundTripsJsonProfile() {
        val unsupported = engine.parse("周杰倫 - 晴天.txt")
        assertFalse(unsupported.extensionSupported)
        assertTrue(unsupported.warnings.any { it.contains("白名單") })

        val original = ParsingProfile(
            rules = PresetParsingRules.profileFor(PresetPack.TITLE_FIRST).rules,
            scriptConversionMode = ScriptConversionMode.TO_TRADITIONAL_TW,
            allowedExtensions = setOf("mp4", "mkv"),
            noiseWords = setOf("1080P", "KTV"),
            defaultVocalTrack = VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL,
            enrichFromParentFolders = false,
            songCodeDigits = 6
        )
        val restored = ParsingProfile.fromJson(original.toJson())
        assertEquals(original.scriptConversionMode, restored.scriptConversionMode)
        assertEquals(original.allowedExtensions, restored.allowedExtensions)
        assertEquals(original.noiseWords, restored.noiseWords)
        assertEquals(original.defaultVocalTrack, restored.defaultVocalTrack)
        assertEquals(original.enrichFromParentFolders, restored.enrichFromParentFolders)
        assertEquals(original.songCodeDigits, restored.songCodeDigits)
        assertEquals(original.rules.size, restored.rules.size)
        assertEquals(original.rules.map { it.id }, restored.rules.map { it.id })
    }

    @Test
    fun previewsBatchAndTestsSingleRuleAndBridgesToParsedSongName() {
        val batch = engine.parseBatch(
            listOf(
                "10023_國_男_周杰倫_晴天 [左原右伴].mpg",
                "王力宏 - 唯一.mp4",
                "無名純標題.dat",
                "bad.exe"
            )
        )
        assertEquals(4, batch.totalCount)
        assertEquals(2, batch.succeededCount)
        assertEquals(2, batch.highConfidenceCount)
        assertEquals(2, batch.lowConfidenceCount)
        assertEquals(1, batch.unsupportedExtensionCount)

        val testRule = ParsingRule(
            id = "test_only",
            name = "測試雙欄",
            pattern = "{title} - {singer}"
        )
        val tested = engine.testRule(testRule, listOf("稻香 - 周杰倫.mp4"))
        assertEquals(1, tested.size)
        assertEquals("稻香", tested[0].title)
        assertEquals(listOf("周杰倫"), tested[0].singers)

        val bridged = batch.items[0].toParsedSongName()
        assertEquals("10023", bridged.songCode)
        assertEquals("晴天", bridged.title)
        assertEquals(listOf("周杰倫"), bridged.artists)
        assertEquals(ParseFormat.A_LANGUAGE_TYPE_ARTIST_TITLE, bridged.format)
        assertEquals(ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL, bridged.channelMap)
        assertEquals("QT", bridged.pinyinInitial)
        assertEquals("ㄑㄊ", bridged.bopomofoInitial)
        assertTrue(TagNormalizer.DEFAULT_MEDIA_EXTENSIONS.contains("mp4"))
    }

    @Test
    fun parsesTenPlusWeirdAndSimplifiedFilenamesWithMissingFieldHints() {
        // 1. 歌手_歌名(台語)(左伴唱).mpg
        val c1 = engine.parse("江蕙_家後(台語)(左伴唱).mpg")
        assertTrue(c1.parseSucceeded)
        assertEquals(listOf("江蕙"), c1.singers)
        assertEquals("家後", c1.title)
        assertEquals("台語", c1.language)
        assertEquals(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL, c1.vocalTrack)
        assertFalse(c1.needsManualReview)

        // 2. 語系\歌手\歌名.mkv（Windows 反斜線資料夾結構）
        val c2 = engine.parse("D:\\KTV\\粵語\\陳奕迅\\浮誇.mkv")
        assertTrue(c2.parseSucceeded)
        assertEquals("粵語", c2.language)
        assertEquals(listOf("陳奕迅"), c2.singers)
        assertEquals("浮誇", c2.title)
        assertTrue(c2.missingFields.isEmpty())

        // 3. 簡體字＋全形底線與全形括號＋簡寫右伴唱
        val c3 = engine.parse("孙燕姿＿遇见（国语）（右伴唱）.mp4")
        assertTrue(c3.parseSucceeded)
        assertEquals(listOf("孫燕姿"), c3.singers)
        assertEquals("遇見", c3.title)
        assertEquals("國語", c3.language)
        assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, c3.vocalTrack)

        // 4. 缺語系時應正確標記 missingFields 與 needsManualReview
        val c4 = engine.parse("林俊傑 - 江南 [HD].mp4")
        assertTrue(c4.parseSucceeded)
        assertTrue(RuleField.LANGUAGE in c4.missingFields)
        assertFalse(RuleField.SINGER in c4.missingFields)
        assertTrue(c4.needsManualReview)

        // 5. 無法辨識格式（純標題）應同時標記缺歌手與缺語系
        val c5 = engine.parse("神秘老歌_1080P_KTV.dat")
        assertFalse(c5.parseSucceeded)
        assertEquals(ParseConfidence.LOW, c5.confidence)
        assertTrue(RuleField.SINGER in c5.missingFields)
        assertTrue(RuleField.LANGUAGE in c5.missingFields)
        assertTrue(c5.needsManualReview)

        // 6. 簡體合唱＋多雜訊詞＋音軌2
        val c6 = engine.parse("梁静茹 & 卢广仲 - 勇气 [高清] [4K] [音轨2].mkv")
        assertTrue(c6.parseSucceeded)
        assertEquals(listOf("梁靜茹", "盧廣仲"), c6.singers)
        assertEquals("勇氣", c6.title)
        assertEquals("合唱", c6.singerType)
        assertEquals(VocalTrackSetting.TRACK_2_VOCAL, c6.vocalTrack)

        // 7. 簡體五欄標準格式＋簡體版別註釋
        val c7 = engine.parse("20480_华语_男_张学友_吻别(演唱会).mpg")
        assertTrue(c7.parseSucceeded)
        assertEquals("20480", c7.songCode)
        assertEquals("國語", c7.language)
        assertEquals("男歌手", c7.singerType)
        assertEquals(listOf("張學友"), c7.singers)
        assertEquals("吻別", c7.title)
        assertEquals("演唱會", c7.category)

        // 8. 多重空格、全形空白與 Official 原版
        val c8 = engine.parse("周杰伦　-　七里香　[Official] [左原右伴].mp4")
        assertTrue(c8.parseSucceeded)
        assertEquals(listOf("周杰倫"), c8.singers)
        assertEquals("七里香", c8.title)
        assertEquals("原版", c8.category)
        assertEquals(VocalTrackSetting.LEFT_ORIGINAL_RIGHT_VOCAL, c8.vocalTrack)

        // 9. 含連字號歌名副標（Official原版不得誤判為 L原 聲道）
        val c9 = engine.parse("Mayday - 派對動物 (Official原版).mp4")
        assertTrue(c9.parseSucceeded)
        assertEquals(listOf("Mayday"), c9.singers)
        assertEquals("派對動物", c9.title)
        assertEquals("原版", c9.category)
        assertEquals(VocalTrackSetting.LEFT_VOCAL_RIGHT_ORIGINAL, c9.vocalTrack)

        // 10. 簡體粵語標籤＋複合方括號（台灣慣用詞模式轉換「陈慧娴」為「陳慧嫻」）
        val twEngine = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.TO_TRADITIONAL_TW)
        )
        val c10 = twEngine.parse("陈慧娴 - 千千阙歌 [粤语 消人声 1080P].vob")
        assertTrue(c10.parseSucceeded)
        assertEquals(listOf("陳慧嫻"), c10.singers)
        assertEquals("千千闕歌", c10.title)
        assertEquals("粵語", c10.language)
        assertEquals(VocalTrackSetting.STEREO_VOCAL_CANCEL, c10.vocalTrack)

        // 11. 簡體檔名但關閉轉換時應保留原簡體字
        val noConvertEngine = SongFileNameEngine(
            ParsingProfile(scriptConversionMode = ScriptConversionMode.NONE)
        )
        val c11 = noConvertEngine.parse("许巍 - 曾经的你 [国语].mp4")
        assertEquals(listOf("许巍"), c11.singers)
        assertEquals("曾经的你", c11.title)
        assertEquals("國語", c11.language)
    }

    @Test
    fun versionNotesEnforceAsciiWordBoundariesAndCompilerPreventsDotSpaceAndReDoS() {
        assertNull(TagNormalizer.normalizeVersionNote("Alive"))
        assertNull(TagNormalizer.normalizeVersionNote("Lost"))
        assertNull(TagNormalizer.normalizeVersionNote("Recover"))
        assertEquals("演唱會", TagNormalizer.normalizeVersionNote("Live"))
        assertEquals("影視原聲", TagNormalizer.normalizeVersionNote("OST"))
        assertEquals("翻唱", TagNormalizer.normalizeVersionNote("Cover"))

        val compiled = TemplateRuleCompiler.compile(
            ParsingRule(
                id = "dot_space",
                name = "點加空白範本",
                kind = RuleKind.TEMPLATE,
                pattern = "{code}. {title}"
            )
        )
        assertFalse("Must not emit duplicate \\s*\\s+", compiled.regex.pattern.contains("\\.\\s*\\s+"))

        val redosCheck = runCatching {
            TemplateRuleCompiler.compile(
                ParsingRule(
                    id = "evil_regex",
                    name = "巢狀量詞",
                    kind = RuleKind.REGEX,
                    pattern = "(?<title>(a+)+)$"
                )
            )
        }
        assertTrue(redosCheck.isFailure)
    }
}
