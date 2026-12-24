package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P12-T1 (plan Section 4.7.3/4.7.4): the bridge consults [AnswerMatcher] on final
 * utterances only, offers a matched intent to the installed call-answer handler before
 * any turn starts (no LLM when consumed), falls through to a normal VOICE turn when the
 * handler refuses, and `interruptForCall()` really stops speech and revokes the direct
 * ringing window.
 *
 * Final-only gating is structural: [VoiceSessionPort] exposes no partial-results flow, so
 * live partials (overlay-only per ADR-020) cannot reach `onUtterance` at all; the cases
 * below pin the two reachable branches (matched-intent refusal order, unmatched text).
 */
class AssistantVoiceBridgeCallAnswerTest {

    private lateinit var harness: P2Harness
    private val handled = mutableListOf<AnswerIntent>()

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun `matched final utterance is consumed by the call handler before any turn or LLM call`() {
        harness.bridge.setCallAnswerHandler(AssistantVoiceBridge.CallAnswerHandler { intent ->
            handled += intent
            true
        })

        harness.port.say("pick up")

        P2Harness.awaitTrue { handled == listOf(AnswerIntent.ANSWER) }
        assertTrue("no LLM turn may start for a locally consumed answer", harness.llm.requests.isEmpty())
        assertTrue(harness.speech.allTexts().isEmpty())
    }

    @Test
    fun `handler refusal falls through to a normal voice turn`() {
        harness.bridge.setCallAnswerHandler(AssistantVoiceBridge.CallAnswerHandler { intent ->
            handled += intent
            false
        })
        harness.llm.enqueueText("Done.")

        harness.port.say("yes")

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Done.") }
        assertEquals(listOf(AnswerIntent.YES), handled)
    }

    @Test
    fun `unmatched final utterance never reaches the call handler and runs a normal turn`() {
        harness.bridge.setCallAnswerHandler(AssistantVoiceBridge.CallAnswerHandler { intent ->
            handled += intent
            true
        })
        harness.llm.enqueueText("Working on it.")

        harness.port.say("answer the question about lunch")

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Working on it.") }
        assertTrue("the matcher only offers closed-vocabulary finals", handled.isEmpty())
    }

    @Test
    fun `interruptForCall stops speech and revokes the direct ringing window`() {
        harness.llm.enqueueText("The battery is fine.")
        harness.port.say("How is the battery?")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("The battery is fine.") }

        val revoked = mutableListOf<Any>()
        val owner = Any()
        harness.bridge.openDirectWindow(
            owner = owner,
            output = ListeningOutput.Listen(
                mode = ListeningMode.QUESTION,
                windowMs = 20_000L,
                canOpenSession = true,
            ),
            onRevoked = { revoked += owner },
        )

        harness.bridge.interruptForCall()

        P2Harness.awaitTrue { harness.speech.stopCalls > 0 }
        assertEquals(listOf(owner), revoked)
    }
}
