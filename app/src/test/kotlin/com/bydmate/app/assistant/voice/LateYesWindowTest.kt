package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.golden.awaitQuestionWindow
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A late "yes" to a calendar write: the proposal's answer window follows the listening window the
 * driver actually has (restarted by noise or speech, or belonging to a card that attached after
 * listening began). It never outlives twice that window, a window that already closed, or a voice
 * session the driver ended.
 */
class LateYesWindowTest {

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.settings.setCalendarWriteId("cal-personal")
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    // --- restart by noise or speech ---

    @Test
    fun `cards off, long wait on - yes past the first window after a restart writes`() =
        yesAfterRestartWrites(cards = false, longWait = true)

    @Test
    fun `cards off, long wait off - yes past the first window after a restart writes`() =
        yesAfterRestartWrites(cards = false, longWait = false)

    @Test
    fun `cards on, long wait on - yes past the first window after a restart writes`() =
        yesAfterRestartWrites(cards = true, longWait = true)

    @Test
    fun `cards on, long wait off - yes past the first window after a restart writes`() =
        yesAfterRestartWrites(cards = true, longWait = false)

    // --- card attaching after listening began ---

    @Test
    fun `speech off - a card attaching after listening began gets the card window`() {
        harness.speech.enabled = false
        lateCardGetsCardWindow { harness.port.say(REQUEST) }
    }

    @Test
    fun `typed turn - a card attaching after listening began gets the card window`() {
        harness.speech.enabled = false
        lateCardGetsCardWindow { harness.bridge.submitTurn(TurnInput.typed(REQUEST), userLine = REQUEST) }
    }

    // --- bounds ---

    // Restarts are capped: from the moment the question was heard, twice the window that applied.

    @Test
    fun `cards off, long wait on - repeated restarts answer until the cap`() = yesJustInsideCapWrites(false, true)

    @Test
    fun `cards off, long wait off - repeated restarts answer until the cap`() = yesJustInsideCapWrites(false, false)

    @Test
    fun `cards on, long wait on - repeated restarts answer until the cap`() = yesJustInsideCapWrites(true, true)

    @Test
    fun `cards on, long wait off - repeated restarts answer until the cap`() = yesJustInsideCapWrites(true, false)

    @Test
    fun `cards off, long wait on - at the cap window and proposal end despite noise`() = capEndsEverything(false, true)

    @Test
    fun `cards off, long wait off - at the cap window and proposal end despite noise`() =
        capEndsEverything(false, false)

    @Test
    fun `cards on, long wait on - at the cap window, card and proposal end despite noise`() =
        capEndsEverything(true, true)

    @Test
    fun `cards on, long wait off - at the cap window, card and proposal end despite noise`() =
        capEndsEverything(true, false)

    // --- the driver ends the voice session ---

    @Test
    fun `cards off - a yes in the next session does not confirm the old question`() {
        ask(cards = false, longWait = true)

        harness.port.endSession()

        assertEquals(0, answerYes())
    }

    @Test
    fun `cards on - a yes in the next session does not confirm the old question`() {
        ask(cards = true, longWait = true)

        harness.port.endSession()

        assertEquals(0, answerYes())
    }

    @Test
    fun `noise after the window closed does not reopen it`() {
        ask(cards = false, longWait = true)
        harness.advance(windowMs(cards = false, longWait = true) + 1_000L)

        noise()
        harness.advance(1_000L)

        assertEquals(0, answerYes())
    }

    // --- helpers ---

    private fun yesAfterRestartWrites(cards: Boolean, longWait: Boolean) {
        ask(cards, longWait)
        val window = windowMs(cards, longWait)
        // Past the first window, short of whatever ends the question for good.
        val step = minOf(2 * window - 10_000L, latestYesMs(cards, longWait)) / 2
        assertTrue(2 * step > window)
        harness.advance(step)
        noise()
        harness.advance(step)
        assertTrue("the restarted window keeps the card up", harness.surface.hidden.isEmpty())

        assertEquals("yes inside the restarted window", 1, answerYes())
    }

