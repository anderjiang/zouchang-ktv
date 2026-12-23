package com.winktv

import com.winktv.ui.KtvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.font.FontRenderContext

class BundledFontsTest {
    @Test
    fun bundledNotoSansTcFontsLoadAndSupportAllUiGlyphs() {
        assertTrue("Expected bundled NotoSansTC fonts to load from resources", KtvTheme.isBundledFontLoaded())

        val regular = KtvTheme.font(11, bold = false)
        val bold = KtvTheme.font(18, bold = true)
        val black = KtvTheme.blackFont(30)

        val requiredSamples = listOf(
            "走唱",
            "走到哪，唱到哪",
            "編號點歌歌手語系字數排行金曲新進對唱我的收藏",
            "暫停播放切歌重唱伴唱原唱順序循環調性音量聲道左伴右原雙音軌單聲道全螢幕",
            "首頁搜尋已點歷史本機設定退出返回上一頁下一頁",
            "—×•·←→↑↓#"
        )
        for (sample in requiredSamples) {
            assertEquals("Regular missing glyph in: $sample", -1, regular.canDisplayUpTo(sample))
            assertEquals("Bold missing glyph in: $sample", -1, bold.canDisplayUpTo(sample))
            assertEquals("Black missing glyph in: $sample", -1, black.canDisplayUpTo(sample))
        }

        val frc = FontRenderContext(null, true, true)
        val maxFourCharW = bold.getStringBounds("左伴右原", frc).width
        assertTrue("Expected 18px 4-char label ($maxFourCharW) to fit in 92px button", maxFourCharW <= 88.0)
    }
}
