package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W-19b / D-16 bridge golden (plan CLL-02): while the phone rings, only explicit ringing
 * answer/decline phrases reach the call-answer handler and every other utterance is ignored
 * without starting a turn — the window stays open and no LLM round runs. Dutch phrases are
 * the plan's deliberate-answer vocabulary ("neem op", "niet opnemen", bare "ja"); anything
 * else ("wie is dat") must not end the window or consume a model round.
 *
 * Logic verified: `AssistantVoiceBridge.onUtterance` ringing branch over the real bridge and
 * Stage (P2Harness), with a recording handler whose `isRinging` the test flips; the matcher
 * vocabulary itself is pinned by `AnswerMatcherRingingTest`.
 */
class AssistantVoiceBridgeRingingTest {

    private lateinit var harness: P2Harness
    private val handled = mutableListOf<AnswerIntent>()

    private var ringing = false

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.settings.setVoiceLanguage(VoiceLanguage.NL)
        harness.bridge.attachSession(harness.port)
        harness.bridge.setCallAnswerHandler(
            object : AssistantVoiceBridge.CallAnswerHandler {
                override fun handle(intent: AnswerIntent): Boolean {
                    handled += intent
                    return ringing
                }

                override fun isRinging(): Boolean = ringing
            },
        )
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun `while ringing non-answer words are ignored without a turn and neem op still answers`() {
        ringing = true

        harness.port.say("wie is dat")
        // No settle wait: the bridge collects utterances on the harness's Unconfined scope,
        // so tryEmit runs the ringing branch synchronously before say() returns. The
        // "neem op" await below is the FIFO drain proof for this ignored utterance.
        assertTrue("no turn may start for ignored ringing words", harness.llm.requests.isEmpty())
        assertTrue("the handler only sees ringing vocabulary", handled.isEmpty())

        harness.port.say("neem op")
        P2Harness.awaitTrue { handled == listOf(AnswerIntent.ANSWER) }
        assertTrue("a consumed ringing answer starts no LLM round", harness.llm.requests.isEmpty())

        harness.port.say("niet opnemen")
        P2Harness.awaitTrue { handled == listOf(AnswerIntent.ANSWER, AnswerIntent.DECLINE) }
        assertTrue(harness.llm.requests.isEmpty())

        harness.port.say("ja")
        P2Harness.awaitTrue {
            handled == listOf(AnswerIntent.ANSWER, AnswerIntent.DECLINE, AnswerIntent.ANSWER)
        }
        assertTrue("bare ja while ringing answers without an LLM round", harness.llm.requests.isEmpty())
    }

    @Test
    fun `once ringing stops ordinary speech runs a normal turn again`() {
        ringing = true
        harness.port.say("wie is dat")
        // Synchronous on the Unconfined bridge scope (see above); the completed normal
        // turn and the exact request count below are the FIFO drain proof.
        assertTrue(harness.llm.requests.isEmpty())

        ringing = false
        harness.llm.enqueueText("Anna belt je.")
        harness.port.say("wie belt er")

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Anna belt je.") }
        assertTrue("ignored ringing words never reached the handler", handled.isEmpty())
        assertEquals(1, harness.llm.requests.size)
    }
}
