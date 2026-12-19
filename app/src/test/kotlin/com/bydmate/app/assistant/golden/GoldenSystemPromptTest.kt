package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.SessionProfile
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden System[0] coverage (P6-U2 over P6-U1): the cards-off variant must not teach screen or
 * tap behavior, and every one of the 12 voice languages must name itself in the prompt. The
 * token scan whitelists exactly one occurrence class: the cards-off sentence that says there
 * is no screen.
 */
class GoldenSystemPromptTest {

    private val cardWords = Regex("""(?i)\b\w*(tap|card|screen)\w*\b""")

    /** Words matching the scan tokens, lowercased, for whitelist comparison. */
    private fun scannedWords(text: String): List<String> =
        cardWords.findAll(text).map { it.value.lowercase() }.toList()

    @Test
    fun `cards-off System0 advertises no card tools tiles or taps beyond the no-screen sentence`() {
        val off = ContextAssembler.system0(SessionProfile().copy(cardsEnabled = false))

        // Forbidden on-only teaching, phrase by phrase.
        val forbidden = listOf(
            "show_card", "show_list", "show_info", "close_card", "by tapping",
            "may glance at the screen", "number buttons", "<driver_pick>",
            "<driver_action>", "closed by the driver",
        )
        for (phrase in forbidden) {
            assertFalse("cards-off System0 must not contain '$phrase'", off.contains(phrase))
        }
        assertTrue(
            "the cards-off screen sentence is the one allowed screen mention",
            off.contains("There is no screen: everything you show must be said."),
        )
        assertTrue(
            "cards-off caps spoken options at three",
            off.contains("at most three"),
        )
        assertTrue(
            "cards-off final tools exclude every card tool",
            off.contains("remember, forget or end_conversation"),
        )

        // Token scan outside the whitelisted SCREEN_OFF sentence: the remainder must carry
        // no tap/card/screen word at all, so a template rewording that mentions "screen"
        // again inside the allowed sentence still passes while any new mention fails.
        val remainder = off.replace("There is no screen: everything you show must be said.", "")
        val words = scannedWords(remainder)
        assertTrue(
            "cards-off System0 has tap/card/screen words outside the whitelist: $words",
            words.isEmpty(),
        )
        assertNoCyrillic("cards-off System0", off)
    }

    @Test
    fun `cards-on System0 contrast teaches the card tools screen and taps`() {
        val on = ContextAssembler.system0(SessionProfile())
        for (phrase in listOf("show_card", "show_list", "show_info", "close_card", "by tapping", "may glance at the screen")) {
            assertTrue("cards-on System0 should contain '$phrase'", on.contains(phrase))
        }
        assertTrue("cards-on scan sees tap/card/screen words", scannedWords(on).isNotEmpty())
    }

    @Test
    fun `every one of the 12 voice languages names itself in System0`() {
        assertEquals("the prompt-name sweep covers every supported language", 12, VoiceLanguage.entries.size)
        for (language in VoiceLanguage.entries) {
            val system0 = ContextAssembler.system0(SessionProfile().copy(language = language))
            assertTrue(
                "${language.name}: System0 must answer in ${language.promptName}",
                system0.contains("Answer in ${language.promptName}."),
            )
            assertNoCyrillic("System0 ${language.name}", system0)
        }
    }

    @Test
    fun `powertrain variants state the electric-only rule in System0`() {
        val electric = ContextAssembler.system0(SessionProfile().copy(powertrain = Powertrain.ELECTRIC))
        assertTrue(electric.contains("This car is fully electric."))

        val hybrid = ContextAssembler.system0(SessionProfile().copy(powertrain = Powertrain.HYBRID))
        assertTrue(hybrid.contains("never invent fuel figures"))
        assertNoCyrillic("hybrid System0", hybrid)
    }

    @Test
    fun `cards-off session advertises no card tools to the model`() = runTest {
        val fixture = GoldenFixture(configureSettings = { it.setCardsEnabled(false) })
        fixture.llm.enqueueText("Centraal, Damrak or Rokin?")

        fixture.runner.run(TurnInput.voice("Find an Albert Heijn"))

        val advertised = fixture.llm.requestAt(0).toolNames
        for (cardTool in listOf("show_card", "show_list", "show_info", "close_card")) {
            assertFalse("$cardTool must not be advertised with cards off", cardTool in advertised)
        }
        assertTrue("memory tools stay advertised with cards off", "remember" in advertised)
        val system0 = fixture.llm.requestAt(0).messages
            .filterIsInstance<com.bydmate.app.assistant.llm.LlmMessage.System>()
            .first().content
        assertTrue(system0.contains("There is no screen"))
    }
}
