package com.winktv

import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.ChannelMapSource
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.ParseFormat
import com.winktv.domain.parser.TinyPinyinInitials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNameParserAndPinyinTest {
    private val parser = FileNameParser(TinyPinyinInitials())

    @Test
    fun parsesFormatAWithLeadingSongCodeAndTags() {
        val parsed = parser.parse("10023_國_男_周杰倫_晴天 [左原右伴].mpg")
        assertTrue(parsed.parseSucceeded)
        assertEquals(ParseFormat.A_LANGUAGE_TYPE_ARTIST_TITLE, parsed.format)
        assertEquals("10023", parsed.songCode)
        assertEquals("國語", parsed.language)
        assertEquals("男歌手", parsed.singerType)
        assertEquals(listOf("周杰倫"), parsed.artists)
        assertEquals("晴天", parsed.title)
        assertEquals(2, parsed.wordCount)
        assertEquals(ChannelMap.LEFT_ORIGINAL_RIGHT_VOCAL, parsed.channelMap)
        assertEquals(ChannelMapSource.FILENAME, parsed.channelMapSource)
        assertEquals("QT", parsed.pinyinInitial)
        assertEquals("ㄑㄊ", parsed.bopomofoInitial)
    }

    @Test
    fun parsesFormatBDuetAndNoiseRemoval() {
        val parsed = parser.parse("周杰倫 & 費玉清 - 千里之外 [合唱] 1080P KTV.mkv")
        assertTrue(parsed.parseSucceeded)
        assertEquals(ParseFormat.B_ARTIST_TITLE, parsed.format)
        assertEquals(listOf("周杰倫", "費玉清"), parsed.artists)
        assertEquals("千里之外", parsed.title)
        assertEquals("合唱", parsed.singerType)
        assertEquals(4, parsed.wordCount)
        assertEquals(ChannelMapSource.DEFAULT, parsed.channelMapSource)
    }

    @Test
    fun standaloneAudioDefaultsToStereoVocalCancel() {
        val parsed = parser.parse("鄧麗君 - 月亮代表我的心.mp3")
        assertTrue(parsed.parseSucceeded)
        assertEquals(ChannelMap.STEREO_VOCAL_CANCEL, parsed.channelMap)
        assertEquals(ChannelMapSource.FILENAME, parsed.channelMapSource)
    }

    @Test
    fun ignoresWindowsDriveLettersAndSongsFolderAsArtistFallback() {
        val parsed = parser.parse("無名老歌.dat", "D:\\winKTV\\data\\Songs")
        assertFalse(parsed.parseSucceeded)
        assertEquals(listOf(FileNameParser.UNKNOWN_ARTIST), parsed.artists)
        assertNull(parsed.language)
    }

    @Test
    fun countsMixedChineseAndEnglishWordsAccurately() {
        assertEquals(4, FileNameParser.countWords("告白氣球"))
        assertEquals(3, FileNameParser.countWords("Love Story Now"))
        assertEquals(4, FileNameParser.countWords("說愛你 Love"))
    }

    @Test
    fun stripsExtendedWindowsVideoExtensions() {
        for (ext in listOf("webm", "m2ts", "mts", "m4v", "rmvb", "rm", "asf", "3gp")) {
            val parsed = parser.parse("張學友 - 吻別.$ext")
            assertTrue("Expected $ext to parse", parsed.parseSucceeded)
            assertEquals("吻別", parsed.title)
            assertEquals(listOf("張學友"), parsed.artists)
        }
    }

    @Test
    fun infersArtistBeyondLanguageFolderSegment() {
        val parsed = parser.parse("七里香.mp4", "D:\\Songs\\周杰倫\\國語")
        assertFalse(parsed.parseSucceeded)
        assertEquals("國語", parsed.language)
        assertEquals(listOf("周杰倫"), parsed.artists)
    }

    @Test
    fun mapsAngEnBopomofoPreservesHyphenatedArtistAndSkipsCopyParenWordCount() {
        val initials = TinyPinyinInitials()
        assertEquals("ㄤ", initials.bopomofo("昂"))
        assertEquals("ㄣ", initials.bopomofo("恩"))

        val alin = parser.parse("A-Lin - 給我一個理由忘記 (Taylor's Version) (2).mp4")
        assertTrue(alin.parseSucceeded)
        assertEquals(listOf("A-Lin"), alin.artists)
        assertTrue(alin.title.startsWith("給我一個理由忘記"))
        assertTrue(alin.title.contains("(Taylor's Version)"))
        assertTrue("Copy suffix (2) must not force wordCount=2", alin.wordCount != 2)
    }
}
