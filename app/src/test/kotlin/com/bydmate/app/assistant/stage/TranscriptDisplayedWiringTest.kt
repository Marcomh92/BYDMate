package com.bydmate.app.assistant.stage

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.Compactor
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.SessionTranscriptStore
import com.bydmate.app.assistant.core.TranscriptTts
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.llm.RecordingLlmClient
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.RecordingDialer
import com.bydmate.app.assistant.testkit.RecordingListening
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.di.AssistantModule
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import javax.inject.Provider

/**
 * I1 displayed-line wiring: a real [Stage] wired to a real [SessionTranscriptRecorder]. The
 * timer-driven scenarios hand-wire the Stage like the production provider does; the
 * production-provider scenarios build it through [AssistantModule.provideStage] with a recorder
 * so the hook wiring itself is exercised. Turn-bound replies reach the recorder's displayed list
 * at audio start (voice) or at display time (typed / speech unavailable), exactly once; wait cues
 * and app phrases never do. The production composite transcript sink forwards the user line to
 * both the overlay and the recorder, while reply lines stay overlay-only.
 */
class TranscriptDisplayedWiringTest {

    @After
    fun tearDown() {
        ListeningOverlay.clearDialog()
    }

    private inner class Fixture {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        val scheduler = VirtualStageScheduler(mono)
        val speech = FakeStageSpeech()
        val surface = FakeCardSurface()
        val transcript = RecordingTranscript()
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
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
            onReplySpoken = recorder::onSpokenLine,
            onStageTrace = recorder::onStageTrace,
            onReplyDisplayed = recorder::onDisplayedLine,
        )

        init {
            val seeded = TurnOutput.cancelled(TurnOrigin.VOICE).copy(
                turnId = 1L,
                outcome = TurnOutcome.COMPLETED,
                finalReply = "Done.",
            )
            recorder.onTurn(TurnInput.voice("Hello?"), seeded, "sess-1", "chain-1")
        }

        /** The TTS lines recorded on the seeded turn. */
        fun recordedTts(): TranscriptTts = checkNotNull(store.getChain("chain-1")).turns.single().tts

        /** A completed output carrying [sessionId]; only the fields a scenario varies are parameters. */
        fun output(
            origin: TurnOrigin = TurnOrigin.VOICE,
            turnId: Long = 1L,
            finalReply: String? = "Done.",
            sessionId: String = "sess-1",
        ): TurnOutput {
            val trace = TurnTrace(origin.toActionOrigin(), turnId, clock = mono::nowMs).apply { turnStarted() }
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
    fun `voice reply records displayed and spoken once at audio start and not before`() {
        val fixture = Fixture()
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        assertTrue(fixture.stage.onTurnOutput(fixture.output(sessionId = "sess-1"), turnToken = token))
        assertTrue("nothing is recorded before audio starts", fixture.recordedTts().displayed.isEmpty())
        assertTrue(fixture.recordedTts().spoken.isEmpty())

        fixture.speech.lastHandle().fireStart(0)
        fixture.speech.lastHandle().fireStart(0)

        assertEquals(listOf("Done."), fixture.recordedTts().displayed)
        assertEquals(listOf("Done."), fixture.recordedTts().spoken)
        assertEquals(listOf("Done."), fixture.transcript.replyLines)
    }

    @Test
    fun `wait cue and app phrase stay out of the recorder displayed list`() {
        val fixture = Fixture()
        fixture.stage.onTurnStarted(TurnOrigin.VOICE)
        fixture.advance(2_500L)
        assertEquals(1, fixture.speech.handles.size)

        fixture.speech.lastHandle().fireStart(0)
        fixture.stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)
        fixture.speech.lastHandle().fireStart(0)

        assertTrue("wait cues and app phrases are not turn replies", fixture.recordedTts().displayed.isEmpty())
        assertTrue(fixture.recordedTts().spoken.isEmpty())
        assertEquals(
            "the overlay sink still receives both lines: the wait cue and the app phrase",
            listOf("One moment.", "Stop added."),
            fixture.transcript.replyLines,
        )
    }

    @Test
    fun `typed turn with speech enabled records displayed only and opens no speech batch`() {
        val fixture = Fixture()
        val token = fixture.stage.onTurnStarted(TurnOrigin.TYPED)

        assertTrue(
            fixture.stage.onTurnOutput(
                fixture.output(origin = TurnOrigin.TYPED, sessionId = "sess-1"),
                turnToken = token,
            ),
        )

        assertTrue("a typed turn never starts audio", fixture.speech.handles.isEmpty())
        assertEquals(listOf("Done."), fixture.recordedTts().displayed)
        assertTrue(fixture.recordedTts().spoken.isEmpty())
        assertEquals(listOf("Done."), fixture.transcript.replyLines)
    }

    @Test
    fun `voice turn with speech unavailable records displayed only`() {
        val fixture = Fixture()
        fixture.speech.enabled = false
        val token = fixture.stage.onTurnStarted(TurnOrigin.VOICE)

        assertTrue(fixture.stage.onTurnOutput(fixture.output(sessionId = "sess-1"), turnToken = token))

        assertTrue(fixture.speech.handles.isEmpty())
        assertEquals(listOf("Done."), fixture.recordedTts().displayed)
        assertTrue(fixture.recordedTts().spoken.isEmpty())
    }

