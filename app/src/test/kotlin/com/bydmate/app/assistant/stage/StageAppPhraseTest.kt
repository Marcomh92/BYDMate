package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingDialer
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Take-over lane T5: protected app phrases (contract C5; confirm-calls H1/M2/M5, L7), the card
 * countdown while a driver turn answers (L8), read-outs that never made a sound (messages L9),
 * speech callbacks outside the Stage lock (D3) and call announcements kept out of the speech
 * cache (privacy H1/M1). Real [Stage] over the shared testkit fakes, virtual time.
 */
class StageAppPhraseTest {

    private val mono = FakeClock(startMs = 0L)
    private val scheduler = VirtualStageScheduler(mono)
    private val speech = FakeStageSpeech()
    private val surface = FakeCardSurface()
    private val listening = RecordingListening()
    private var callBusy = false
    private val settings = AssistantSettings(FakeSharedPreferences()).also {
        it.setVoiceLanguage(VoiceLanguage.EN)
    }
    private val stage = Stage(
        settings = settings,
        speech = speech,
        cardSurface = surface,
        scheduler = scheduler,
        transcript = RecordingTranscript(),
        listeningOutput = listening,
        callDialer = RecordingDialer(),
        clock = mono::nowMs,
        wallClock = mono::nowMs,
        callActive = { callBusy },
    )

    @After
    fun tearDown() {
        PhoneContentPolicy.clearSensitivePhrases()
    }

    private fun output(
        finalReply: String?,
        listeningHint: ListeningHint = ListeningHint.STATEMENT,
        surfaces: List<SurfaceRequest> = emptyList(),
        origin: TurnOrigin = TurnOrigin.VOICE,
    ): TurnOutput = TurnOutput(
        origin = origin,
        turnId = 1L,
        outcome = TurnOutcome.COMPLETED,
        finalReply = finalReply,
        failure = null,
        surfaces = surfaces,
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
        listening = listeningHint,
        capabilityScope = null,
        trace = TurnTrace(origin.toActionOrigin(), 1L).apply { turnStarted() },
    )

    private fun playToEnd() {
        val handle = speech.lastHandle()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()
    }

    private fun spoken(text: String): Int = speech.allTexts().count { it == text }

    private fun closes(): Int = listening.outputs.count { it == ListeningOutput.Close }

    // --- M2: phrases wait for the call ---

    @Test
    fun `a phrase raised during a call is silent until the call ends and is spoken once`() {
        callBusy = true

        assertTrue(stage.announceAppPhrase("Het is niet verzonden."))
        assertTrue("nothing may be spoken into the call", speech.handles.isEmpty())

        callBusy = false
        stage.onCallEnded()
        assertEquals(1, spoken("Het is niet verzonden."))
        playToEnd()
        stage.onCallEnded()
        scheduler.advance(120_000L)
        assertEquals("never repeated", 1, spoken("Het is niet verzonden."))
    }

    @Test
    fun `a phrase cut by a call is spoken again after it, one cut by the driver is gone`() {
        stage.announceAppPhrase("Het is niet verzonden.")
        callBusy = true
        stage.interrupt(forCall = true)
        callBusy = false
        stage.onCallEnded()
        assertEquals("cut by the call, then repeated", 2, spoken("Het is niet verzonden."))

        stage.interrupt()
        stage.onCallEnded()
        scheduler.advance(120_000L)
        assertEquals("the driver cut it for good", 2, spoken("Het is niet verzonden."))
    }

    @Test
    fun `a waiting phrase is spoken by the fallback timer when nobody reports the call end`() {
        callBusy = true
        stage.announceAppPhrase("Het is niet verzonden.")
        callBusy = false

        scheduler.advance(59_999L)
        assertTrue(speech.handles.isEmpty())
        scheduler.advance(1L)
        assertEquals(1, spoken("Het is niet verzonden."))
    }

    // --- L7: a write phrase waits behind other speech and questions ---

    @Test
    fun `a phrase waits for the running reply instead of cutting it`() {
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.onTurnOutput(output("Here is your answer."), turnToken = token)
        val reply = speech.lastHandle()

        stage.announceAppPhrase("It was not sent.")

        assertEquals(1, speech.handles.size)
        assertEquals(0, speech.stopCalls)
        reply.fireStart(0)
        reply.fireEnd(0)
        reply.fireDrained()
        assertEquals(1, spoken("It was not sent."))
    }

