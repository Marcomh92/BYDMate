package com.bydmate.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U2-D: [SpokenTextSanitizer] strips spoken formatting without eating content. Cyrillic units
 * are written as unicode escapes, so this file stays raw-Cyrillic free. Adversary angles: a
 * block marker hidden behind a leading emoji (emoji stripping now runs first), fence lines in
 * their variants (language tag, title, four backticks, indented, CRLF), and a second sanitize
 * pass resurrecting or re-expanding anything the first pass produced.
 */
class SpokenTextSanitizerTest {

    @Test
    fun `sanitize strips heading bold italic inline code and list bullets`() {
        val out = SpokenTextSanitizer.sanitize(
            "# Title\n- **bold** and *italic* and `code` done",
            language = VoiceLanguage.EN,
            expandUnits = false,
        )

        assertEquals("Title\nbold and italic and code done", out)
    }

    @Test
    fun `sanitize keeps markdown link labels and removes bare URLs`() {
        val out = SpokenTextSanitizer.sanitize(
            "See [the guide](https://example.com/guide) or https://example.com/raw now",
            language = VoiceLanguage.EN,
            expandUnits = false,
        )

        assertEquals("See the guide or now", out)
    }

    @Test
    fun `sanitize expands every RU automotive unit when expansion is on`() {
        // Kilowatt-hour, kilometre/hour, degree-C, kilopascal and millivolt tokens, escaped.
        val tokens = "18 \u043A\u0412\u0442\u00B7\u0447, 60 \u043A\u043C/\u0447, " +
            "22 \u00B0C, 250 \u043A\u041F\u0430, 14 \u043C\u0412, HUD, SOC, DM-i"
        val out = SpokenTextSanitizer.sanitize(tokens, language = VoiceLanguage.RU, expandUnits = true)

        assertTrue(out.contains("\u043A\u0438\u043B\u043E\u0432\u0430\u0442\u0442-\u0447\u0430\u0441\u043E\u0432"))
        assertTrue(out.contains("\u043A\u0438\u043B\u043E\u043C\u0435\u0442\u0440\u043E\u0432 \u0432 \u0447\u0430\u0441"))
        assertTrue(out.contains("\u0433\u0440\u0430\u0434\u0443\u0441\u043E\u0432"))
        assertTrue(out.contains("\u043A\u0438\u043B\u043E\u043F\u0430\u0441\u043A\u0430\u043B\u0435\u0439"))
        assertTrue(out.contains("\u043C\u0438\u043B\u043B\u0438\u0432\u043E\u043B\u044C\u0442"))
        assertTrue(out.contains("\u0445\u0430\u0434"))
        assertTrue(out.contains("\u0437\u0430\u0440\u044F\u0434"))
        assertTrue(out.contains("\u0433\u0438\u0431\u0440\u0438\u0434"))
        assertFalse(out.contains("\u043A\u0412\u0442\u00B7\u0447"))
        assertFalse(out.contains("HUD"))
    }

    @Test
    fun `sanitize preserves units verbatim when expansion is off or the language is not RU`() {
        val text = "Used 18 \u043A\u0412\u0442\u00B7\u0447 at 60 \u043A\u043C/\u0447"
        val off = SpokenTextSanitizer.sanitize(text, language = VoiceLanguage.RU, expandUnits = false)
        val english = SpokenTextSanitizer.sanitize(text, language = VoiceLanguage.EN, expandUnits = true)

        assertEquals(text, off)
        assertEquals(text, english)
    }

    @Test
    fun `sanitize removes fenced code delimiter lines in their variants`() {
        val inputs = listOf(
            "```kotlin\nval x = 1\n```",
            "``` json title=demo\nval x = 1\n```",
            "````kotlin\nval x = 1\n````",
            "  ```kotlin\nval x = 1\n  ```",
            "```kotlin\r\nval x = 1\r\n```",
        )

        inputs.forEach { assertEquals("input: $it", "val x = 1", SpokenTextSanitizer.sanitize(it)) }
        assertEquals("Try code inline", SpokenTextSanitizer.sanitize("Try ```code``` inline"))
    }

    @Test
    fun `sanitize resolves a block marker hidden behind a leading emoji in the same pass`() {
        val emoji = "\uD83D\uDE00"

        assertEquals("item", SpokenTextSanitizer.sanitize("$emoji - item"))
        assertEquals("Title", SpokenTextSanitizer.sanitize("$emoji # Title"))
        assertEquals("val x = 1", SpokenTextSanitizer.sanitize("$emoji```kotlin\nval x = 1\n```"))
    }

    @Test
    fun `sanitize is idempotent on a rich markdown reply`() {
        val raw = "# Head\n- **Charge** 80% https://example.com/x \uD83D\uDD0B\n```kotlin\nval x = 1\n```"
        val once = SpokenTextSanitizer.sanitize(raw, language = VoiceLanguage.RU, expandUnits = true)
        val twice = SpokenTextSanitizer.sanitize(once, language = VoiceLanguage.RU, expandUnits = true)

        assertEquals(once, twice)
        assertTrue(once.contains("Charge"))
        assertTrue(once.contains("val x = 1"))
        assertFalse(once.contains("https://"))
        assertFalse(once.contains("`"))
    }

    @Test
    fun `sanitize collapses repeated spaces and blank lines and trims`() {
        val out = SpokenTextSanitizer.sanitize("  hello   world  \n\n\nnext\t\tline  ")

        assertEquals("hello world\nnext line", out)
    }

    @Test
    fun `sanitize returns empty for blank emoji-only and URL-only input`() {
        assertEquals("", SpokenTextSanitizer.sanitize(""))
        assertEquals("", SpokenTextSanitizer.sanitize("   "))
        assertEquals("", SpokenTextSanitizer.sanitize("\uD83D\uDE00"))
        assertEquals("", SpokenTextSanitizer.sanitize("https://example.com"))
    }
}
