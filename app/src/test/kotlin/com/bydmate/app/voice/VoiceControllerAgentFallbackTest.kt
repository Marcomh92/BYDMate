package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.AssistantMessage
import com.bydmate.app.agent.AssistantMessageKind
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.testCardEmissionGate
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.ui.overlay.ChoiceOverlayManager
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.util.appStringsOver
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Coverage for the LLM-agent fallback wired into VoiceController's continuous-session
 * transcript path (Task 6): an utterance the local NLU/automation resolvers cannot match is
 * handed to AgentOrchestrator.ask(). Each test drives the continuous session with a single
 * scripted ContinuousAsrEvent.Utterance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerAgentFallbackTest {

    /** Virtual-time scheduler behind every controller built here (JUnit creates a fresh test
     *  instance per method, so the scheduler is fresh per test too). */
    private val testScheduler = TestCoroutineScheduler()

    /** A relaxed TtsEngine mock's `speaking` StateFlow<Boolean> property, being a mocked
     *  interface itself, has no real backing state -- its collect() completes without ever
     *  emitting. VoiceController's scheduleClear() awaits `speaking.first { !it }` after every
     *  terminal outcome, so an unstubbed `speaking` throws NoSuchElementException on that
     *  background job. A real StateFlow backing it (already false) lets first{} match immediately. */
    private fun quietTtsEngine(): TtsEngine = mockk<TtsEngine>(relaxed = true) {
        every { speaking } returns MutableStateFlow(false)
    }

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    /** Virtual-time await: VoiceController's scope runs on a StandardTestDispatcher over
     *  [testScheduler] (assigned via the `coroutineDispatcher` seam right after construction,
     *  before the lazy scope is first used), so this drains tasks due now and then advances
     *  the virtual clock in small steps until [condition] holds or the virtual timeout
     *  elapses. Advancing only as far as the condition needs keeps later timers (reading
     *  dwell, idle reset, speak-start grace) at their production offsets. */
    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        var waitedMs = 0L
        while (true) {
            testScheduler.runCurrent()
            if (condition()) return
            if (waitedMs >= timeoutMs) fail("condition not met within ${timeoutMs}ms (virtual time)")
            testScheduler.advanceTimeBy(20L)
            waitedMs += 20L
        }
    }

    /** Advances virtual time by [ms] and runs everything due in that window. For negative
     *  assertions: the relevant production delay/window has fully elapsed (in virtual time),
     *  so anything it would have done is now observable. */
    private fun advanceVirtualTime(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    /** `listening` flips true synchronously inside onPttPressed(), before the session coroutine
     *  has actually started running on its dispatcher -- so waiting on `listening` alone races
     *  with FakeContinuousAsr's collector subscribing. subscriptionCount is the real barrier: a
     *  tryEmit before any collector attaches (replay = 0) is simply lost. */
    private fun awaitSubscribed(events: MutableSharedFlow<*>) = awaitTrue { events.subscriptionCount.value >= 1 }

    /** Same idea as [awaitTrue] but for a block of mockk verifications, which throw
     *  AssertionError on mismatch rather than returning a Boolean. */
    private fun awaitVerify(timeoutMs: Long = 10_000L, block: () -> Unit) {
        var waitedMs = 0L
        var lastError: Throwable? = null
        while (true) {
            testScheduler.runCurrent()
            try {
                block()
                return
            } catch (t: Throwable) {
                lastError = t
                if (waitedMs >= timeoutMs) break
                testScheduler.advanceTimeBy(20L)
                waitedMs += 20L
            }
        }
        block() // let the final failure surface with mockk's own message
        lastError?.let { throw it }
    }

    /** End-of-routing barrier: the utterance is journaled AND the routing job's finally has run
     *  (routingJob is assigned before the job starts and cleared only in that finally), so the
     *  whole agent turn -- ask, speak, queue, orb, journal -- is over. "Nothing happened" and
     *  "exactly once" checks run after it, never after a fixed sleep. */
    private fun awaitRouted(controller: VoiceController, journal: VoiceJournal) =
        awaitTrue { journal.entries.value.isNotEmpty() && controller.routingJobForTest() == null }

    @Suppress("LongParameterList") // test factory: every collaborator is an overridable default
    private fun makeController(
        agentOrchestrator: AgentOrchestrator,
        dispatcher: ActionDispatcher = mockk(relaxed = true),
        ttsEnabled: Boolean = false,
        ttsEngine: TtsEngine = quietTtsEngine(),
        journal: VoiceJournal = VoiceJournal(),
        agentIdentity: () -> AgentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
        continuousAsr: ContinuousAsr = FakeContinuousAsr(),
        cardGate: CardEmissionGate? = null,
        closeAfterCommandAnswer: Boolean? = null,
    ): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled
        if (closeAfterCommandAnswer != null) {
            every { gate.closeAfterCommand() } returns closeAfterCommandAnswer
        }

        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { /* empty — completes immediately */ }

        val earcon = mockk<VoiceEarcon>(relaxed = true)

        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        // Default: no pending agent question (individual tests override AFTER construction).
        coEvery { agentOrchestrator.expectsFollowUp() } returns false
        // Mic-session seam: startContinuousSession() stamps the trigger, the session
        // teardown / hard stop clears it. Both are direct calls, so a strict mock must answer.
        every { agentOrchestrator.markTriggered() } just Runs
        every { agentOrchestrator.clearTrigger() } just Runs

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, agentOrchestrator, mockk<Context>(relaxed = true), ttsEngine, journal, continuousAsr,
            agentIdentity = agentIdentity,
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
        // Virtual-time seam: must be set before the lazy scope is first used.
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
        if (cardGate != null) controller.injectCardEmissionGate(cardGate)
        return controller
    }

    @Test fun `agent Answer becomes AgentAnswer state, earcon ok, orchestrator called once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("Заряд 80%")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val presentedCount = AtomicInteger(0)
        val presentedText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> presentedCount.incrementAndGet(); presentedText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.AgentAnswer("Заряд 80%"), controller.state.value)
        coVerify(exactly = 1) { agentOrchestrator.ask("навигатор", any(), any(), any()) }
        assertEquals(1, presentedCount.get())
        assertEquals("Заряд 80%", presentedText.get())
    }

    @Test fun `agent Disabled degrades to pre-agent NotUnderstood`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Disabled

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.NotUnderstood("навигатор"), controller.state.value)
    }

    @Test fun `agent Error maps to Blocked with the agent message`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Error("нет сети")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(VoiceUiState.Blocked("нет сети"), controller.state.value)
    }

    @Test fun `recognized final never reaches the agent fallback`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("не должно вызваться")

        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)

        // "закрой окна" resolves to a built-in command ("车窗关闭"), so the fast-path handles it.
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, dispatcher = dispatcher, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitRouted(controller, journal)

        coVerify(exactly = 0) { agentOrchestrator.ask(any(), any(), any(), any()) }
    }

    // NOTE: a "blank final transcript reaches agentFallback and gets a spoken/orb Не понял"
    // test previously lived here. On the continuous path SelfEchoFilter.isEcho() unconditionally
    // treats an empty-after-normalization transcript as garbage echo (see SelfEchoFilter.kt) and
    // routeUtterance() returns before agentFallback() is ever reached, and AgentNameMatcher.
    // stripLeadingName() deliberately leaves a name-only utterance unchanged (never reduces it to
    // blank) -- so agentFallback's own isBlank() branch (VoiceController.kt:624) is structurally
    // unreachable from the continuous session. No continuous equivalent exists; removed rather
    // than re-plumbed. See vosk-task-2-report.md for the full trace.

    @Test fun `agent answer is spoken when tts enabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("ответ")
        val ttsEngine = quietTtsEngine()

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val presentedCount = AtomicInteger(0)
        controller.showAnswerHook = { presentedCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { ttsEngine.speak("ответ") }
        assertEquals(1, presentedCount.get())
    }

    @Test fun `agent answer is not spoken when tts disabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("ответ")
        val ttsEngine = quietTtsEngine()

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val presentedCount = AtomicInteger(0)
        controller.showAnswerHook = { presentedCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify(exactly = 0) { ttsEngine.speak(any()) }
        assertEquals(1, presentedCount.get())
    }

    // --- Task 2: VoiceJournal wiring on the agent path ---

    @Test fun `agent Answer records an AGENT-OK journal entry, orb dialog shown exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("Заряд 80%")
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        val answerCount = AtomicInteger(0)
        controller.showAnswerHook = { answerCount.incrementAndGet() }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.OK, entry.outcome)
        // The Answer branch feeds the orb directly (not through announce()) — must not double-fire.
        assertEquals(1, answerCount.get())
    }

    /** Wave 1: the journal entry carries the tools that ran and the spoken answer, so the
     *  diagnostic dump can show what the agent actually did, not just that it replied. */
    @Test fun `agent Answer journal entry carries tool outcomes and the answer text`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer(
            "Окна закрыты",
            listOf(
                com.bydmate.app.agent.AgentToolOutcome("get_vehicle_state", true),
                com.bydmate.app.agent.AgentToolOutcome("vehicle_control", false),
            ),
        )
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals("Окна закрыты", entry.answer)
        assertEquals(listOf("get_vehicle_state", "vehicle_control"), entry.tools.map { it.name })
        assertEquals(listOf(true, false), entry.tools.map { it.ok })
    }

    @Test fun `agent Error records an AGENT-ERROR journal entry with the agent message as reason`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Error("нет сети")
        val journal = VoiceJournal()

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        val entry = journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, entry.outcome)
        assertEquals("нет сети", entry.reason)
    }

    @Test fun `agent Disabled shows the not-understood orb dialog exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Disabled

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val answerCount = AtomicInteger(0)
        val answerText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> answerCount.incrementAndGet(); answerText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(1, answerCount.get())
        assertEquals("Не понял: «навигатор»", answerText.get())
    }

    @Test fun `agent Error shows the block orb dialog with the agent message exactly once`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Error("нет сети")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, continuousAsr = fakeAsr)
        val answerCount = AtomicInteger(0)
        val answerText = AtomicReference<String?>(null)
        controller.showAnswerHook = { text -> answerCount.incrementAndGet(); answerText.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(1, answerCount.get())
        assertEquals("Услышал: «навигатор». Отказ: нет сети", answerText.get())
    }

    // NOTE: "blank final transcript shows the not-understood orb dialog exactly once" and
    // "blank final transcript speaks Не понял when tts enabled" previously lived here (Task 4:
    // every terminal outcome is also spoken, not only shown as an overlay). Removed for the same
    // reason as the third blank-transcript test above -- agentFallback's isBlank() branch is
    // unreachable from the continuous session, so there is nothing left for these to exercise.

    @Test fun `starting a session stops ongoing tts`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Disabled
        val ttsEngine = quietTtsEngine()

        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEngine = ttsEngine,
        )
        controller.onPttPressed()

        awaitVerify { verify { ttsEngine.stop() } }
    }

    // --- Task 5: pending agent question outranks NLU ---

    @Test fun `follow-up answer bypasses NLU and reaches the agent verbatim`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        // "закрой все окна" is NLU-resolvable — with a pending agent question it must
        // NOT dispatch; it is the answer to the question.
        val controller = makeController(agentOrchestrator = agentOrchestrator, journal = journal, dispatcher = dispatcher, continuousAsr = fakeAsr)
        coEvery { agentOrchestrator.expectsFollowUp() } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("Готово")

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой все окна"))
        awaitRouted(controller, journal)

        coVerify(exactly = 1) { agentOrchestrator.ask("закрой все окна", any(), any(), any()) }
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }

    // --- Wave K, Task 6: streaming reply sentences into the TTS queue and orb ---

    @Test fun `streamed sentences go to queue and final speak is skipped`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val onSentence = invocation.args[3] as ((String) -> Unit)?
            onSentence?.invoke("Первое.")
            onSentence?.invoke("Второе.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { queue.enqueue("Первое.") }
        verify { queue.enqueue("Второе.") }
        verify { queue.finish() }
        verify(exactly = 0) { ttsEngine.speak(any()) }
    }

    @Test fun `no streamed sentences falls back to legacy speak`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer("Ответ.")

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        verify { ttsEngine.speak("Ответ.") }
    }

    @Test fun `queue failing to start falls back to legacy speak even with streamed sentences`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val onSentence = invocation.args[3] as ((String) -> Unit)?
            onSentence?.invoke("Первое.")
            onSentence?.invoke("Второе.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        // The queue never started, so the turn must not go silent: legacy speak() takes over.
        verify { ttsEngine.speak("Первое. Второе.") }
    }

    @Test fun `overlay is updated incrementally via showMessagesHook, fallback single answer otherwise`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "Первое.", false))
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, "Первое. Второе.", true))
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val messagesHookCalls = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> messagesHookCalls.add(msgs.toList()) }
        val answerHookCalls = mutableListOf<String>()
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(listOf("Первое."), listOf("Первое. Второе.")), messagesHookCalls.toList())
        assertTrue("fallback showAnswerHook must not fire when messages arrived", answerHookCalls.isEmpty())
    }

    @Test fun `no messages falls back to single showAnswerHook`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val onSentence = invocation.args[3] as ((String) -> Unit)?
            onSentence?.invoke("Первое.")
            AgentResult.Answer("Первое. Второе.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = mutableListOf<String>()
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf("Первое. Второе."), answerHookCalls)
    }

    @Test fun `filler goes to the TTS queue only and never into the orb answer text`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            secondArg<((String) -> Unit)?>()?.invoke("Сейчас посмотрю.")
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Нашёл.")
            // No onMessage snapshots: the orb falls back to the single final answer row.
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        // The final showAnswerHook fallback is the last step of the answer branch.
        awaitTrue { answerHookCalls.size == 1 }

        verify { queue.enqueue("Сейчас посмотрю.") }
        verify { queue.enqueue("Нашёл.") }
        assertEquals(listOf("Нашёл."), answerHookCalls.toList())
        verify(exactly = 0) { ttsEngine.speak(any()) }
    }

    // The filler must not itself count as the answer being queued: if it is accepted but the
    // answer sentence is then rejected by the queue, the driver must still hear the real answer
    // via the legacy speak() fallback, not just the filler.
    @Test fun `filler accepted, answer sentence rejected, final answer still spoken via fallback`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        every { ttsEngine.startQueue() } returns queue
        every { queue.enqueue("Сейчас посмотрю.") } returns true
        every { queue.enqueue("Нашёл.") } returns false
        every { ttsEngine.speak(any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            secondArg<((String) -> Unit)?>()?.invoke("Сейчас посмотрю.")
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Нашёл.")
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        // The final showAnswerHook fallback carries result.text, right after the speak() fallback --
        // same completion signal as "filler goes to the TTS queue only" above.
        awaitTrue { answerHookCalls.size == 1 }

        verify { queue.enqueue("Сейчас посмотрю.") }
        verify { queue.enqueue("Нашёл.") } // the answer sentence was attempted, not skipped
        verify(exactly = 1) { ttsEngine.speak("Нашёл.") }
    }

    @Test fun `with TTS off there is no filler at all`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val fillerCallback = AtomicReference<((String) -> Unit)?>({ _ -> })
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            fillerCallback.set(secondArg<((String) -> Unit)?>())
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Нашёл.")
            AgentResult.Answer("Нашёл.", emptyList())
        }

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        val answerHookCalls = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answerHookCalls.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        awaitTrue { answerHookCalls.size == 1 }

        assertEquals(null, fillerCallback.get())
        assertEquals(listOf("Нашёл."), answerHookCalls.toList())
        verify(exactly = 0) { ttsEngine.startQueue() }
    }

    // Hard stop (orb press) aborts the answer mid-stream: the half answer leaves the dialog (it
    // would flash again on the next open), the turn is journaled as a hard stop, never a barge-in.
    @Test fun `hard stop mid-stream clears the half answer and journals a hard stop`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            thirdArg<((AssistantMessage) -> Unit)?>()?.invoke(
                AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "Маршрут проходит", false),
            )
            kotlinx.coroutines.awaitCancellation()
        }
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator,
            journal = journal,
            continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("Лео", AgentPersona.NAVIGATOR) },
        )
        val shown = AtomicReference<String?>(null)
        controller.showMessagesHook = { msgs -> shown.set(msgs.lastOrNull()) }
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        controller.clearDialogHook = { cleared.set(true); shown.set(null) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))
        awaitTrue { shown.get() != null }

        controller.onPttPressed()

        awaitTrue { !controller.listening.value && controller.routingJobForTest() == null }
        assertTrue(cleared.get())
        assertEquals(null, shown.get())
        awaitTrue { journal.entries.value.any { it.refusal == VoiceRefusal.HARD_STOP } }
        assertTrue(journal.entries.value.none { it.refusal == "barge_in" })
    }

    private val longAnswer = "Маршрут проходит через центр, дальше по набережной. ".repeat(4)

    // A driver with TTS off has to READ the answer: a long one must stay up long enough for that,
    // so the dwell scales with its length instead of the fixed six seconds.
    @Test fun `a long unspoken answer stays on screen past the fixed dwell`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer(longAnswer)
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEnabled = false, continuousAsr = fakeAsr)
        controller.dialogClearDelayMs = 50L
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        val shown = AtomicReference<String?>(null)
        controller.clearDialogHook = { cleared.set(true) }
        controller.showAnswerHook = { text -> shown.set(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))
        awaitTrue { shown.get() != null }

        advanceVirtualTime(600)
        assertTrue("the answer was cleared before it could be read", !cleared.get())
    }

    // Spoken aloud, the same answer keeps the fixed dwell after the speech ends: the driver
    // listened to it, there is nothing left to read.
    @Test fun `a spoken answer keeps the fixed dwell`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Answer(longAnswer)
        coEvery { agentOrchestrator.noteAction(any()) } returns Unit
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        every { ttsEngine.speak(any()) } returns true

        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, ttsEnabled = true,
            ttsEngine = ttsEngine, continuousAsr = fakeAsr)
        controller.dialogClearDelayMs = 50L
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        controller.clearDialogHook = { cleared.set(true) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи про маршрут"))

        awaitTrue { cleared.get() }
    }

    // --- Round A: spoken outcomes in the voice language ---

    @Test fun `DE identity speaks DE notUnderstood when agent is disabled`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Disabled
        val ttsEngine = quietTtsEngine()
        val spoken = io.mockk.slot<String>()
        every { ttsEngine.speak(capture(spoken)) } returns true

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.DE) },
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("was ist das"))
        awaitRouted(controller, journal)

        val ruPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не понял", kotlin.random.Random(it)) }
            .toSet()
        assertEquals(VoiceLanguage.DE.notUnderstood, spoken.captured)
        assertTrue(spoken.captured !in ruPool)
    }

    @Test fun `DE identity speaks DE failed when agent returns Error`() {
        val agentOrchestrator = mockk<AgentOrchestrator>()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Error("network")
        val ttsEngine = quietTtsEngine()
        val spoken = io.mockk.slot<String>()
        every { ttsEngine.speak(capture(spoken)) } returns true

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.DE) },
        )
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("was ist das"))
        awaitRouted(controller, journal)

        val ruPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не получилось", kotlin.random.Random(it)) }
            .toSet()
        assertEquals(VoiceLanguage.DE.failed, spoken.captured)
        assertTrue(spoken.captured !in ruPool)
    }

    @Test fun `RU identity still speaks Russian persona phrases on agent Disabled and Error`() {
        val ruNotUnderstoodPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не понял", kotlin.random.Random(it)) }
            .toSet()
        val ruFailedPool = (0 until 500)
            .map { AgentPersona.NAVIGATOR.spokenPhrase("Не получилось", kotlin.random.Random(it)) }
            .toSet()

        // Disabled path
        run {
            val agentOrchestrator = mockk<AgentOrchestrator>()
            coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Disabled
            val ttsEngine = quietTtsEngine()
            val spoken = io.mockk.slot<String>()
            every { ttsEngine.speak(capture(spoken)) } returns true
            val fakeAsr = FakeContinuousAsr()
            val journal = VoiceJournal()
            val controller = makeController(
                agentOrchestrator = agentOrchestrator, journal = journal,
                ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
                agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.RU) },
            )
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitSubscribed(fakeAsr.events)
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
            awaitRouted(controller, journal)

            assertTrue(spoken.captured in ruNotUnderstoodPool)
            assertTrue(spoken.captured != VoiceLanguage.DE.notUnderstood)
        }

        // Error path
        run {
            val agentOrchestrator = mockk<AgentOrchestrator>()
            coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } returns AgentResult.Error("нет сети")
            val ttsEngine = quietTtsEngine()
            val spoken = io.mockk.slot<String>()
            every { ttsEngine.speak(capture(spoken)) } returns true
            val fakeAsr = FakeContinuousAsr()
            val journal = VoiceJournal()
            val controller = makeController(
                agentOrchestrator = agentOrchestrator, journal = journal,
                ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
                agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.RU) },
            )
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitSubscribed(fakeAsr.events)
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
            awaitRouted(controller, journal)

            assertTrue(spoken.captured in ruFailedPool)
            assertTrue(spoken.captured != VoiceLanguage.DE.failed)
        }
    }

    // --- U4: speech-delayed cards (SpeechHold lifecycle through VoiceController) ---

    private fun holdWeatherCard(id: String) = AssistantCard.Weather(
        cardId = id,
        location = "Riga",
        tempC = 18,
        feelsC = null,
        summary = "Clear",
        windMs = null,
        humidityPct = null,
        days = emptyList(),
    )

    private fun holdRig(): Triple<CardEmissionGate, SessionSurfaceLease, FakeCardPresenter> {
        val lease = SessionSurfaceLease(ChoiceClock { 0L })
        val gate = testCardEmissionGate(testCardSurfaceArbiter(lease))
        return Triple(gate, lease, FakeCardPresenter())
    }

    /** Fake streamed queue: [played] gates awaitPlayed(), the speech-start listener is captured. */
    private class HoldQueue {
        val played = CompletableDeferred<Unit>()

        @Volatile var speechStartListener: (() -> Unit)? = null

        @Volatile var enqueueResult = true

        val queue: TtsEngine.SpeechQueue = mockk<TtsEngine.SpeechQueue>(relaxed = true).also { q ->
            every { q.enqueue(any()) } answers { enqueueResult }
            every { q.finish() } just Runs
            coEvery { q.awaitPlayed() } coAnswers { played.await() }
            every { q.setSpeechStartListener(any()) } answers {
                speechStartListener = invocation.args[0] as (() -> Unit)?
            }
        }
    }

    private fun startHoldSession(controller: VoiceController, fakeAsr: FakeContinuousAsr) {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
    }

    @Test fun `queued turn defers the card until the queue speech-start listener fires`() {
        val (gate, lease, presenter) = holdRig()
        val card = holdWeatherCard("weather-queued")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Погода ясная.")
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue("held card must not be on screen before speech starts", presenter.shown.isEmpty())
        assertTrue("held card must hold its queue lease", lease.activeCount() > 0)

        holdQueue.speechStartListener?.invoke()
        awaitTrue { presenter.shown == listOf(card) }

        // Completing playback lets the hold watcher finish; the card shows exactly once.
        holdQueue.played.complete(Unit)
        advanceVirtualTime(50L)
        assertEquals(1, presenter.shown.size)
    }

    @Test fun `queued silent success flushes the held card when playback settles`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-silent-queued")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Погода ясная.")
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertTrue(presenter.shown.isEmpty())

        holdQueue.played.complete(Unit)
        awaitTrue { presenter.shown == listOf(card) }

        // The finished hold is cleared, not tombstoned: a later publish goes straight
        // to screen instead of UNAVAILABLE (cancelled-unfinished) or DEFERRED (still held).
        val after = holdWeatherCard("weather-after-flush")
        assertEquals(CardDisposition.SHOWN, gate.publish("get_weather", presenter, after))
        assertEquals(listOf(card, after), presenter.shown)
    }

    @Test fun `legacy speak audio-start callback releases the held card`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-legacy")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val callbacks = Collections.synchronizedList(mutableListOf<(() -> Unit)?>())
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        every { ttsEngine.speak(any(), any()) } answers {
            callbacks += invocation.args[1] as (() -> Unit)?
            true
        }
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            AgentResult.Answer("Ответ.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(presenter.shown.isEmpty())
        awaitTrue { callbacks.isNotEmpty() }
        callbacks[0]?.invoke()
        awaitTrue { presenter.shown == listOf(card) }
    }

    @Test fun `legacy watchdog flushes the held card when audio never starts`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-watchdog")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        every { ttsEngine.speak(any(), any()) } returns true
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            AgentResult.Answer("Ответ.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        controller.speechHoldWatchdogMs = 2_000L
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertTrue(presenter.shown.isEmpty())

        advanceVirtualTime(2_100L)
        awaitTrue { presenter.shown == listOf(card) }
    }

    @Test fun `refused legacy speak flushes the held card on a successful turn`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-refused")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        every { ttsEngine.speak(any(), any()) } returns false
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            AgentResult.Answer("Ответ.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(card), presenter.shown)
    }

    @Test fun `hard stop mid-ask discards the held card and its lease`() {
        val (gate, lease, presenter) = holdRig()
        val card = holdWeatherCard("weather-hardstop")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            kotlinx.coroutines.awaitCancellation()
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitTrue { dispositions.isNotEmpty() }
        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(presenter.shown.isEmpty())
        assertTrue(lease.activeCount() > 0)

        controller.onPttPressed()
        awaitTrue { !controller.listening.value && controller.routingJobForTest() == null }
        advanceVirtualTime(100L)

        assertTrue("hard-stopped held card must never appear", presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
    }

    @Test fun `disabled result discards the held card and its lease`() {
        val (gate, lease, presenter) = holdRig()
        val card = holdWeatherCard("weather-disabled")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            AgentResult.Disabled
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
    }

    @Test fun `without an injected gate the card publishes immediately during the ask`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-nogate")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val shownAtPublish = AtomicInteger(-1)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            shownAtPublish.set(presenter.shown.size)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Погода ясная.")
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.SHOWN), dispositions.toList())
        assertEquals(1, shownAtPublish.get())
        assertEquals(listOf(card), presenter.shown)
    }

    @Test fun `with the gate injected but tts off the card still publishes immediately`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-ttsoff")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val shownAtPublish = AtomicInteger(-1)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            shownAtPublish.set(presenter.shown.size)
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = false, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.SHOWN), dispositions.toList())
        assertEquals(1, shownAtPublish.get())
        verify(exactly = 0) { ttsEngine.startQueue() }
    }

    @Test fun `play music close flushes the closing turn held card exactly once`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-playmusic")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Включаю музыку.")
            AgentResult.Answer(
                "Включаю музыку.",
                listOf(com.bydmate.app.agent.AgentToolOutcome("play_music", true)),
            )
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertTrue(presenter.shown.isEmpty())

        holdQueue.played.complete(Unit)
        awaitTrue { presenter.shown == listOf(card) }
        advanceVirtualTime(100L)
        assertEquals(1, presenter.shown.size)
    }

    @Test fun `play music close surviving into a newer turn never flushes the newer hold`() {
        val (gate, lease, presenter) = holdRig()
        val card1 = holdWeatherCard("weather-turn1")
        val card2 = holdWeatherCard("weather-turn2")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val askCount = AtomicInteger(0)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue1 = HoldQueue()
        val queue2 = HoldQueue()
        val pendingQueues = mutableListOf(queue1.queue, queue2.queue)
        every { ttsEngine.startQueue() } answers { pendingQueues.removeAt(0) }
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val onSentence = invocation.args[3] as ((String) -> Unit)?
            if (askCount.incrementAndGet() == 1) {
                dispositions += gate.publish("get_weather", presenter, card1)
                onSentence?.invoke("Первое.")
                AgentResult.Answer(
                    "Первое.",
                    listOf(com.bydmate.app.agent.AgentToolOutcome("play_music", true)),
                )
            } else {
                dispositions += gate.publish("get_weather", presenter, card2)
                onSentence?.invoke("Второе.")
                AgentResult.Answer("Второе.")
            }
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(presenter.shown.isEmpty())

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        awaitTrue { dispositions.size == 2 }
        assertEquals(listOf(CardDisposition.DEFERRED, CardDisposition.DEFERRED), dispositions.toList())
        assertTrue("turn2 card must still be held in its own hold", presenter.shown.isEmpty())

        queue1.played.complete(Unit)
        awaitTrue { lease.activeCount() == 0 }
        advanceVirtualTime(200L)

        assertTrue("neither turn card may appear", presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
    }

    @Test fun `stale legacy watcher deadline never clears a newer turn hold`() {
        val (gate, _, presenter) = holdRig()
        val card1 = holdWeatherCard("weather-stale1")
        val card2 = holdWeatherCard("weather-stale2")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val callbacks = Collections.synchronizedList(mutableListOf<(() -> Unit)?>())
        val askCount = AtomicInteger(0)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        every { ttsEngine.speak(any(), any()) } answers {
            callbacks += invocation.args[1] as (() -> Unit)?
            true
        }
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            val card = if (askCount.incrementAndGet() == 1) card1 else card2
            dispositions += gate.publish("get_weather", presenter, card)
            AgentResult.Answer("Ответ.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        controller.speechHoldWatchdogMs = 2_000L
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        awaitTrue { callbacks.isNotEmpty() }
        assertTrue(presenter.shown.isEmpty())

        controller.speechHoldWatchdogMs = 100_000L
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("что там на трассе"))
        awaitTrue { callbacks.size == 2 }

        advanceVirtualTime(2_100L)
        testScheduler.runCurrent()
        assertTrue("stale watcher must not flush or clear the newer hold", presenter.shown.isEmpty())

        callbacks[1]?.invoke()
        awaitTrue { presenter.shown == listOf(card2) }
        assertEquals(listOf(CardDisposition.DEFERRED, CardDisposition.DEFERRED), dispositions.toList())
    }

    @Test fun `gate injected but queue refuses to start publishes the card immediately`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-noqueue")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val shownAtPublish = AtomicInteger(-1)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } returns null
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            shownAtPublish.set(presenter.shown.size)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Погода ясная.")
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.SHOWN), dispositions.toList())
        assertEquals(1, shownAtPublish.get())
    }

    @Test fun `gate injected but queue start throws publishes the card immediately`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-queue-throws")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val shownAtPublish = AtomicInteger(-1)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        every { ttsEngine.startQueue() } throws IllegalStateException("model gone")
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            shownAtPublish.set(presenter.shown.size)
            AgentResult.Answer("Погода ясная.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.SHOWN), dispositions.toList())
        assertEquals(1, shownAtPublish.get())
    }

    @Test fun `agent error discards the held card and its lease`() {
        val (gate, lease, presenter) = holdRig()
        val card = holdWeatherCard("weather-error")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Погода ясная.")
            AgentResult.Error("нет сети")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
    }

    @Test fun `close-after-command auto-close flushes the closing turn held card`() {
        val (gate, _, presenter) = holdRig()
        val card = holdWeatherCard("weather-autoclose")
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            gate.publish("get_weather", presenter, card)
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("Готово.")
            AgentResult.Answer("Готово.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
            closeAfterCommandAnswer = true,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertTrue(presenter.shown.isEmpty())

        holdQueue.played.complete(Unit)
        awaitTrue { presenter.shown == listOf(card) }
        advanceVirtualTime(100L)
        assertEquals(1, presenter.shown.size)
    }

    @Test fun `barge-in while audible discards the held card and its lease`() {
        val (gate, lease, presenter) = holdRig()
        val card = holdWeatherCard("weather-bargein")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val holdQueue = HoldQueue()
        every { ttsEngine.startQueue() } returns holdQueue.queue
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            dispositions += gate.publish("get_weather", presenter, card)
            kotlinx.coroutines.awaitCancellation()
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitTrue { dispositions.isNotEmpty() }
        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(lease.activeCount() > 0)

        every { ttsEngine.audible() } returns true
        controller.onPttPressed()
        awaitTrue { lease.activeCount() == 0 }
        advanceVirtualTime(100L)

        assertTrue("barge-in must discard the held card", presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
    }

    @Test fun `choice tap turn discards the stale held card and only the tap turn card appears`() {
        val (gate, lease, presenter) = holdRig()
        val card1 = holdWeatherCard("weather-before-tap")
        val card2 = holdWeatherCard("weather-after-tap")
        val dispositions = Collections.synchronizedList(mutableListOf<CardDisposition>())
        val askTranscripts = Collections.synchronizedList(mutableListOf<String>())
        val askCount = AtomicInteger(0)
        val agentOrchestrator = mockk<AgentOrchestrator>()
        val ttsEngine = quietTtsEngine()
        val queue1 = HoldQueue()
        val queue2 = HoldQueue()
        val pendingQueues = mutableListOf(queue1.queue, queue2.queue)
        every { ttsEngine.startQueue() } answers { pendingQueues.removeAt(0) }
        coEvery { agentOrchestrator.ask(any(), any(), any(), any()) } coAnswers {
            askTranscripts += invocation.args[0] as String
            val onSentence = invocation.args[3] as ((String) -> Unit)?
            if (askCount.incrementAndGet() == 1) {
                dispositions += gate.publish("get_weather", presenter, card1)
                onSentence?.invoke("Первое.")
            } else {
                dispositions += gate.publish("get_weather", presenter, card2)
                onSentence?.invoke("Второе.")
            }
            AgentResult.Answer("Ответ.")
        }

        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = makeController(
            agentOrchestrator = agentOrchestrator, journal = journal,
            ttsEnabled = true, ttsEngine = ttsEngine, continuousAsr = fakeAsr, cardGate = gate,
        )
        val choiceClock = ChoiceClock { 0L }
        val sessions = ChoiceSessionManager(
            object : ChoicePresenter {
                override fun isAvailable(): Boolean = true
                override fun show(session: ChoiceSession): Boolean = true
                override fun hide(choiceId: String) = Unit
            },
            choiceClock,
            ChoiceSelectionBridge(choiceClock),
        )
        val overlay = mockk<ChoiceOverlayManager>(relaxed = true)
        var onTapped: ((String) -> Unit)? = null
        every { overlay.onOptionTapped = any() } answers { onTapped = firstArg() }
        controller.injectChoice(sessions, overlay)
        assertTrue("injectChoice must wire the tap callback", onTapped != null)

        startHoldSession(controller, fakeAsr)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertEquals(listOf(CardDisposition.DEFERRED), dispositions.toList())
        assertTrue(presenter.shown.isEmpty())

        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        onTapped?.invoke("o1")
        awaitTrue { dispositions.size == 2 }
        assertEquals("вариант 1", askTranscripts[1])

        // Settling the stale turn's playback must not resurrect its discarded card;
        // only the tap turn's own card flushes when its playback settles.
        queue1.played.complete(Unit)
        queue2.played.complete(Unit)
        awaitTrue { presenter.shown == listOf(card2) }
        advanceVirtualTime(100L)
        assertEquals(listOf(card2), presenter.shown)
        assertEquals(listOf(CardDisposition.DEFERRED, CardDisposition.DEFERRED), dispositions.toList())
    }
}
