package com.winktv

import com.winktv.domain.songmgr.idgen.SongIdExhaustedException
import com.winktv.domain.songmgr.idgen.SongIdGenerator
import com.winktv.domain.songmgr.model.LanguageCodeRange
import com.winktv.domain.songmgr.model.SongMgrSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongIdGeneratorTest {

    @Test
    fun allocatesFiveAndSixDigitCodesByLanguageRange() {
        val gen5 = SongIdGenerator(digits = 5)
        val mandarin = gen5.nextCode("國語", emptySet())
        assertEquals("10000", mandarin.code)
        assertFalse(mandarin.filledGap)

        val taiwanese = gen5.nextCode("台語", emptySet())
        assertEquals("50000", taiwanese.code)

        val english = gen5.nextCode("英文", emptySet())
        assertEquals("80000", english.code)

        val unknown = gen5.nextCode(null, emptySet())
        assertEquals("99000", unknown.code)

        val gen6 = SongIdGenerator(digits = 6, SongMgrSettings.defaultCodeRanges(6))
        val m6 = gen6.nextCode("國語", setOf("100000", "100001"))
        assertEquals("100002", m6.code)
        assertTrue(gen6.isValidCode(m6.code))
        assertFalse(gen6.isValidCode("10002"))
    }

    @Test
    fun fillsDeletedMiddleGapsBeforeIncrementingMax() {
        val gen = SongIdGenerator(digits = 5)
        val used = setOf("10000", "10001", "10003", "10005")

        val gaps = gen.findAvailableGaps("國語", used)
        assertEquals(listOf("10002", "10004"), gaps)

        val batch = gen.allocateBatch(listOf("國語", "國語", "國語"), used)
        assertEquals("10002", batch[0].code)
        assertTrue(batch[0].filledGap)

        assertEquals("10004", batch[1].code)
        assertTrue(batch[1].filledGap)

        assertEquals("10006", batch[2].code)
        assertFalse(batch[2].filledGap)
    }

    @Test
    fun throwsWhenCustomRangeIsExhausted() {
        val gen = SongIdGenerator(
            digits = 5,
            languageRanges = listOf(LanguageCodeRange("國語", 10001, 10002))
        )
        val used = setOf("10001", "10002")

        var thrown = false
        try {
            gen.nextCode("國語", used)
        } catch (ex: SongIdExhaustedException) {
            thrown = true
            assertTrue(ex.message!!.contains("國語"))
        }
        assertTrue(thrown)
    }
}
