package com.winktv

import org.junit.Assert.assertEquals
import org.junit.Test

class AppInfoTest {
    @Test
    fun versionAndDisplayVersionMatchExpectedDefaults() {
        assertEquals("1.2.0", AppInfo.version)
        assertEquals("v1.2.0", AppInfo.displayVersion)
    }
}
