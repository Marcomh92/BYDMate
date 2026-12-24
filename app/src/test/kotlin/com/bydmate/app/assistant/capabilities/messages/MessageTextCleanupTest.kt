package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 read-out cleanup (plan Section 4.6.4, AV-18): URLs become the catalog word for
 * "a link" before the shared sanitizer (which would otherwise delete a bare URL silently),
 * one-time codes are masked only behind a code keyword or a short-code sender, and the
 * model-facing form masks codes but otherwise returns the text verbatim.
 */
class MessageTextCleanupTest {

    private fun readOut(
        text: String,
        maskCodes: Boolean = true,
        shortCodeSender: Boolean = false,
    ): String = MessageTextCleanup.forReadOut(text, VoiceLanguage.EN, maskCodes, shortCodeSender)

    @Test
    fun `https url becomes a link before the shared sanitizer runs`() {
        val out = readOut("Look at https://example.com/some/path?x=1 please")

        assertTrue("the link word must survive the sanitizer: $out", out.contains("a link"))
        assertFalse("the raw url must never be spoken: $out", out.contains("example.com"))
        assertFalse(out.contains("http"))
        assertTrue("the surrounding words stay: $out", out.contains("Look at") && out.contains("please"))
    }

    @Test
    fun `bare domain and www link become a link`() {
        val out = readOut("See www.example.nl and example.com today")

        assertEquals(2, out.split("a link").size - 1)
        assertFalse(out.contains("example"))
    }

    @Test
    fun `domain inside an email address is not replaced`() {
        val out = readOut("Mail me at anna@example.com tomorrow", maskCodes = false)

        assertFalse("an email must not turn into the link word: $out", out.contains("a link"))
        assertTrue(out.contains("anna@example.com"))
    }

    @Test
    fun `digit group behind a code keyword is masked as a code`() {
        val out = readOut("Your verification code is 482916.")

        assertTrue(out.contains("a code"))
        assertFalse("the raw code must not be spoken: $out", out.contains("482916"))
    }

    @Test
    fun `digit group without keyword or short sender is spoken verbatim`() {
        val out = readOut("The train leaves from platform 4829 at nine.")

        assertTrue(out.contains("4829"))
        assertFalse(out.contains("a code"))
    }

    @Test
    fun `short code sender masks even without a keyword`() {
        val out = readOut("482916", shortCodeSender = true)

        assertEquals("a code", out.trim())
    }

    @Test
    fun `masking off keeps the code in the read-out`() {
        val out = readOut("Your code is 482916.", maskCodes = false)

        assertTrue(out.contains("482916"))
    }

    @Test
    fun `four digit group at the exact boundary is masked and nine digits are not`() {
        assertTrue(readOut("code 1234", shortCodeSender = true).contains("a code"))
        val nine = readOut("code 123456789", shortCodeSender = true)

        assertTrue("a 9-digit group is a number, not a one-time code: $nine", nine.contains("123456789"))
    }

    @Test
    fun `emoji only message cleans to empty for the read-out`() {
        val out = readOut("\uD83D\uDE00\uD83C\uDF89")

        assertEquals("", out)
    }

    @Test
    fun `model form masks codes but keeps urls and wording verbatim`() {
        val out = MessageTextCleanup.forModel(
            text = "code 482916, see https://example.com/x",
            language = VoiceLanguage.EN,
            maskCodes = true,
            shortCodeSender = false,
        )

        assertTrue(out.contains("a code"))
        assertFalse(out.contains("482916"))
        assertTrue("model text keeps the url as sent: $out", out.contains("https://example.com/x"))
    }

    @Test
    fun `model form without masking returns the text unchanged`() {
        val text = "code 482916 stays"

        assertEquals(text, MessageTextCleanup.forModel(text, VoiceLanguage.EN, maskCodes = false, shortCodeSender = true))
    }

    @Test
    fun `short code sender detection accepts 4 to 8 digits and rejects long numbers`() {
        assertTrue(MessageTextCleanup.isShortCodeSender("48291", null))
        assertTrue(MessageTextCleanup.isShortCodeSender("", PhoneMessageSender(number = "123456")))
        assertFalse(MessageTextCleanup.isShortCodeSender("0612345678", null))
        assertFalse(
            "an international number is never a short code",
            MessageTextCleanup.isShortCodeSender("+31612345678", PhoneMessageSender(e164 = "+31612345678")),
        )
        assertFalse(MessageTextCleanup.isShortCodeSender("Anna", null))
    }

    @Test
    fun `code keyword matching is case insensitive`() {
        assertTrue(MessageTextCleanup.hasCodeKeyword("Your CODE arrives", VoiceLanguage.EN))
        assertFalse(MessageTextCleanup.hasCodeKeyword("Your package arrives", VoiceLanguage.EN))
    }
}
