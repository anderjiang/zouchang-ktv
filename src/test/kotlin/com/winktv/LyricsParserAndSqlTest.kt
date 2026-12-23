package com.winktv

import com.winktv.data.db.SqlQueryEscaper
import com.winktv.domain.scan.LyricsParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.Charset

class LyricsParserAndSqlTest {
    @Test
    fun parsesLrcWithInterludeClearLineAndBinarySearch() {
        val lrc = """
            [00:10.50]第一句歌詞
            [00:20.00]
            [00:35.250]第二句歌詞
        """.trimIndent()
        val lines = LyricsParser.parseLrc(lrc)
        assertEquals(3, lines.size)
        assertNull(LyricsParser.findLineAt(lines, 5_000L))
        assertEquals("第一句歌詞", LyricsParser.findLineAt(lines, 15_000L)?.text)
        assertEquals("", LyricsParser.findLineAt(lines, 25_000L)?.text)
        assertEquals("第二句歌詞", LyricsParser.findLineAt(lines, 40_000L)?.text)
    }

    @Test
    fun parsesSrtAndAssSubtitles() {
        val srt = """
            1
            00:00:05,100 --> 00:00:08,000
            <i>Hello</i> World
        """.trimIndent()
        val srtLines = LyricsParser.parseSrt(srt)
        assertEquals(1, srtLines.size)
        assertEquals(5100L, srtLines[0].startMs)
        assertEquals("Hello World", srtLines[0].text)

        val ass = "Dialogue: 0,0:01:02.50,0:01:05.00,Default,,0,0,0,,{\\fs30}第一行\\N第二行"
        val assLines = LyricsParser.parseAss(ass)
        assertEquals(1, assLines.size)
        assertEquals(62_500L, assLines[0].startMs)
        assertEquals("第一行 第二行", assLines[0].text)
    }

    @Test
    fun decodesUtf8BomAndBig5() {
        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "繁體歌詞".toByteArray(Charsets.UTF_8)
        assertEquals("繁體歌詞", LyricsParser.decodeText(bomBytes))

        val big5 = Charset.forName("Big5")
        val big5Bytes = "繁體中文歌詞".toByteArray(big5)
        assertEquals("繁體中文歌詞", LyricsParser.decodeText(big5Bytes))
    }

    @Test
    fun escapesSqlWildcards() {
        assertEquals("", SqlQueryEscaper.toLikePattern("   "))
        assertEquals("%a\\%b\\_c\\\\d%", SqlQueryEscaper.toLikePattern(" a%b_c\\d "))
    }

    @Test
    fun supportsLrcOffsetAndClearsSrtAssLinesAfterEndMs() {
        val lrcWithOffset = """
            [offset:+500]
            [00:10.50]提前半秒出現
        """.trimIndent()
        val lrcLines = LyricsParser.parseLrc(lrcWithOffset)
        assertEquals(1, lrcLines.size)
        assertEquals(10_000L, lrcLines[0].startMs)

        val srt = """
            1
            00:00:05,000 --> 00:00:08,000
            前奏後歌詞
        """.trimIndent()
        val srtLines = LyricsParser.parseSrt(srt)
        assertEquals(1, srtLines.size)
        assertEquals(8_000L, srtLines[0].endMs)
        assertEquals("前奏後歌詞", LyricsParser.findLineAt(srtLines, 6_000L)?.text)
        assertNull(LyricsParser.findLineAt(srtLines, 8_500L))

        val ass = "Dialogue: 0,0:00:10.00,0:00:12.50,Default,,0,0,0,,間奏前字幕"
        val assLines = LyricsParser.parseAss(ass)
        assertEquals(1, assLines.size)
        assertEquals(12_500L, assLines[0].endMs)
        assertEquals("間奏前字幕", LyricsParser.findLineAt(assLines, 11_000L)?.text)
        assertNull(LyricsParser.findLineAt(assLines, 13_000L))
    }
}
