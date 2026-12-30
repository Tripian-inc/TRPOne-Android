package com.tripian.one.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TUserAgentTest {

    private val legacy = "TRPCoreKit-Android (com.example.app/6.0.3; Build/162; Android/14; Google Pixel 8)"

    private fun format(sdkVersion: String?) = TUserAgent.format(
        packageName = "com.example.app",
        appVersion = "6.0.3",
        buildNumber = "162",
        osVersion = "14",
        deviceModel = "Google Pixel 8",
        sdkVersion = sdkVersion,
    )

    @Test
    fun nullVersionKeepsLegacyString() {
        assertEquals(legacy, format(null))
    }

    @Test
    fun emptyVersionKeepsLegacyString() {
        assertEquals(legacy, format(""))
    }

    @Test
    fun blankVersionKeepsLegacyString() {
        assertEquals(legacy, format("   "))
    }

    @Test
    fun versionIsAppendedBeforeClosingParenthesis() {
        assertEquals(
            "TRPCoreKit-Android (com.example.app/6.0.3; Build/162; Android/14; Google Pixel 8; SDK/nexus-1.0.10)",
            format("nexus-1.0.10"),
        )
    }

    @Test
    fun versionedStringIsLegacyStringWithSdkSegmentInserted() {
        assertEquals(legacy.replace(")", "; SDK/nexus-1.0.10)"), format("nexus-1.0.10"))
    }

    @Test
    fun surroundingWhitespaceIsTrimmed() {
        assertEquals(format("nexus-1.0.10"), format("  \t nexus-1.0.10 \n "))
    }

    @Test
    fun spacesAreReplacedWithUnderscore() {
        assertEquals(legacy.replace(")", "; SDK/nexus_1.0_10)"), format("nexus 1.0 10"))
    }

    @Test
    fun separatorsAndParenthesesAreReplaced() {
        assertEquals(legacy.replace(")", "; SDK/a_b_c_d_e)"), format("a/b;c)d(e"))
    }

    @Test
    fun controlCharactersAreReplaced() {
        assertEquals(legacy.replace(")", "; SDK/a_b_c_d)"), format("a\nb\rc\u0000d"))
    }

    @Test
    fun nonAsciiCharactersAreReplaced() {
        assertEquals(legacy.replace(")", "; SDK/caf__1.0)"), format("caféü1.0"))
    }

    @Test
    fun allowedPunctuationIsKept() {
        assertEquals(legacy.replace(")", "; SDK/A-z_0.9)"), format("A-z_0.9"))
    }

    @Test
    fun hostileVersionYieldsPrintableAsciiWithSingleClosingParenthesis() {
        val result = format(" é\n/;) x\u0007中 ")
        assertTrue(result.all { it.code in 0x20..0x7E })
        assertEquals(1, result.count { it == ')' })
        assertTrue(result.endsWith(")"))
    }

    @Test
    fun otherFieldsPassThroughUnchanged() {
        val result = TUserAgent.format("com.example.app", "6.0.3-beta", "162", "14", "Google Pixel 8", "x")
        assertEquals("TRPCoreKit-Android (com.example.app/6.0.3-beta; Build/162; Android/14; Google Pixel 8; SDK/x)", result)
    }

    @Test
    fun charactersInvalidInAHeaderAreReplacedInAppAndDeviceFields() {
        val result = TUserAgent.format("com.example.app", "6.0.3-sürüm", "162", "14\n", "小米 Redmi", null)
        assertEquals("TRPCoreKit-Android (com.example.app/6.0.3-s_r_m; Build/162; Android/14_; __ Redmi)", result)
    }

    @Test
    fun everyCharacterValidInAHeaderIsKeptInAppAndDeviceFields() {
        val printable = "\t" + (' '..'~').joinToString("")
        val result = TUserAgent.format("com.example.app", printable, "162", "14", printable, null)
        assertEquals("TRPCoreKit-Android (com.example.app/$printable; Build/162; Android/14; $printable)", result)
    }
}