    @Test
    fun `composite sink forwards the user line to overlay and recorder but reply lines stay overlay only`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        val sink = AssistantModule.provideTranscriptSink(recorder)
        ListeningOverlay.clearDialog()

        sink.onUserLine("typed hello")

        assertEquals("typed hello", ListeningOverlay.heardText)
        val seeded = TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = "Done.",
        )
        recorder.onTurn(TurnInput.voice("   "), seeded, "sess-1", "chain-1")
        val turn = checkNotNull(store.getChain("chain-1")).turns.single()
        assertEquals("the recorder consumed the forwarded user line", "typed hello", turn.input.text)

        sink.onReplyLine("shown reply")

        assertEquals(listOf("shown reply"), ListeningOverlay.messages)
        assertTrue(
            "reply lines are not bridged into the recorder",
            checkNotNull(store.getChain("chain-1")).turns.single().tts.displayed.isEmpty(),
        )
    }

    /** A completed output for the seeded turn, built the way [Fixture.output] builds it. */
    private fun completedOutput(origin: TurnOrigin): TurnOutput {
        val trace = TurnTrace(origin.toActionOrigin(), 1L).apply { turnStarted() }
        return TurnOutput(
            origin = origin,
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = "Done.",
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
            sessionId = "sess-1",
        )
    }

    private fun seedRecorder(recorder: SessionTranscriptRecorder) {
        val seeded = TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = "Done.",
        )
        recorder.onTurn(TurnInput.voice("Hello?"), seeded, "sess-1", "chain-1")
    }

    private fun recordedProviderTts(store: SessionTranscriptStore): TranscriptTts =
        checkNotNull(store.getChain("chain-1")).turns.single().tts

    @Test
    fun `provideStage with recorder records a typed turn displayed line through the production hooks`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        seedRecorder(recorder)
        val speech = FakeStageSpeech()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val settings = AssistantSettings(FakeSharedPreferences()).also {
                it.setVoiceLanguage(VoiceLanguage.EN)
            }
            val stage = AssistantModule.provideStage(
                settings = settings,
                speech = speech,
                cardSurface = FakeCardSurface(),
                scope = scope,
                transcript = RecordingTranscript(),
                listeningOutput = RecordingListening(),
                callDialer = RecordingDialer(),
                liveContext = LiveContextProvider.Empty,
                bridge = Provider { mockk<AssistantVoiceBridge>(relaxed = true) },
                recorder = recorder,
            )

            val token = stage.onTurnStarted(TurnOrigin.TYPED)
            assertTrue(stage.onTurnOutput(completedOutput(TurnOrigin.TYPED), turnToken = token))

            assertTrue("a typed turn never starts audio", speech.handles.isEmpty())
            assertEquals(listOf("Done."), recordedProviderTts(store).displayed)
            assertTrue(recordedProviderTts(store).spoken.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `provideStage with recorder records a voice turn displayed and spoken lines at audio start`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        seedRecorder(recorder)
        val speech = FakeStageSpeech()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val settings = AssistantSettings(FakeSharedPreferences()).also {
                it.setVoiceLanguage(VoiceLanguage.EN)
            }
            val stage = AssistantModule.provideStage(
                settings = settings,
                speech = speech,
                cardSurface = FakeCardSurface(),
                scope = scope,
                transcript = RecordingTranscript(),
                listeningOutput = RecordingListening(),
                callDialer = RecordingDialer(),
                liveContext = LiveContextProvider.Empty,
                bridge = Provider { mockk<AssistantVoiceBridge>(relaxed = true) },
                recorder = recorder,
            )

            val token = stage.onTurnStarted(TurnOrigin.VOICE)
            assertTrue(stage.onTurnOutput(completedOutput(TurnOrigin.VOICE), turnToken = token))
            assertTrue("nothing is recorded before audio starts", recordedProviderTts(store).displayed.isEmpty())
            assertTrue(recordedProviderTts(store).spoken.isEmpty())

            speech.lastHandle().fireStart(0)

            assertEquals(listOf("Done."), recordedProviderTts(store).displayed)
            assertEquals(listOf("Done."), recordedProviderTts(store).spoken)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `provideLlmClient wraps the delegate in a recording client`() {
        val settings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
        }

        val client = AssistantModule.provideLlmClient(
            openRouterClient = mockk<OpenRouterClient>(relaxed = true),
            connections = mockk<LlmConnectionResolver>(relaxed = true),
            settings = settings,
            transcript = mockk<SessionTranscriptRecorder>(relaxed = true),
        )

        assertTrue("every LLM round must reach the transcript recorder", client is RecordingLlmClient)
    }

    @Test
    fun `provideConversationStore passes the transcript recorder to the store`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val wall = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        val screen = FakeScreen()
        val recorder = mockk<SessionTranscriptRecorder>(relaxed = true)
        val assembler = ContextAssembler(
            settings = settings,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            screenState = screen,
            powertrainProvider = { Powertrain.ELECTRIC },
            carPassportProvider = { "" },
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, RunnerFixture.UTC),
        )
        val store = AssistantModule.provideConversationStore(
            settings = settings,
            screenState = screen,
            assembler = assembler,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            compactor = Compactor(),
            transcript = recorder,
        )

        val conversation = store.acquire()

        verify(exactly = 1) { recorder.onSessionBound(conversation.id, conversation.chainId) }
    }
}
