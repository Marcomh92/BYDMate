package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-05 / MSG-14: one-time-code detection is whole-word (a Dutch "postcode" must not trigger
 * masking just because it contains "code"), and split codes such as "123-456" or "123 456" are
 * masked as one candidate. Driven through the real [MessageTextCleanup] in Dutch and English.
 */
class MessageTextCleanupCodeTest {

    @Test fun `postcode does not code-match in dutch`() {
        assertFalse(
            MessageTextCleanup.hasCodeKeyword("postcode 2015 AB", VoiceLanguage.NL),
        )
    }

    @Test fun `postcode does not code-match in english`() {
        assertFalse(
            MessageTextCleanup.hasCodeKeyword("postcode 2015 AB", VoiceLanguage.EN),
        )
        assertFalse(
            MessageTextCleanup.hasCodeKeyword("My postcode is 2015 AB", VoiceLanguage.EN),
        )
    }

    @Test fun `genuine code keywords match as whole words in dutch and english`() {
        assertTrue(MessageTextCleanup.hasCodeKeyword("Je code is 1234", VoiceLanguage.NL))
        assertTrue(MessageTextCleanup.hasCodeKeyword("Je eenmalige code is 1234", VoiceLanguage.NL))
        assertTrue(MessageTextCleanup.hasCodeKeyword("Your code is 1234", VoiceLanguage.EN))
        assertTrue(
            MessageTextCleanup.hasCodeKeyword("Your verification code is 1234", VoiceLanguage.EN),
        )
    }

    // D8: Dutch and German compounds and inflected forms are still one-time codes.
    @Test fun `D8 compound and inflected code words are masked in every listed language`() {
        val messages = mapOf(
            VoiceLanguage.NL to listOf(
                "Uw bevestigingscode is 481516",
                "Je pincode is 4815",
                "Toegangscode: 481516",
                "Je activatiecode is 481516",
                "Je PIN is 4815",
            ),
            VoiceLanguage.DE to listOf("Ihr Zugangscode ist 481516", "Ihre TAN lautet 481516"),
            VoiceLanguage.EN to listOf("Your PIN is 4815"),
            VoiceLanguage.RU to listOf("Никому не сообщайте кода 481516"),
            VoiceLanguage.TR to listOf("Kodunuz 481516"),
            VoiceLanguage.AR to listOf("الرمز 481516"),
        )
        for ((language, texts) in messages) {
            for (text in texts) {
                val masked = MessageTextCleanup.maskCodes(text, language, shortCodeSender = false)

                assertFalse("$language code read out: $masked", masked.contains("4815"))
            }
        }
    }

    @Test fun `D8 public codes are not masked as compounds`() {
        for (text in listOf("Postcode 1234 AB", "Je kortingscode is 2024", "Scan barcode 87654321")) {
            assertEquals(text, MessageTextCleanup.maskCodes(text, VoiceLanguage.NL, shortCodeSender = false))
        }
    }

    // L4: two sentences typed without a space are not a web address.
    @Test fun `L4 a capitalised word after a full stop is not read as a link`() {
        val glued = "Ik kom.De trein is laat"

        assertEquals(glued, MessageTextCleanup.forReadOut(glued, VoiceLanguage.NL, true, false))

        val linked = MessageTextCleanup.forReadOut("Kijk op voorbeeld.nl vanavond", VoiceLanguage.NL, true, false)
        assertFalse("a real address is still replaced: $linked", linked.contains("voorbeeld.nl"))
    }

    @Test fun `a postcode sentence is left completely unmasked`() {
        val dutch = "Postcode 2015 AB, tot ziens"
        val english = "Postcode 2015 AB, see you there"

        assertEquals(dutch, MessageTextCleanup.maskCodes(dutch, VoiceLanguage.NL, shortCodeSender = false))
        assertEquals(english, MessageTextCleanup.maskCodes(english, VoiceLanguage.EN, shortCodeSender = false))
    }

    @Test fun `hyphen-split code is masked in english`() {
        val masked = MessageTextCleanup.maskCodes(
            "Your code is 123-456.",
            VoiceLanguage.EN,
            shortCodeSender = false,
        )

        assertEquals("Your code is a code.", masked)
    }

    @Test fun `hyphen-split code is masked in dutch`() {
        val masked = MessageTextCleanup.maskCodes(
            "Je code is 123-456",
            VoiceLanguage.NL,
            shortCodeSender = false,
        )

        assertEquals("Je code is een code", masked)
    }

    @Test fun `space-split code is masked as one candidate`() {
        val masked = MessageTextCleanup.maskCodes(
            "Your code: 123 456",
            VoiceLanguage.EN,
            shortCodeSender = false,
        )

        assertFalse(masked.contains("123"))
        assertFalse(masked.contains("456"))
        assertTrue(masked.contains("a code"))
    }

    @Test fun `contiguous code is masked and the model-facing path masks too`() {
        assertEquals(
            "a code",
            MessageTextCleanup.forModel(
                text = "123456",
                language = VoiceLanguage.EN,
                maskCodes = true,
                shortCodeSender = true,
            ),
        )
        assertEquals(
            "Je code is een code",
            MessageTextCleanup.forModel(
                text = "Je code is 654321",
                language = VoiceLanguage.NL,
                maskCodes = true,
                shortCodeSender = false,
            ),
        )
    }

    @Test fun `without keyword or short-code sender nothing is masked`() {
        val text = "We vertrekken om 123-456 uur aan"

        assertEquals(text, MessageTextCleanup.maskCodes(text, VoiceLanguage.NL, shortCodeSender = false))
    }
}