    private fun yesJustInsideCapWrites(cards: Boolean, longWait: Boolean) {
        ask(cards, longWait)
        val window = windowMs(cards, longWait)
        keepRestarting(totalMs = latestYesMs(cards, longWait), stepMs = window / 2)
        assertTrue("the card is still up", harness.surface.hidden.isEmpty())

        assertEquals(1, answerYes())
    }

    private fun capEndsEverything(cards: Boolean, longWait: Boolean) {
        ask(cards, longWait)
        val window = windowMs(cards, longWait)
        keepRestarting(totalMs = 2 * window + 1_000L, stepMs = window / 2)

        assertTrue(
            "the recogniser is told to close",
            harness.port.listeningOutputs.any { it is ListeningOutput.Close },
        )
        if (cards) assertTrue("the card is gone", harness.surface.hidden.isNotEmpty())
        assertEquals(0, answerYes())
    }

    private fun lateCardGetsCardWindow(request: () -> Unit) {
        harness.surface.deferAttach = true
        scriptCreate()
        request()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any { it is ListeningOutput.Listen && it.mode == ListeningMode.CARD }
        }
        harness.advance(1_000L)
        harness.surface.fireAttached(harness.surface.showAttempts.single().id)
        assertEquals("the confirmation card attached", 1, harness.surface.shownCards.size)

        // Past the spoken-question window, inside the card window.
        harness.advance(windowMs(cards = true, longWait = true) - 3_000L)

        assertEquals(1, answerYes())
    }

    private fun windowMs(cards: Boolean, longWait: Boolean): Long = AssistantBudgets.answerWindowMs(
        if (cards) AssistantBudgets.CARD_LISTEN_MS else AssistantBudgets.QUESTION_LISTEN_MS,
        longWait,
    )

    /**
     * A moment just before the question ends for good: the cap of twice the window, or, with the
     * longer wait off and cards on, the card's own time (which restarts don't extend).
     */
    private fun latestYesMs(cards: Boolean, longWait: Boolean): Long {
        val cap = 2 * windowMs(cards, longWait)
        val end = if (cards && !longWait) minOf(cap, harness.settings.cardTtlMs(true)) else cap
        return end - 3_000L
    }

    private fun scriptCreate() {
        harness.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
            )
        }
        harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
    }

    private fun ask(cards: Boolean, longWait: Boolean) {
        harness.settings.setCardsEnabled(cards)
        harness.settings.setQuestionLongWait(longWait)
        // The longest card time, so the card outlasts the first 30 s window.
        harness.settings.setCardSeconds(30)
        scriptCreate()
        harness.port.say(REQUEST)
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
        if (cards) {
            harness.speech.lastHandle().fireStart(0)
            P2Harness.awaitTrue { harness.surface.shownCards.isNotEmpty() }
        }
        awaitQuestionWindow(harness)
    }

    private fun noise() {
        harness.port.driverSpeaking.value = true
        harness.port.driverSpeaking.value = false
    }

    private fun keepRestarting(totalMs: Long, stepMs: Long) {
        var elapsed = 0L
        while (elapsed < totalMs) {
            val step = minOf(stepMs, totalMs - elapsed)
            harness.advance(step)
            elapsed += step
            noise()
        }
    }

    /** Says "yes", lets the model call `confirm`, and returns how many events were written. */
    private fun answerYes(): Int {
        val ref = harness.openOrClosedProposalRef()
        harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
        harness.llm.enqueueText(CLOSING_REPLY)
        harness.port.say("yes")
        P2Harness.awaitTrue {
            harness.ports.calendarPort.createdDrafts.isNotEmpty() ||
                (harness.speech.allTexts() + harness.transcript.replyLines).any { it.contains(CLOSING_REPLY) }
        }
        return harness.ports.calendarPort.createdDrafts.size
    }

    /** The one proposal of the conversation, whatever its state by now. */
    private fun P2Harness.openOrClosedProposalRef(): String =
        checkNotNull(conversation().gate.proposals().single().ref)

    private companion object {
        const val REQUEST = "Add a lunch with Jan on Tuesday at twelve"
        const val CLOSING_REPLY = "Alright."
    }
}
