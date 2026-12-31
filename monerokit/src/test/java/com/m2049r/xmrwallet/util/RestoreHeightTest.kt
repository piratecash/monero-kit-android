package com.m2049r.xmrwallet.util

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.util.Date
import java.util.Locale

class RestoreHeightTest {

    @Test
    fun getHeight_anyLocale_isTheSame() {
        for (tag in LOCALES) assertEquals(tag, EXPECTED, withLocale(tag) { heightFromDate() })
    }

    @Test
    fun getHeightFromText_anyLocale_isTheSame() {
        for (tag in LOCALES) assertEquals(tag, EXPECTED, withLocale(tag) { RestoreHeight.getInstance().getHeight(DAY) })
    }

    @Test
    fun getHeight_dateBeforeMonero_isZeroInAnyLocale() {
        for (tag in LOCALES) assertEquals(tag, 0L, withLocale(tag) { RestoreHeight.getInstance().getHeight("2013-01-01") })
    }

    private fun heightFromDate() =
        RestoreHeight.getInstance().getHeight(Date.from(Instant.parse("${DAY}T00:00:00Z")))

    private fun <T> withLocale(tag: String, block: () -> T): T {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(tag))
        return try {
            block()
        } finally {
            Locale.setDefault(previous)
        }
    }

    private companion object {
        const val DAY = "2025-08-13"
        const val EXPECTED = 3_474_292L

        /** Persian has its own digits, Thai its own calendar on a desktop JVM. */
        val LOCALES = listOf("en-US", "fa", "th-TH")
    }
}