    @Test
    fun `a phrase waits for an open question and the session stays open until it was heard`() {
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.onTurnOutput(output("Send it?", ListeningHint.QUESTION), turnToken = token)
        playToEnd()

        stage.announceAppPhrase("It was not saved.")
        assertEquals("the question window is not talked over", 0, spoken("It was not saved."))

        scheduler.advance(15_000L)
        assertEquals(1, spoken("It was not saved."))
        assertEquals("closing now would cut the phrase", 0, closes())
        playToEnd()
        assertEquals(1, closes())
    }

    @Test
    fun `a proactive turn does not swallow a playing write phrase`() {
        stage.announceAppPhrase("It was not sent.")

        val token = stage.onTurnStarted(TurnOrigin.SYSTEM)
        stage.onTurnOutput(output(null, origin = TurnOrigin.SYSTEM), turnToken = token)

        assertEquals(2, spoken("It was not sent."))
    }

    // --- M5: follow-up 0 ---

    @Test
    fun `with follow-up off the session closes only after the result phrase drained`() {
        settings.setFollowUpSeconds(0)
        val token = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.announceAppPhrase("Sent.")

        stage.onTurnOutput(output(null), turnToken = token)

        assertEquals(0, closes())
        playToEnd()
        assertEquals(1, closes())
    }

    // --- L8: card countdown while the answer turn runs ---

    @Test
    fun `a confirmation card does not expire while the driver turn answering it is running`() {
        val card = ConfirmationCard(
            id = "k1",
            title = "Call Anna de Vries?",
            targetLine = "Anna de Vries",
            buttons = listOf(
                ConfirmationCardButton("Call", ConfirmationAction.Confirm()),
                ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
            ),
            action = SensitiveActionKind.CALL,
            target = ActionTarget.Entity(EntityRef.of(EntityKind.CONTACT, 1)),
        )
        val asked = stage.onTurnStarted(TurnOrigin.VOICE)
        stage.onTurnOutput(
            output(
                "Shall I call Anna?",
                ListeningHint.QUESTION,
                listOf(SurfaceRequest.Show(card, SurfaceAnchor.NEXT_MESSAGE)),
            ),
            turnToken = asked,
        )
        playToEnd()
        assertEquals(listOf("k1"), surface.shown.map { it.first })

        val answering = stage.onTurnStarted(TurnOrigin.VOICE)
        scheduler.advance(600_000L)
        assertTrue("slow model: the card must survive", surface.hidden.isEmpty())

        stage.onTurnOutput(output(null), turnToken = answering)
        scheduler.advance(600_000L)
        assertEquals("the countdown resumes afterwards", listOf("k1"), surface.hidden.map { it.first })
    }

    // --- messages L9 and D3 ---

    @Test
    fun `a read-out that drained without any audio does not count as heard`() {
        var heard = false
        stage.announceMessageReadOutOutcome("Anna says: hi", "Anna", onDrained = { heard = true })

        speech.lastHandle().fireDrained()

        assertFalse("its messages must stay unread", heard)
    }

    @Test
    fun `a drained callback runs without the Stage lock held`() {
        var otherThreadGotIn = false
        stage.announceAppPhrase("Calling.", null) {
            val entered = CountDownLatch(1)
            thread(isDaemon = true) {
                stage.isSpeaking()
                entered.countDown()
            }
            otherThreadGotIn = entered.await(5, TimeUnit.SECONDS)
        }

        playToEnd()

        assertTrue("another thread could not use the Stage during the callback", otherThreadGotIn)
    }

    // --- privacy H1/M1 ---

    @Test
    fun `a call announcement is marked sensitive so it never reaches the speech cache`() {
        stage.announceCall(
            CallAnnouncement(name = "Anna de Vries", numberLabel = null),
            DialRequest(number = "+31612344821", name = "Anna de Vries", mode = DialMode.CALL),
        )

        val phrase = speech.lastHandle().spokenTexts().single()
        assertTrue(phrase.contains("Anna de Vries"))
        assertTrue(PhoneContentPolicy.isSensitivePhrase(phrase))
    }
}
