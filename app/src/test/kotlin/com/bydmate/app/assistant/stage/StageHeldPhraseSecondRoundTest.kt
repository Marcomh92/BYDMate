package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingDialer
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Take-over second round, voice-calls H-A, L-B and L-C: the waiting app phrases of the real
 * [Stage] over the testkit fakes, in virtual time.
 */
class StageHeldPhraseSecondRoundTest {

    private val mono = FakeClock(startMs = 0L)
    private val scheduler = VirtualStageScheduler(mono)
    private val speech = FakeStageSpeech()
    private val transcript = RecordingTranscript()
    private val dialer = RecordingDialer()
    private var callBusy = false
    private val settings = AssistantSettings(FakeSharedPreferences()).also {
        it.setVoiceLanguage(VoiceLanguage.EN)
    }
    private val stage = Stage(
        settings = settings,
        speech = speech,
        cardSurface = FakeCardSurface(),
        scheduler = scheduler,
        transcript = transcript,
        listeningOutput = RecordingListening(),
        callDialer = dialer,
        clock = mono::nowMs,
        wallClock = mono::nowMs,
        callActive = { callBusy },
    )

    @After
    fun tearDown() {
        PhoneContentPolicy.clearSensitivePhrases()
    }

    private fun output(reply: String, hint: ListeningHint = ListeningHint.STATEMENT): TurnOutput = TurnOutput(
        origin = TurnOrigin.VOICE,
        turnId = 1L,
        outcome = TurnOutcome.COMPLETED,
        finalReply = reply,
        failure = null,
        surfaces = emptyList(),
        cardStager = null,
        confirmationProposals = emptyList(),
        toolOutcomes = emptyList(),
        events = emptyList(),
        suggestedEvents = emptyList(),
        endsTurn = false,
        startedCall = false,
        callAnnouncement = null,
        pendingDial = null,
        endConversation = false,
        listening = hint,
        capabilityScope = null,
        trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L).apply { turnStarted() },
    )

    private fun reply(text: String, hint: ListeningHint = ListeningHint.STATEMENT): SpeechHandleUnderTest {
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.onTurnOutput(output(text, hint), turnToken = token)
        return SpeechHandleUnderTest()
    }

    /** Plays the newest speech batch to its end. */
    private inner class SpeechHandleUnderTest {
        private val handle = speech.lastHandle()
        fun start() = handle.fireStart(0)
        fun finish() {
            handle.fireEnd(0)
            handle.fireDrained()
        }
    }

    private fun spoken(text: String): Int = speech.allTexts().count { it == text }

    // --- H-A ---

    @Test
    fun `H-A a reply playing at the recheck ticks is never talked over`() {
        val answer = reply("Here is your answer.")
        answer.start()
        stage.announceAppPhrase("It was not sent.")

        scheduler.advance(180_000L)

        assertEquals(0, speech.stopCalls)
        assertEquals(0, spoken("It was not sent."))
        answer.finish()
        assertEquals(1, spoken("It was not sent."))
    }

    @Test
    fun `H-A each waiting phrase ages from its own time and an outdated one goes to the transcript only`() {
        val answer = reply("Here is your answer.")
        answer.start()
        stage.announceAppPhrase("Old result.")
        scheduler.advance(299_000L)
        stage.announceAppPhrase("Late result.")

        scheduler.advance(61_000L) // the recheck at 360 s: the first is 360 s old, the second 61 s
        answer.finish()

        assertEquals(0, spoken("Old result."))
        assertTrue(transcript.replyLines.toString(), transcript.replyLines.any { it.toString().contains("Old result.") })
        assertEquals(1, spoken("Late result."))
    }

    @Test
    fun `H-A a recheck during an open question leaves the phrase waiting`() {
        callBusy = true
        stage.announceAppPhrase("It was not saved.")
        scheduler.advance(55_000L)
        callBusy = false
        val question = reply("Send it?", ListeningHint.QUESTION)
        question.start()
        question.finish()

        scheduler.advance(5_000L) // the recheck fires with the answer window open
        assertEquals(0, spoken("It was not saved."))

        scheduler.advance(120_000L)
        assertEquals(1, spoken("It was not saved."))
    }

    @Test
    fun `H-A an app phrase that never made a sound is stopped at the recheck and spoken again`() {
        stage.announceAppPhrase("Sent.")
        stage.announceAppPhrase("It was not saved.")

        scheduler.advance(60_000L)

        assertEquals(1, speech.stopCalls)
        assertEquals(2, spoken("Sent."))
        assertEquals(0, spoken("It was not saved."))
    }

    // --- L-B ---

    @Test
    fun `L-B barge-in on a held phrase after a finished reply reports no interrupted reply`() {
        val answer = reply("Here is your answer.")
        answer.start()
        stage.announceAppPhrase("It was not sent.")
        answer.finish()
        assertEquals(1, spoken("It was not sent."))
        speech.lastHandle().fireStart(0)

        stage.interrupt()

        val events = stage.drainEvents().map { it.text }
        assertFalse(events.toString(), events.any { it.contains("interrupted") })
    }

    // --- L-C ---

    private fun dialAfterAnnouncement() {
        stage.announceCall(
            CallAnnouncement(name = "Anna de Vries", numberLabel = null),
            DialRequest(number = "+31612344821", name = "Anna de Vries", mode = DialMode.CALL),
        )
        val handle = speech.lastHandle()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()
        scheduler.advance(5_000L)
    }

    @Test
    fun `L-C a phrase waits after a dial and is spoken once when the call ended`() {
        dialAfterAnnouncement()

        stage.announceAppPhrase("It was not sent.")
        assertEquals("not talked into the call being set up", 0, spoken("It was not sent."))

        stage.onCallEnded()
        assertEquals(1, spoken("It was not sent."))
    }

    @Test
    fun `L-C a phrase is free again once the dial settle time passed`() {
        dialAfterAnnouncement()

        scheduler.advance(10_000L)
        stage.announceAppPhrase("It was not sent.")

        assertEquals(1, spoken("It was not sent."))
    }

    @Test
    fun `L-C a phrase is spoken at once when the dial it waited for failed`() {
        dialAfterAnnouncement()
        stage.announceAppPhrase("It was not sent.")
        assertEquals(0, spoken("It was not sent."))

        stage.onDialOutcome(
            DialRequest(number = "+31612344821", name = "Anna de Vries", mode = DialMode.CALL),
            DialOutcome.Failed,
        )

        assertEquals(1, spoken("It was not sent."))
    }

    @Test
    fun `L-C a withdrawn waiting phrase is never spoken`() {
        dialAfterAnnouncement()
        stage.announceAppPhrase("Still sending.")
        stage.announceAppPhrase("Sent.")

        stage.withdrawAppPhrase("Still sending.")
        stage.onCallEnded()

        assertEquals(0, spoken("Still sending."))
        assertEquals(1, spoken("Sent."))
    }
}
