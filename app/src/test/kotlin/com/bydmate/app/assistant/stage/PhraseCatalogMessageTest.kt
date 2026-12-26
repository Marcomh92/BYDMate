package com.bydmate.app.assistant.stage

import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-5: the spoken phrases of the message card and voice messages, in all 12 languages. */
class PhraseCatalogMessageTest {

    private val catalog = PhraseCatalog()

    private val withSender: Map<String, (VoiceLanguage, String) -> String> = mapOf(
        "photoSent" to catalog::photoSent,
        "voiceMessageSent" to catalog::voiceMessageSent,
        "readOffer" to catalog::readOffer,
        "continuePromptFrom" to catalog::continuePromptFrom,
        "replyPromptTo" to catalog::replyPromptTo,
    )

    private val withSenderAndGroup: Map<String, (VoiceLanguage, String, String) -> String> = mapOf(
        "photoSentInGroup" to catalog::photoSentInGroup,
        "voiceMessageSentInGroup" to catalog::voiceMessageSentInGroup,
    )

    private val fixed: Map<String, (VoiceLanguage) -> String> = mapOf(
        "continuePrompt" to catalog::continuePrompt,
        "recordingUnsupported" to catalog::recordingUnsupported,
        "recordingNoAccess" to catalog::recordingNoAccess,
        "recordingNotFound" to catalog::recordingNotFound,
        "recordingNotDownloaded" to catalog::recordingNotDownloaded,
        "recordingUnplayable" to catalog::recordingUnplayable,
        "recordingNotFetched" to catalog::recordingNotFetched,
    )

    @Test
    fun `sender phrases name the sender exactly once in every language`() {
        assertEquals(12, VoiceLanguage.entries.size)
        VoiceLanguage.entries.forEach { language ->
            withSender.forEach { (key, phrase) ->
                val text = phrase(language, SENDER)
                assertEquals("$language $key: $text", 2, text.split(SENDER).size)
                assertFalse("$language $key: $text", '{' in text.replace(SENDER, ""))
            }
        }
    }

    @Test
    fun `a sender name that looks like a placeholder or a format string is spoken as it is`() {
        listOf("{sender}", "\$1", "%s", "A\\B", "Zoë \uD83D\uDE42").forEach { name ->
            VoiceLanguage.entries.forEach { language ->
                withSender.forEach { (key, phrase) ->
                    assertTrue("$language $key $name", name in phrase(language, name))
                }
            }
        }
    }

    @Test
    fun `every language has its own text for every message phrase`() {
        val all = fixed + withSender.mapValues { (_, phrase) -> { language: VoiceLanguage -> phrase(language, SENDER) } }
        all.forEach { (key, phrase) ->
            val byLanguage = VoiceLanguage.entries.associateWith(phrase)
            byLanguage.forEach { (language, text) -> assertTrue("$language $key", text.isNotBlank()) }
            assertEquals("$key: two languages share a text", byLanguage.size, byLanguage.values.toSet().size)
        }
    }

    @Test
    fun `group phrases name the sender and the group exactly once in every language`() {
        VoiceLanguage.entries.forEach { language ->
            withSenderAndGroup.forEach { (key, phrase) ->
                val text = phrase(language, SENDER, GROUP)
                assertEquals("$language $key: $text", 2, text.split(SENDER).size)
                assertEquals("$language $key: $text", 2, text.split(GROUP).size)
                assertFalse("$language $key: $text", '{' in text)
            }
        }
    }

    @Test
    fun `the reasons a voice message is not played are told apart`() {
        VoiceLanguage.entries.forEach { language ->
            val reasons = fixed.filterKeys { it.startsWith("recording") }.values.map { it(language) }
            assertEquals("$language", reasons.size, reasons.toSet().size)
        }
    }

    private companion object {
        const val SENDER = "Zzsender"
        const val GROUP = "Qqgroup"
    }
}
