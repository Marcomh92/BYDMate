package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1-B Stage transcript hooks: [Stage]'s `onReplySpoken` fires only when a turn-bound TURN
 * batch starts audio (never for wait cues or app phrases, whose displayed lines keep flowing
 * through the pre-existing [TranscriptSink]), and `onStageTrace` reports the turn's session id
 * and trace exactly once when the turn drains, is interrupted, or is displayed only.
 */
class StageTranscriptHooksTest {

    private inner class Fixture {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        val scheduler = VirtualStageScheduler(mono)
        val speech = FakeStageSpeech()
        val surface = FakeCardSurface()
        val transcript = RecordingTranscript()
        val spoken: MutableList<String> = ArrayList()
        val traces: MutableList<Pair<String, TurnTrace>> = ArrayList()
        val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
        }
        val stage: Stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scheduler = scheduler,
            transcript = transcript,
            clock = mono::nowMs,
            wallClock = wall::nowMs,
            onReplySpoken = { text -> spoken += text },
            onStageTrace = { sessionId, trace -> traces += sessionId to trace },
        )

        /** A completed output carrying [sessionId]; only the fields a scenario varies are parameters. */
        fun output(
            origin: TurnOrigin = TurnOrigin.VOICE,
            turnId: Long = 1L,
            finalReply: String? = "Done.",
            sessionId: String = "sess-1",
        ): TurnOutput {
            val trace = TurnTrace(origin.toActionOrigin(), turnId).apply { turnStarted() }
            return TurnOutput(
                origin = origin,
                turnId = turnId,
                outcome = TurnOutcome.COMPLETED,
                finalReply = finalReply,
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
                listening = ListeningHint.STATEMENT,
                capabilityScope = null,
                trace = trace,
                sessionId = sessionId,
            )
        }

        /** Advances the virtual clock and the wall base together, firing due Stage timers. */
        fun advance(deltaMs: Long) {
            wall.advance(deltaMs)
            scheduler.advance(deltaMs)
        }
    }

    @Test
    fun `onReplySpoken fires for a turn-bound reply batch at audio start`() {
        val fixture = Fixture()
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(fixture.stage.onTurnOutput(fixture.output(sessionId = "sess-1"), turnToken = token))

        fixture.speech.lastHandle().fireStart(0)

        assertEquals(listOf("Done."), fixture.spoken)
        assertEquals(
            "the displayed-line sink keeps its existing behavior",
            listOf("Done."),
            fixture.transcript.replyLines,
        )
    }

    @Test
    fun `onReplySpoken stays silent for wait cue and button confirmation batches`() {
        val fixture = Fixture()
        fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        fixture.advance(2_500L)
        assertEquals(1, fixture.speech.handles.size)

        fixture.speech.lastHandle().fireStart(0)
        assertTrue("a wait cue must not be attributed as a turn reply", fixture.spoken.isEmpty())

        fixture.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)
        fixture.speech.lastHandle().fireStart(0)
        assertTrue("an app phrase must not be attributed as a turn reply", fixture.spoken.isEmpty())
    }

    @Test
    fun `onReplySpoken stays silent for an out-of-turn call announcement`() {
        val fixture = Fixture()
        val request = DialRequest(
            number = "+31612344821",
            name = "Anna de Vries",
            label = "mobile",
            mode = DialMode.CALL,
        )

        fixture.stage.announceCall(CallAnnouncement("Anna de Vries", "mobile"), request)
        fixture.speech.lastHandle().fireStart(0)

        assertTrue("a call announcement is an app phrase, not a turn reply", fixture.spoken.isEmpty())
    }

    @Test
    fun `onStageTrace fires once on drain with the turn session and trace and never again`() {
        val fixture = Fixture()
        val output = fixture.output(sessionId = "sess-9")
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(fixture.stage.onTurnOutput(output, turnToken = token))
        val handle = fixture.speech.lastHandle()
        handle.fireStart(0)
        handle.fireEnd(0)
        handle.fireDrained()

        assertEquals(1, fixture.traces.size)
        assertEquals("sess-9", fixture.traces.single().first)
        assertSame(output.trace, fixture.traces.single().second)

        fixture.stage.interrupt()
        fixture.stage.onSessionEnded()
        assertEquals("a finished turn never re-emits its trace", 1, fixture.traces.size)
    }

    @Test
    fun `onStageTrace fires with the turn session when the turn is interrupted`() {
        val fixture = Fixture()
        val output = fixture.output(sessionId = "sess-5")
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(fixture.stage.onTurnOutput(output, turnToken = token))
        fixture.speech.lastHandle().fireStart(0)

        fixture.stage.interrupt()

        assertEquals(1, fixture.traces.size)
        assertEquals("sess-5", fixture.traces.single().first)
        assertSame(output.trace, fixture.traces.single().second)
    }

    @Test
    fun `displayed only turn reports its trace without firing the spoken hook`() {
        val fixture = Fixture()
        fixture.speech.enabled = false
        val token = fixture.stage.onTurnStarted(TurnOrigin.TYPED)
        val output = fixture.output(origin = TurnOrigin.TYPED, sessionId = "sess-typed")

        assertTrue(fixture.stage.onTurnOutput(output, turnToken = token))

        assertTrue("no audio ever starts for a displayed reply", fixture.spoken.isEmpty())
        assertEquals(listOf("Done."), fixture.transcript.replyLines)
        assertEquals(1, fixture.traces.size)
        assertEquals("sess-typed", fixture.traces.single().first)
    }

    @Test
    fun `a stale token output fires neither transcript hook`() {
        val fixture = Fixture()
        val stale = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        fixture.stage.onTurnStarted(TurnOrigin.VOICE)

        val accepted = fixture.stage.onTurnOutput(fixture.output(sessionId = "sess-stale"), turnToken = stale)

        assertFalse(accepted)
        assertTrue(fixture.spoken.isEmpty())
        assertTrue(fixture.traces.isEmpty())
        assertTrue(fixture.speech.handles.isEmpty())
    }
}
