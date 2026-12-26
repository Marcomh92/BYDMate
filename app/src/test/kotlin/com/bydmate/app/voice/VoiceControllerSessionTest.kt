package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionPrewarmer
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.voice.SessionOpenResult
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.util.appStringsOver
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Wave B: PTT-toggled continuous session (onPttPressed / startContinuousSession /
 * stopContinuousSession) in VoiceController. A plain Kotlin fake stands in for
 * ContinuousAsr — its transcribe() replays whatever the test pushes into [events], while
 * ALSO actually collecting the incoming pcm flow (recordedFrames / collecting), which is
 * what lets tests prove the mute filter and cancellation wiring, not just the routing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerSessionTest {

    /** Virtual-time scheduler behind every controller built here (JUnit creates a fresh test
     *  instance per method, so the scheduler is fresh per test too). */
    private val testScheduler = TestCoroutineScheduler()

    private class FakeContinuousAsr(var ready: Boolean) : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        // Frames that actually survived the controller's mute filter and reached transcribe().
        val recordedFrames: MutableList<ShortArray> = Collections.synchronizedList(mutableListOf())
        @Volatile var collecting = false
        override fun isReady(): Boolean = ready
        /** The session's speech-activity callback, as a cloud recognizer would call it. */
        @Volatile var speechActivity: ((Boolean) -> Unit)? = null
        override fun transcribe(
            pcm: Flow<ShortArray>,
            onSpeechActivity: (Boolean) -> Unit,
        ): Flow<ContinuousAsrEvent> {
            speechActivity = onSpeechActivity
            return transcribe(pcm)
        }
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
            coroutineScope {
                val collectJob: Job = launch {
                    collecting = true
                    try {
                        pcm.collect { recordedFrames.add(it) }
                    } finally {
                        collecting = false
                    }
                }
                try {
                    emitAll(events)
                } finally {
                    collectJob.cancel()
                }
            }
        }
    }

    /** GigaAM downloaded but transcribe() itself throws (e.g. a corrupted model file after a
     *  partial delete) the instant it sees the first pcm frame -- simulates degradation matrix
     *  scenario (a). No events are ever emitted; the collect chain fails synchronously instead. */
    private class FailingContinuousAsr : ContinuousAsr {
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow {
            pcm.collect { throw RuntimeException("gigaam decode failed") }
        }
    }

    /** Virtual-time await: VoiceController's scope runs on a StandardTestDispatcher over
     *  [testScheduler] (assigned via the `coroutineDispatcher` seam right after construction,
     *  before the lazy scope is first used), so this drains tasks due now and then advances
     *  the virtual clock in small steps until [condition] holds or the virtual timeout
     *  elapses. Advancing only as far as the condition needs keeps later timers (reading
     *  dwell, idle reset, speak-start grace) at their production offsets. The Android 10
     *  warm-up path is the exception: it launches on real Dispatchers.IO by design, so its
     *  waits use [awaitIoTrue]. */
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

    /** Real-time barrier for the warm-up path only: startContinuousSessionWhenWarm launches
     *  on Dispatchers.IO (kept real on purpose), so its progress happens on a real thread;
     *  poll the wall clock while also draining the test dispatcher, since the session the
     *  IO thread starts queues its coroutine there. Used only by the Android 10 warm-up
     *  tests; every scope-delay wait goes through [awaitTrue] instead. */
    private fun awaitIoTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            testScheduler.runCurrent()
            if (condition()) return
            Thread.sleep(10)
        }
        testScheduler.runCurrent()
        if (!condition()) fail("condition not met within ${timeoutMs}ms (real IO warm-up)")
    }

    /** `listening` flips true synchronously inside onPttPressed(), before the session coroutine
     *  has actually started running on its dispatcher -- so waiting on `listening` alone races
     *  with FakeContinuousAsr's emitAll(events) subscribing. subscriptionCount is the real
     *  barrier: a tryEmit before any collector attaches (replay = 0) is simply lost. */
    private fun awaitSubscribed(events: MutableSharedFlow<*>) = awaitTrue { events.subscriptionCount.value >= 1 }

    /** A stopped session flips `listening` false first and releases `busy` last in its finally
     *  (off-cue, overlay and trace run in between); a press before the release is dropped as
     *  busy. sessionActive() covers both, so a test presses again only once it reads false. */
    private fun awaitReleased(controller: VoiceController) = awaitTrue { !controller.sessionActive() }

    /** End-of-routing barrier that covers the busy flag: the routing job's finally nulls
     *  routingJob, then clears processingUtterance, then sets the overlay back to "listening"
     *  (VoiceController.kt:479-481). routingJobForTest() == null alone fires one line before the
     *  flag clears, and a phrase sent in that window is dropped as busy. The [n]-th "thinking" ->
     *  "listening" pair in [updates] (a controller built over [stubbedContext]) means the [n]-th
     *  routing has cleared the flag. */
    private fun awaitRoutingDone(updates: List<String>, n: Int) = awaitTrue {
        synchronized(updates) { updates.zipWithNext().count { (a, b) -> a == "Думаю" && b == "Слушаю" } } >= n
    }

    /** A clock that returns [times] one call at a time, then keeps the last: the mic gate reads
     *  it once per captured frame, so the frames get these capture times in order. */
    private fun frameClock(vararg times: Long): () -> Long {
        val queue = ArrayDeque(times.toList())
        return { if (queue.size > 1) queue.removeFirst() else queue.first() }
    }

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

    /** A relaxed TtsEngine mock's `speaking` StateFlow<Boolean> property, being a mocked
     *  interface itself, has no real backing state and its collect() never suspends the way a
     *  real StateFlow does -- every test that runs a continuous session needs a stable, real
     *  StateFlow backing `speaking` for the session's internal speakingWatcher to collect
     *  safely. Tests that care about mute behaviour stub `speaking` explicitly instead. */
    private fun quietTtsEngine(): TtsEngine = mockk<TtsEngine>(relaxed = true) {
        every { speaking } returns MutableStateFlow(false)
    }

    @Suppress("LongParameterList") // test factory: every collaborator is an overridable default
    private fun makeController(
        continuousAsr: ContinuousAsr,
        dispatcher: ActionDispatcher,
        ttsEngine: TtsEngine = quietTtsEngine(),
        audioCapture: AudioCapture = mockk<AudioCapture>(relaxed = true).also {
            every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { /* fake ignores pcm content */ }
        },
        journal: VoiceJournal = VoiceJournal(),
        earcon: VoiceEarcon = mockk(relaxed = true),
        context: Context = mockk<Context>(relaxed = true),
        agentIdentity: () -> AgentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
        closeAfterCommand: Boolean = false,
        ttsEnabled: Boolean = false,
        // Null leaves followUpSeconds() unstubbed: the strict mock throws and the controller's
        // guarded fallback to closeAfterCommand() applies, as in the pre-B5 tests.
        followUpSeconds: Int? = null,
        voiceEnabled: Boolean = true,
    ): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns voiceEnabled
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled
        every { gate.closeAfterCommand() } returns closeAfterCommand
        if (followUpSeconds != null) every { gate.followUpSeconds() } returns followUpSeconds

        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, context,
            ttsEngine, journal, continuousAsr, agentIdentity = agentIdentity,
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context))
        // Virtual-time seam: must be set before the lazy scope is first used.
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
        return controller
    }

    // A voice whose archive moved on (Dmitri, tts-voices-v2) is fetched again when the driver
    // starts a session: the network is most likely up by then, and the old voice keeps speaking.
    @Test fun `ptt session start asks for outdated voice archives to update`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))
        val downloads = mockk<VoiceModelDownloads>(relaxed = true)
        controller.injectVoiceModelDownloads(downloads)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        awaitVerify { verify(exactly = 1) { downloads.updateOutdatedTts() } }
    }

    @Test fun `ptt session start triggers russian asr migration`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))
        val downloads = mockk<VoiceModelDownloads>(relaxed = true)
        controller.injectVoiceModelDownloads(downloads)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        awaitVerify { verify(exactly = 1) { downloads.migrateRussianAsr() } }
    }

    @Test fun `ptt session start stops any pending voice sample`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))
        val samples = mockk<VoiceSamples>(relaxed = true)
        controller.injectVoiceSamples(samples)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        awaitVerify { verify(exactly = 1) { samples.stop() } }
    }

    // (a) PTT with isReady=true routes each Utterance into the NLU dispatch path, and the
    // session keeps listening for a second Utterance without a second PTT press.
    @Test fun `ptt press starts continuous session and routes each utterance to NLU dispatch`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal, context = stubbedContext())
        val overlayUpdates = Collections.synchronizedList(mutableListOf<String>())
        controller.updateListeningOverlay = { text -> overlayUpdates.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
        awaitTrue { journal.entries.value.size == 1 && controller.routingJobForTest() == null }
        awaitRoutingDone(overlayUpdates, 1)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 2) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }

        assertTrue(controller.listening.value)
    }

    // v2 removed the busy-drop: an utterance that arrives while the previous one is still
    // routing launches its own routing job instead of being dropped (the bridge turns it into
    // a barge-in for the agent turn). The second dispatch starting while the first is still
    // gated is the deterministic proof nothing was dropped.
    @Test fun `utterance while previous is routing is routed too, not dropped`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val dispatchCalls = AtomicInteger(0)
        val releaseDispatch = AtomicBoolean(false)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchCalls.incrementAndGet()
            while (!releaseDispatch.get()) delay(10)
            DispatchResult(true)
        }
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal, context = stubbedContext())

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchCalls.get() == 1 }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        // The second utterance reached dispatch while the first is still gated on release:
        // routed concurrently, never dropped as busy.
        awaitTrue { dispatchCalls.get() == 2 }
        assertEquals(VoiceUiState.Thinking, controller.state.value)
        assertTrue(journal.entries.value.isEmpty())

        releaseDispatch.set(true)
        awaitTrue { journal.entries.value.size == 2 }
        awaitTrue { controller.routingJobForTest() == null }

        coVerify(exactly = 2) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) }
    }

    // v2 successor of the v1 busy-drop trio: the manual PTT barge-in cuts audible TTS and
    // signals the bridge via bargeIns (which cancels the running turn) WITHOUT tearing the
    // listening session down -- the next utterance still routes locally.
    @Test fun `ptt press while tts is audible barges in without ending the session`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val journal = VoiceJournal()
        val ttsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { audible() } returns true
        }
        val controller = makeController(
            fakeAsr,
            dispatcher,
            journal = journal,
            ttsEngine = ttsEngine,
            context = stubbedContext(),
        )
        val barges = AtomicInteger(0)
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch {
            controller.bargeIns.collect { barges.incrementAndGet() }
        }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        clearMocks(ttsEngine, answers = false)
        every { ttsEngine.audible() } returns true

        // Audible TTS + PTT = barge-in (not a stop): bargeIns emitted, TTS cut, mic stays open.
        controller.onPttPressed()
        awaitTrue { barges.get() == 1 }
        verify(exactly = 1) { ttsEngine.stop() }
        assertTrue(controller.listening.value)
        assertEquals(VoiceUiState.Listening, controller.state.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
        assertTrue(controller.listening.value)
    }

    @Test fun `silence autostop is suppressed while an utterance is being routed`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val dispatchCalls = AtomicInteger(0)
        val releaseDispatch = AtomicBoolean(false)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchCalls.incrementAndGet()
            while (!releaseDispatch.get()) delay(10)
            DispatchResult(true)
        }
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchCalls.get() == 1 }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(60_000L))
        // Marker utterance: its dispatch starting proves the sequential collect has consumed
        // the preceding SilenceTick (handled while the first utterance was still routing)
        // without killing the session.
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchCalls.get() == 2 }
        assertTrue(controller.listening.value)

        releaseDispatch.set(true)
        awaitTrue { journal.entries.value.size == 2 }
        awaitTrue { controller.routingJobForTest() == null }

        assertTrue(controller.listening.value)
    }

    // (b) A second PTT press while listening stops the session immediately (barge-in stop TTS);
    // an utterance pushed after the stop is no longer routed (the collector was cancelled).
    @Test fun `second ptt press stops the session and further utterances are not routed`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val ttsEngine = quietTtsEngine()
        // makeController's default audioCapture is an empty flow{} that completes on first
        // collection -- unsuitable here since we need `collecting` to stay true until we
        // deliberately stop the session, not flip false on its own the instant it's collected.
        val rawFrames = MutableSharedFlow<ShortArray>()
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, audioCapture = audioCapture)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitTrue { fakeAsr.collecting }

        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
        // Poll until the pcm collector has actually torn down (not just the listening flag) --
        // once true, the utterance loop is provably no longer running, so the negative assertion
        // below needs no arbitrary wait to be non-racy.
        awaitTrue { !fakeAsr.collecting }
        verify(atLeast = 1) { ttsEngine.stop() }

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }

    // (c) SilenceTick reaching the 30s auto-stop threshold ends the session on its own. The tick
    // is exactly 30_000 so this test pins the Wave P threshold: it fails if anyone reverts to 60s.
    @Test fun `silence tick at 30s auto-stops the session`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(30_000L))

        awaitTrue { !controller.listening.value }
    }

    // (e) An utterance no local resolver claims is handed to the v2 assistant through the
    // VoiceSessionPort; the hand-off itself does not end the session — the loop keeps
    // listening (the Stage, via applyListening, decides when it closes).
    @Test fun `a handed-off utterance leaves the session listening`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher)
        val handedOff = Collections.synchronizedList(mutableListOf<String>())
        CoroutineScope(StandardTestDispatcher(testScheduler)).launch {
            controller.utterances.collect { handedOff += it }
        }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))

        awaitTrue { handedOff.toList() == listOf("навигатор") }
        assertTrue(controller.listening.value)
    }

    // (unrelated automation route): a rule match still dispatches through fireAutomation while
    // the continuous session stays open, mirroring the legacy VoiceFireResult.Fired coverage.
    @Test fun `utterance matched by automation resolver fires the rule, session stays open`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        coEvery { automationEngine.fireVoiceRule(any(), any()) } returns VoiceFireResult.Fired

        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns false

        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }

        val earcon = mockk<VoiceEarcon>(relaxed = true)

        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns VoiceAutomationMatch(42L, "rule42")

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, mockk<Context>(relaxed = true),
            quietTtsEngine(), VoiceJournal(), fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))

        awaitVerify { coVerify(exactly = 1) { automationEngine.fireVoiceRule(42L, null) } }
        assertTrue(controller.listening.value)
    }

    // --- Finding 4: captureSession contract + cancellation + mute filter ---

    @Test fun `captureSession is invoked exactly once with no session cap (Long MAX_VALUE)`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture)

        controller.onPttPressed()
        // `listening` flips synchronously in startContinuousSession(), before the launched
        // session coroutine has necessarily reached captureSession() -- poll the verify itself
        // (like awaitVerify elsewhere) instead of asserting once right after the flag.
        // Wave P: no hard session cap; Long.MAX_VALUE means "run until silence or user stops".
        awaitVerify { verify(exactly = 1) { audioCapture.captureSession(Long.MAX_VALUE, any<(ShortArray) -> Any?>()) } }
        assertTrue(controller.listening.value)
    }

    @Test fun `stopping the session cancels pcm collection`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture)

        controller.onPttPressed()
        awaitTrue { fakeAsr.collecting }

        controller.onPttPressed() // second press = stop
        awaitTrue { !controller.listening.value }
        awaitTrue { !fakeAsr.collecting }

        // Not just the flag: prove no frame emitted after the confirmed teardown is ever
        // recorded by the fake recognizer -- the collector job has already finished at this
        // point, so this is a deterministic check, not a timing-dependent one.
        val framesBefore = fakeAsr.recordedFrames.size
        rawFrames.tryEmit(shortArrayOf(9, 9, 9))
        assertEquals(framesBefore, fakeAsr.recordedFrames.size)
    }

    // The mic is gated while the agent talks: the car has no working echo cancellation, so an
    // echo that opened a VAD segment would swallow the driver's next phrase with it.
    @Test fun `frames captured while tts is audible never reach the recognizer`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(true)
        // One read per captured frame: the first frame is captured while the agent is audible.
        every { ttsEngine.audible() } returnsMany listOf(true, false)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, audioCapture = audioCapture)
        controller.clock = frameClock(1_000L, 1_500L) // the second frame is past the 200 ms grace

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        rawFrames.tryEmit(shortArrayOf(1, 2, 3))
        rawFrames.tryEmit(shortArrayOf(4, 5, 6))
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
        assertTrue(fakeAsr.recordedFrames.single().contentEquals(shortArrayOf(4, 5, 6)))
    }

    // --- Fix wave 2, finding 3: per-frame grace boundary (no collect()-based watcher) ---

    @Test fun `a frame just inside the post-speech grace window is dropped, one at its end passes`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(false)
        every { ttsEngine.audible() } returnsMany listOf(true, false)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, audioCapture = audioCapture)
        controller.clock = frameClock(1_000L, 1_199L, 1_200L)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        rawFrames.tryEmit(shortArrayOf(0)) // the last audible frame stamps the grace window
        rawFrames.tryEmit(shortArrayOf(1)) // 199 ms after it: still inside
        rawFrames.tryEmit(shortArrayOf(2)) // 200 ms after it: past the window
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
        assertTrue(fakeAsr.recordedFrames.single().contentEquals(shortArrayOf(2)))
    }

    // --- Task 6 (wave M): mic mute keys off physical playback (audible()), not the logical
    // `speaking` flag -- speaking is deliberately held true across a whole streamed reply,
    // including silent tool rounds where the sentence queue stays hot waiting on the LLM. ---

    @Test fun `frames pass the filter during a tool round -- speaking held true but audible false`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        // Emulates the queue mid tool-round: logically still "speaking" (queue hot), but nothing
        // is physically playing right now.
        val speaking = MutableStateFlow(true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns speaking
        every { ttsEngine.audible() } returns false
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, audioCapture = audioCapture)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        rawFrames.tryEmit(shortArrayOf(1, 2, 3))
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
    }

    @Test fun `frames are dropped while audible is true even though the logical speaking flag is false`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(false)
        // Physical playback is actually happening for the first frame -- the gate must key off
        // this, not the (stale/mocked) logical flag.
        every { ttsEngine.audible() } returnsMany listOf(true, false)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, audioCapture = audioCapture)
        controller.clock = frameClock(1_000L, 1_500L)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        rawFrames.tryEmit(shortArrayOf(1, 2, 3))
        rawFrames.tryEmit(shortArrayOf(4, 5, 6))
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
        assertTrue(fakeAsr.recordedFrames.single().contentEquals(shortArrayOf(4, 5, 6)))
    }

    // --- Fix wave 3, finding 1: call-time stamp covers a TTS burst so short it starts AND ends
    // entirely between two mic frames, so the per-frame gate (Fix wave 2) never samples
    // audible=true for it. Only stamping lastSpeakingSeenMs when we ourselves call
    // ttsEngine.speak() (announce()/agent answer) can drop the frame that follows.

    // v2: agent speech no longer passes through the controller, but the local announce() path
    // stamps the same call-time playback window (noteOwnSpeech) -- that survivor is what this
    // pins now.
    @Test fun `a frame right after a spoken local reply is dropped even though audible never read true on any frame`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        // audible never flips true: simulates a TTS burst so short the per-frame gate never
        // observes it, so only the call-time stamp in announce() can drop the next frame.
        val speaking = MutableStateFlow(false)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns speaking
        // A relaxed mock's unstubbed Boolean-returning speak() returns false by default -- must
        // be stubbed true here since only that lets the conditional stamp fire.
        every { ttsEngine.speak(any()) } returns true
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)

        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns true // must be true so announce() actually speaks

        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, mockk<Context>(relaxed = true),
            ttsEngine, VoiceJournal(), fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
        // The call-time stamp, then one read per captured frame.
        controller.clock = frameClock(1_000L, 1_100L, 1_500L)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        // Wait for announce() to actually run and stamp lastSpeakingSeenMs at call time --
        // audible stays false throughout, so this can only be the call-time stamp, never the
        // per-frame one.
        awaitTrue { controller.lastSpeakingSeenMs == 1_000L }
        assertFalse(speaking.value)

        rawFrames.tryEmit(shortArrayOf(7)) // well within TTS_ECHO_GRACE_MS(200ms) of the stamp
        rawFrames.tryEmit(shortArrayOf(8)) // past it
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
        assertTrue(fakeAsr.recordedFrames.single().contentEquals(shortArrayOf(8)))
        coVerify(exactly = 1) { dispatcher.dispatch(any(), any()) }
    }

    // --- Fix wave 4, finding 1: speak() returning false (blank text, or engine not ready -- e.g.
    // voice not downloaded while the settings toggle is on) means no audio was ever enqueued, so
    // the call-time stamp must NOT fire and the following frame must NOT be dropped. ---

    // v2 local-announce mirror of the deleted agent-answer variant: speak() returning false
    // means no audio was enqueued, so announce() must not stamp the playback window.
    @Test fun `local reply with speak() returning false does not stamp the playback window, next phrase is routed`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val speaking = MutableStateFlow(false)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns speaking
        every { ttsEngine.speak(any()) } returns false // e.g. voice not downloaded
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)

        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns true

        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, mockk<Context>(relaxed = true),
            ttsEngine, VoiceJournal(), fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        // Once speak() (which returned false) has been invoked, the surrounding conditional has
        // already been evaluated synchronously in the same statement -- no separate wait needed
        // for the stamp decision itself.
        awaitVerify { verify { ttsEngine.speak(any()) } }
        assertEquals(0L, controller.lastSpeakingSeenMs)

        rawFrames.tryEmit(shortArrayOf(7))
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }
        awaitTrue { controller.routingJobForTest() == null }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 2) { dispatcher.dispatch(any(), any()) } }
    }

    // --- Fix wave 2, finding 3: inPlaybackWindow pins the exact grace-window boundary ---

    @Test fun `inPlaybackWindow pins the grace-window boundary precisely`() {
        // lastSpeakingSeenMs + TTS_ECHO_GRACE_MS(200) = windowEndMs, computed at the call site.
        assertTrue(VoiceController.inPlaybackWindow(nowMs = 999L, windowEndMs = 1000L, audible = false))
        assertFalse(VoiceController.inPlaybackWindow(nowMs = 1000L, windowEndMs = 1000L, audible = false))
    }

    // --- Finding 3: a single utterance's routing crash is journaled, session stays open ---

    @Test fun `routing exception for one utterance is journaled as an error but the session stays open`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } throws RuntimeException("boom") andThen DispatchResult(true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { journal.entries.value.isNotEmpty() }
        assertEquals(VoiceJournalEntry.Outcome.ERROR, journal.entries.value.first().outcome)
        assertTrue(controller.listening.value) // crash did not tear down the session
        awaitTrue { controller.routingJobForTest() == null }

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 2) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
    }

    // --- Fix wave 2, finding 2: decodeMs also lands in the ERROR entry's detail, not just logMsg ---

    @Test fun `routing exception journal entry also includes decodeMs in its detail`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } throws RuntimeException("boom")
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { journal.entries.value.isNotEmpty() }

        val entry = journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Outcome.ERROR, entry.outcome)
        assertTrue(entry.detail.contains("decodeMs="))
    }

    // --- Finding 2: decodeMs lands in the VoiceJournal detail, not just logcat ---

    @Test fun `utterance journal detail includes decodeMs`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { journal.entries.value.isNotEmpty() }

        assertTrue(journal.entries.value.first().detail.contains("decodeMs="))
    }

    // --- Finding 6: sessionJob is released so a subsequent PTT can start a fresh session ---

    @Test fun `session can be restarted after a stop`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        controller.onPttPressed()
        awaitReleased(controller)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
    }

    // --- inPlaybackWindow: pure function, no session/clock needed ---

    @Test fun `inPlaybackWindow is true whenever tts is audible regardless of the window end`() {
        assertTrue(VoiceController.inPlaybackWindow(nowMs = System.currentTimeMillis(), windowEndMs = 0L, audible = true))
    }

    // --- Task 4: listening-overlay wiring (show/update/hide test seams) ---

    // #87: the resource string the else-branch of onPttPressed announces.
    private val modelMissingMsg = "Голосовая модель не загружена. Скачайте её в Настройках, раздел Голос-агент."
    private val cloudSttMissingMsg = "Для этого языка нужен ключ OpenRouter в Настройках, раздел Агент."

    private fun stubbedContext(): Context = mockk<Context>(relaxed = true).also {
        every { it.getString(R.string.voice_listening) } returns "Слушаю"
        every { it.getString(R.string.voice_thinking) } returns "Думаю"
        every { it.getString(R.string.voice_error_model_missing) } returns modelMissingMsg
        every { it.getString(R.string.voice_error_cloud_stt_missing) } returns cloudSttMissingMsg
    }

    @Test fun `starting a continuous session shows the listening overlay`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        val shown = Collections.synchronizedList(mutableListOf<String>())
        controller.showListeningOverlay = { text -> shown.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        awaitTrue { shown.isNotEmpty() }
        assertEquals(listOf("Слушаю"), shown)
    }

    @Test fun `an utterance flips the overlay to thinking then back to listening`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        val updates = Collections.synchronizedList(mutableListOf<String>())
        controller.updateListeningOverlay = { text -> updates.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { updates.size >= 2 }
        assertEquals(listOf("Думаю", "Слушаю"), updates)
    }

    @Test fun `stopping the session hides the listening overlay`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        var hidden = false
        controller.hideListeningOverlay = { hidden = true }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }

        awaitTrue { hidden }
    }

    @Test fun `rapid double ptt press always clears listening and releases busy`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        val hideCount = AtomicInteger(0)
        controller.hideListeningOverlay = { hideCount.incrementAndGet() }

        repeat(40) { i ->
            controller.onPttPressed()
            controller.onPttPressed()
            awaitTrue(timeoutMs = 2_000L) { !controller.sessionActive() }
            assertEquals("cycle $i must hide overlay once", i + 1, hideCount.get())
        }
    }

    // --- Wave B degradation matrix (Task 5) ---

    // (a) transcribe() throws on the first frame -- a capture/ASR failure, not a per-utterance
    // routing crash: the whole session ends with an error announce, busy is released (a fresh PTT
    // press can start a new session), and the overlay hides.
    @Test fun `transcribe throwing on the first frame ends the session with an error announce`() {
        val failingAsr = FailingContinuousAsr()
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(failingAsr, dispatcher, audioCapture = audioCapture, context = stubbedContext())
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }
        var hidden = false
        controller.hideListeningOverlay = { hidden = true }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        rawFrames.tryEmit(shortArrayOf(1, 2, 3)) // "first frame" -- triggers the throw in transcribe()

        awaitTrue { !controller.listening.value }
        awaitTrue { hidden }
        awaitTrue { answers.isNotEmpty() }
        // announce()'s orb-dialog text is "Отказ: <message>" ("Ошибка" is the spoken phrase, not
        // shown here since ttsEnabled() defaults to false in makeController).
        assertTrue(answers.first().contains("Отказ"))

        // busy released: a fresh PTT press can start a new session, proving no stuck state.
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
    }

    // (b) GigaAM model not ready (not downloaded, or deleted) while no session is active -- PTT
    // reports the degraded "model not ready" outcome without starting a session: state goes to
    // NotUnderstood, the journal records an ERROR entry, and the overlay/spoken announce is the
    // voice_error_model_missing resource string (#87).
    @Test fun `ptt with continuous engine not ready reports model-not-ready without starting a session`() {
        val fakeAsr = FakeContinuousAsr(ready = false) // simulates the model not being downloaded/deleted
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal, context = stubbedContext())
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed()

        assertEquals(VoiceUiState.NotUnderstood(""), controller.state.value)
        assertEquals(1, journal.entries.value.size)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, journal.entries.value.first().outcome)
        assertFalse(controller.listening.value)
        awaitTrue { answers.contains(modelMissingMsg) }
    }

    // (b2) Voice is always Russian (owner decision 2026-09-24): the app UI language plays no
    // part in starting a session. The controller no longer reads the app locale at all, so this
    // builds it over an English string set and checks that a ready model starts the session
    // with no refusal journaled.
    @Test fun `continuous session starts with the app language set to en`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val journal = VoiceJournal()
        val enContext = mockk<Context>(relaxed = true).also {
            every { it.getString(R.string.voice_listening) } returns "Listening"
            every { it.getString(R.string.voice_thinking) } returns "Thinking"
            every { it.getString(R.string.voice_error_model_missing) } returns "Voice model is not downloaded."
        }
        val controller = makeController(fakeAsr, dispatcher, journal = journal, context = enContext)
        val shown = Collections.synchronizedList(mutableListOf<String>())
        controller.showListeningOverlay = { text -> shown.add(text) }

        controller.onPttPressed()

        awaitTrue { controller.listening.value }
        awaitTrue { shown.isNotEmpty() }
        assertEquals(listOf("Listening"), shown)
        assertTrue(journal.entries.value.none { it.refusal == VoiceRefusal.MODEL_MISSING })
    }

    // (в) TTS voice not downloaded (gate.ttsEnabled() == false, the makeController default) --
    // the continuous session runs entirely silently (ttsEngine.speak() never called) while the
    // listening/thinking overlay still updates normally.
    @Test fun `continuous session runs silently with overlay when tts is not downloaded`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val ttsEngine = quietTtsEngine()
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine, context = stubbedContext())
        val updates = Collections.synchronizedList(mutableListOf<String>())
        controller.updateListeningOverlay = { text -> updates.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { updates.size >= 2 }

        assertEquals(listOf("Думаю", "Слушаю"), updates)
        verify(exactly = 0) { ttsEngine.speak(any()) }
        assertTrue(controller.listening.value)
    }

    // (г) A PTT-stop pressed while an utterance is mid-dispatch (Thinking) immediately cancels
    // the routing job — the orb goes idle without waiting for dispatch to complete. Frames
    // arriving after the stop never reach the recognizer (stopRequested blocks them, unchanged).
    @Test fun `ptt stop during routing immediately cancels dispatch and tears down`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val dispatchStarted = AtomicBoolean(false)
        val releaseDispatch = AtomicBoolean(false)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchStarted.set(true)
            while (!releaseDispatch.get()) delay(10)
            DispatchResult(true)
        }
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val journal = VoiceJournal()
        var hidden = false
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture, journal = journal, context = stubbedContext())
        controller.hideListeningOverlay = { hidden = true }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        // Proves the mic collector is genuinely attached to rawFrames (not just to
        // fakeAsr.events) before the post-stop frame is emitted below -- otherwise, with no
        // subscriber and replay=0, the emission could be silently lost by the fixture itself and
        // the "never reaches the recognizer" assertion would pass vacuously.
        awaitSubscribed(rawFrames)
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchStarted.get() } // dispatch() is now in flight, suspended in the delay loop

        controller.onPttPressed() // PTT-stop while Thinking

        // Frames emitted after stop must never reach the recognizer (stopRequested blocks them).
        val framesBefore = fakeAsr.recordedFrames.size
        rawFrames.tryEmit(shortArrayOf(1, 2, 3))
        advanceVirtualTime(100)
        assertEquals(framesBefore, fakeAsr.recordedFrames.size)

        // Hard stop: routing is cancelled immediately; session tears down without calling
        // releaseDispatch. Journal stays empty — CancellationException, no journal write.
        awaitTrue { !controller.listening.value }
        awaitTrue { hidden }
        assertTrue(journal.entries.value.isEmpty())
        coVerify(exactly = 1) { dispatcher.dispatch(any(), any()) } // called once, then cancelled
    }

    // --- Task 6: transcript in the orb dialog (heard phrase / agent answer / auto-clear) ---

    @Test fun `an utterance shows the heard transcript in the orb`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        val heard = Collections.synchronizedList(mutableListOf<String>())
        controller.showHeardHook = { text -> heard.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { heard.isNotEmpty() }
        assertEquals("закрой окна", heard.first())
    }

    @Test fun `a terminal local answer shows in the orb`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { answers.isNotEmpty() }
        assertTrue(answers.first().contains("Выполнено"))
    }

    @Test fun `the orb dialog clears after the answer once tts is not speaking`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        // Shrink the 6s dwell so the test need not wait it out (mirrors idleResetDelayMs); the fake
        // TtsEngine's speaking flow is already false, so first{!it} returns immediately.
        controller.dialogClearDelayMs = 50L
        var cleared = false
        controller.clearDialogHook = { cleared = true }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        // The dwell now scales with the answer length when nothing was spoken aloud, so the
        // window is longer than the seam alone suggests even for this short outcome text.
        awaitTrue { cleared }
    }

    @Test fun `a new utterance cancels the pending orb clear`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        // Second utterance's dispatch is held suspended so it never arms a replacement clear during
        // the observation window below -- so a fired clearDialogHook could only be the FIRST timer.
        val secondStarted = AtomicBoolean(false)
        val releaseSecond = AtomicBoolean(false)
        var calls = 0
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            calls++
            if (calls >= 2) {
                secondStarted.set(true)
                while (!releaseSecond.get()) delay(10)
            }
            DispatchResult(true)
        }
        val controller = makeController(fakeAsr, dispatcher, context = stubbedContext())
        // The unspoken 33-char outcome reads in under 2.5 s, so this floor is the first timer.
        controller.dialogClearDelayMs = 2_500L
        var cleared = false
        controller.clearDialogHook = { cleared = true }
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        // First utterance completes and arms a 2.5 s clear.
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { answers.isNotEmpty() }
        awaitTrue { controller.routingJobForTest() == null }

        // Second utterance arrives well within 2.5 s; routeUtterance() cancels the pending clear
        // before its own (held) dispatch, so no replacement clear is armed.
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { secondStarted.get() }

        // Past the first timer's 2.5 s (virtual time starts when the first answer armed it, and
        // the second dispatch started within that same instant): had it not been cancelled,
        // clearDialogHook would have fired by now.
        advanceVirtualTime(3_000L)
        assertFalse(cleared)

        releaseSecond.set(true)
    }

    // --- Wave G Task 1: instant duck on PTT, before the recognizer is even constructed ---

    @Test fun `continuous session ducks before asr and restores on teardown`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.duckMusic() } returns 20
        // A never-completing frame source: the session must still be alive when the second press
        // arrives, and the collecting barrier below must not miss its window (an empty flow{}
        // flips collecting true->false before awaitTrue can observe it).
        val rawFrames = MutableSharedFlow<ShortArray>()
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        // Barrier: listening flips true synchronously in startContinuousSession, BEFORE the
        // launched coroutine reaches captureSession(). Without waiting for the collector the
        // stop below could cancel the job before captureSession() is ever invoked.
        awaitTrue { fakeAsr.collecting }

        controller.onPttPressed() // second press stops the session -- runs its finally block
        awaitTrue { !controller.listening.value }

        verifyOrder {
            audioCapture.duckMusic()       // early duck, before captureSession() is even called
            audioCapture.captureSession(any(), any<(ShortArray) -> Any?>())
        }
        verify { audioCapture.restoreMusic(20) }   // finally restored the early-duck volume
    }

    // --- Wave O Task 8: orb button is a hard OFF switch ---

    /** Hard stop (b): orb pressed while NLU dispatch is in-flight. The routing job must be
     *  cancelled and the orb must go idle immediately, without waiting for dispatch to return. */
    @Test fun `orb stop while routing is in flight cancels routing and goes idle immediately`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val dispatchStarted = AtomicBoolean(false)
        // Dispatch hangs indefinitely — cancelled at the delay suspension point.
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchStarted.set(true)
            delay(Long.MAX_VALUE)
            DispatchResult(true)
        }
        val rawFrames = MutableSharedFlow<ShortArray>()
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchStarted.get() }

        // Hard stop: orb press while dispatch is suspended.
        controller.onPttPressed()

        // Orb must go idle immediately — dispatch will never return on its own.
        awaitTrue { !controller.listening.value }
    }

    /** Hard stop (c): orb pressed while TTS is speaking and dispatch is in-flight.
     *  tts.stop() must be called even when processingUtterance=true. */
    @Test fun `orb stop while speaking and processing calls tts stop immediately`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val dispatchStarted = AtomicBoolean(false)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            dispatchStarted.set(true)
            delay(Long.MAX_VALUE)
            DispatchResult(true)
        }
        val rawFrames = MutableSharedFlow<ShortArray>()
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(true)
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture, ttsEngine = ttsEngine)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { dispatchStarted.get() }

        controller.onPttPressed() // hard stop while TTS speaking + dispatch in flight

        verify(atLeast = 1) { ttsEngine.stop() }
        awaitTrue { !controller.listening.value }
    }

    /** Hard stop (e): stopRequested must not bleed into the NEXT session. A continuous hard
     *  stop leaves the flag set; only startContinuousSession() clears it -- a later session that
     *  forgot to reset it would have every announce() silently suppressed by the entry gate. */
    @Test fun `session after a hard stop is not muted by the stale stop flag`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val rawFrames = MutableSharedFlow<ShortArray>()
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        // No slow off-cue stub: under the single-threaded test scheduler a blocking sleep in
        // the cue would only cost real time without widening any observable window (the old
        // real-dispatcher race this used to widen is gone). awaitReleased below is the
        // teardown barrier this test actually relies on.
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, audioCapture = audioCapture, earcon = earcon)
        val answers = mutableListOf<String>()
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        controller.onPttPressed() // hard stop: sets stopRequested and tears the session down
        awaitReleased(controller)

        // A fresh continuous session starts: startContinuousSession() must clear the stale flag.
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))

        // The new session's outcome announcement must reach the orb dialog.
        awaitTrue { answers.any { "Выполнено" in it } }
    }

    // --- Wave P Task 8: orb auto-closes after successful play_music ---

    // The dictionary's Yandex Music phrase starts the same personal mix the agent's play_music
    // starts with no query, and closes the session after the reply for the same reason.
    @Test fun `dictionary Yandex Music plays the agent's personal mix and closes the session after the reply`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val captured = AtomicReference<ActionDef?>(null)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            captured.set(firstArg<ActionDef>()); DispatchResult(true)
        }
        val tts = mockk<TtsEngine>(relaxed = true)
        val speaking = MutableStateFlow(false)
        every { tts.speaking } returns speaking
        every { tts.speak(any()) } answers { speaking.value = true; true }
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = tts, ttsEnabled = true)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("включи яндекс музыку"))

        awaitTrue { captured.get() != null }
        assertEquals("yandex_music", captured.get()?.kind)
        assertEquals("""{"mode":"mybeat"}""", captured.get()?.payload)
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        // Open while "Готово" is being said, closed once it ends.
        advanceVirtualTime(500)
        assertTrue(controller.listening.value)
        speaking.value = false
        awaitTrue { !controller.listening.value }
    }

    // --- Close the agent after a done command (Settings toggle) and on the driver's request ---

    private fun okDispatcher(): ActionDispatcher = mockk<ActionDispatcher>(relaxed = true).also {
        coEvery { it.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
    }

    /** A TTS whose speak() enqueues playback; the test drives [speaking] by hand. */
    private fun speakingTts(speaking: MutableStateFlow<Boolean>): TtsEngine = mockk<TtsEngine>(relaxed = true) {
        every { speak(any()) } returns true
        every { this@mockk.speaking } returns speaking
    }

    private fun startSession(controller: VoiceController, asr: FakeContinuousAsr) {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(asr.events)
    }

    /** Stamps, on the controller's own (virtual) threads, when the first answer reached the orb
     *  and when the session hid its overlay on teardown. Virtual scheduler time, not wall
     *  clock: the reading dwell between the two stamps is a coroutine delay, which virtual
     *  time advances without real milliseconds passing. */
    private fun stampAnswerAndClose(controller: VoiceController): Pair<AtomicLong, AtomicLong> {
        // -1 sentinel: virtual time starts at 0 and the first answer is stamped at t=0.
        val answeredMs = AtomicLong(-1L)
        val closedMs = AtomicLong(-1L)
        controller.showAnswerHook = { answeredMs.compareAndSet(-1L, testScheduler.currentTime) }
        controller.hideListeningOverlay = { closedMs.set(testScheduler.currentTime) }
        return answeredMs to closedMs
    }

    /** The session stayed open at least [minMs] (virtual) after the answer appeared. Both ends
     *  are stamped by the controller itself, so a late test thread cannot make this fail. */
    private fun assertOpenAtLeast(minMs: Long, answeredMs: AtomicLong, closedMs: AtomicLong) {
        val openMs = closedMs.get() - answeredMs.get()
        assertTrue("closed $openMs ms after the answer", answeredMs.get() != -1L && openMs >= minMs)
    }

    // Longest unspoken reading dwell of the short outcome texts below with the 50 ms floor.
    private val shortDwellMs = 2_500L

    @Test fun `toggle off - a done command keeps the session listening`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, okDispatcher())
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        advanceVirtualTime(shortDwellMs)
        assertTrue(controller.listening.value)
    }

    @Test fun `toggle on - a done command closes the session once the spoken reply ends`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(false)
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            closeAfterCommand = true, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done }
        advanceVirtualTime(500)
        assertTrue(controller.listening.value)   // the reply has not started playing yet
        speaking.value = true
        advanceVirtualTime(300)
        assertTrue(controller.listening.value)   // still open while the reply plays
        speaking.value = false
        awaitTrue { !controller.listening.value }
    }

    @Test fun `toggle on - a blocked or handed-off phrase keeps the session listening`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(false, "занято")
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, closeAfterCommand = true, journal = journal)
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Blocked && controller.routingJobForTest() == null }
        // v2: an unknown phrase is handed to the engine (its agent_enabled gate decides
        // downstream); locally it must not arm the close-after-command either.
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи анекдот"))
        awaitTrue {
            journal.entries.value.any {
                it.route == VoiceJournalEntry.Route.AGENT && it.transcript == "расскажи анекдот"
            }
        }
        advanceVirtualTime(shortDwellMs)
        assertTrue(controller.listening.value)
    }

    @Test fun `toggle on - a new phrase before the close cancels it`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        // The second phrase's dispatch is held, so it never arms a close of its own.
        val secondStarted = AtomicBoolean(false)
        val releaseSecond = AtomicBoolean(false)
        val calls = AtomicInteger(0)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            if (calls.incrementAndGet() >= 2) {
                secondStarted.set(true)
                while (!releaseSecond.get()) delay(10)
            }
            DispatchResult(true)
        }
        val controller = makeController(fakeAsr, dispatcher, closeAfterCommand = true)
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { secondStarted.get() }

        advanceVirtualTime(shortDwellMs)   // past the first close's reading dwell
        assertTrue(controller.listening.value)
        releaseSecond.set(true)
    }

    @Test fun `toggle on - with nothing spoken the session closes after the reading dwell`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, okDispatcher(), closeAfterCommand = true)
        controller.dialogClearDelayMs = 50L
        val (answeredMs, closedMs) = stampAnswerAndClose(controller)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done }
        awaitTrue { !controller.listening.value && closedMs.get() != -1L }
        // the text was still being read 500 ms after it appeared
        assertOpenAtLeast(500L, answeredMs, closedMs)
    }

    @Test fun `toggle on - a newer session started while the close waited is not closed`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(true)   // the reply keeps playing until flipped below
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            closeAfterCommand = true, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        controller.onPttPressed()               // the driver stops this session...
        awaitReleased(controller)
        controller.onPttPressed()               // ...and starts a fresh one
        awaitTrue { controller.listening.value }
        speaking.value = false                  // the old reply finally ends

        advanceVirtualTime(700)
        assertTrue(controller.listening.value)
    }

    // --- B5: assistant_follow_up_sec also governs done offline commands -------------------
    // gate.followUpSeconds() is stubbed explicitly here (the closeAfterCommand tests above
    // exercise the guarded fallback). 0 closes after the reply; 5/8/15 keep the mic open
    // for that long after the reply — immediately when nothing was spoken, armed on the
    // reply's playback end when spoken.

    /** Unspoken done command (TTS off): the FOLLOW_UP window opens at announce time and
     *  the session closes when it runs out. Still open one second before the deadline,
     *  closed after it — the window length, not the reading dwell, keeps it open. */
    private fun followUpWindowClosesUnspoken(seconds: Int) {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, okDispatcher(), followUpSeconds = seconds)
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }

        advanceVirtualTime(seconds * 1_000L - 1_000L)
        assertTrue("still listening inside the ${seconds}s follow-up window", controller.listening.value)
        // Pin the upper bound too: a window treated as longer than configured (e.g. 5 s
        // counted as 8 s) must fail here, not just eventually close within an await budget.
        advanceVirtualTime(1_000L + 100L)
        assertFalse("closed at the ${seconds}s window expiry", controller.listening.value)
    }

    @Test fun `follow up 5s - an unspoken done command keeps listening then closes on window expiry`() {
        followUpWindowClosesUnspoken(5)
    }

    @Test fun `follow up 8s - an unspoken done command keeps listening then closes on window expiry`() {
        followUpWindowClosesUnspoken(8)
    }

    @Test fun `follow up 15s - an unspoken done command keeps listening then closes on window expiry`() {
        followUpWindowClosesUnspoken(15)
    }

    @Test fun `follow up - a spoken done reply arms the window at playback end`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(false)
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            followUpSeconds = 5, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }

        speaking.value = true
        advanceVirtualTime(300)
        assertTrue(controller.listening.value)   // the reply is playing: no close, no window yet

        speaking.value = false                  // playback ends: the arm opens the 5 s window
        advanceVirtualTime(4_000)
        assertTrue(controller.listening.value)   // inside that window

        advanceVirtualTime(1_000L + 100L)        // past the 5 s deadline, not merely eventually
        assertFalse("closed at the 5s window expiry", controller.listening.value)
    }

    @Test fun `follow up zero - a done command closes after the reply even when the legacy flag is off`() {
        // followUpSeconds() == 0 is the contract: it wins over a contradicting legacy flag,
        // unlike the guarded fallback path the closeAfterCommand tests above exercise.
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(false)
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            closeAfterCommand = false, followUpSeconds = 0, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }

        speaking.value = true
        advanceVirtualTime(300)
        assertTrue(controller.listening.value)   // still open while the reply plays

        speaking.value = false
        awaitTrue { !controller.listening.value }
    }

    @Test fun `follow up - blocked and handed-off phrases never arm a window`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(false, "занято")
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal, followUpSeconds = 5)
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Blocked && controller.routingJobForTest() == null }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи анекдот"))
        awaitTrue {
            journal.entries.value.any {
                it.route == VoiceJournalEntry.Route.AGENT && it.transcript == "расскажи анекдот"
            }
        }

        advanceVirtualTime(6_000)   // past the 5 s window a done command would have armed
        assertTrue(controller.listening.value)
    }

    @Test fun `follow up window - a new utterance inside the window replaces it`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        // The second phrase's dispatch is held, so it never arms a window of its own.
        val secondStarted = AtomicBoolean(false)
        val releaseSecond = AtomicBoolean(false)
        val calls = AtomicInteger(0)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            if (calls.incrementAndGet() >= 2) {
                secondStarted.set(true)
                while (!releaseSecond.get()) delay(10)
            }
            DispatchResult(true)
        }
        val controller = makeController(fakeAsr, dispatcher, followUpSeconds = 15)
        controller.dialogClearDelayMs = 50L
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { secondStarted.get() }

        // The first command's 15 s window must not outlive the second utterance.
        advanceVirtualTime(16_000)
        assertTrue(controller.listening.value)
        releaseSecond.set(true)
    }

    @Test fun `follow up arm - a stage cancel drops the pending arm`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(true)   // the reply never ends on its own
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            followUpSeconds = 5, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        // The arm is parked waiting for playback to end; the Stage cancel replaces it.
        controller.applyListening(ListeningOutput.Cancel)

        speaking.value = false                  // playback finally ends
        advanceVirtualTime(6_000)               // past grace + window, had the arm survived
        assertTrue(controller.listening.value)
    }

    @Test fun `follow up arm - a stage listen window replaces the pending arm`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(true)
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            followUpSeconds = 5, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }
        // The Stage opens its own long window (capped at the 30 s auto-stop): the pending
        // 5 s arm must not shorten it when playback ends.
        controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 60_000L))

        speaking.value = false
        advanceVirtualTime(6_000)
        assertTrue(controller.listening.value)
    }

    @Test fun `follow up arm - ptt barge-in drops the pending arm without closing the session`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(true)
        val ttsEngine = speakingTts(speaking).also { every { it.audible() } returns true }
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = ttsEngine,
            followUpSeconds = 5, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }

        controller.onPttPressed()               // audible playback => barge-in, session stays up
        awaitTrue { controller.state.value is VoiceUiState.Listening }

        speaking.value = false
        advanceVirtualTime(6_000)               // no orphan window from the dropped arm
        assertTrue(controller.listening.value)
    }

    @Test fun `follow up arm - a hard stop drops the arm so the next session is not closed by it`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val speaking = MutableStateFlow(true)   // the reply keeps playing until flipped below
        val controller = makeController(fakeAsr, okDispatcher(), ttsEngine = speakingTts(speaking),
            followUpSeconds = 5, ttsEnabled = true)
        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { controller.state.value is VoiceUiState.Done && controller.routingJobForTest() == null }

        controller.onPttPressed()               // hard stop (nothing audible to barge into)
        awaitReleased(controller)
        controller.onPttPressed()               // a fresh session starts
        awaitTrue { controller.listening.value }

        speaking.value = false                  // the old reply finally ends, in the new session
        advanceVirtualTime(11_000)              // past the speak-start grace + the 5 s window
        assertTrue(controller.listening.value)
    }

    // --- I-1 fix: the else-branch (model not ready / non-RU) must also reset stopRequested ---

    /** A continuous-session hard stop leaves stopRequested set; only startContinuousSession()
     *  used to clear it. If the model then becomes not ready (or the language switches to
     *  non-RU) before the next PTT press, onPttPressed() falls into the else-branch instead --
     *  which, before the fix, never reset the flag, so announce()'s stopRequested gate silently
     *  swallowed the "model not loaded" overlay+speech forever (this user can never start a
     *  continuous session again to reset it). */
    @Test fun `ptt reports model-not-ready after a hard stop, not muted by the stale stop flag`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val journal = VoiceJournal()
        val controller = makeController(fakeAsr, dispatcher, journal = journal, context = stubbedContext())
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed() // starts a continuous session
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        controller.onPttPressed() // hard stop: sets stopRequested, session tears down
        awaitReleased(controller)

        fakeAsr.ready = false // model becomes not ready (or user switched to a non-RU language)
        controller.onPttPressed() // else-branch: model-not-ready path

        assertEquals(VoiceUiState.NotUnderstood(""), controller.state.value)
        assertEquals(1, journal.entries.value.size)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, journal.entries.value.first().outcome)
        awaitTrue { answers.contains(modelMissingMsg) }
    }

    // --- Voice speed wave step 1: PTT prewarms the online TTS network connection while the
    // driver is still speaking, so a cold turn does not pay DNS+TLS inside the reply latency.
    // Gated on gate.ttsEnabled() -- prewarming a connection nobody will use is wasted work.

    @Test fun `ptt session start prewarms the tts network when spoken replies are enabled`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(false)

        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns true // must be true so PTT prewarms the connection

        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        val controller = VoiceController(audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, mockk<Context>(relaxed = true),
            ttsEngine, VoiceJournal(), fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)))
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        verify(exactly = 1) { ttsEngine.prewarmNetwork() }
    }

    @Test fun `ptt session start does not prewarm the tts network when spoken replies are disabled`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val ttsEngine = mockk<TtsEngine>(relaxed = true)
        every { ttsEngine.speaking } returns MutableStateFlow(false)
        // makeController's default gate.ttsEnabled() is false.
        val controller = makeController(fakeAsr, dispatcher, ttsEngine = ttsEngine)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }

        verify(exactly = 0) { ttsEngine.prewarmNetwork() }
    }

    // --- B5: PTT also warms the LLM connection (LlmConnectionPrewarmer), launched on the
    // controller scope so it never blocks the press; null when not injected (most tests).

    @Test fun `ptt session start prewarms the llm connection once when a prewarmer is injected`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        // ttsEnabled stays false: the LLM prewarm is independent of the spoken-reply gate
        // that suppresses the TTS network prewarm above.
        val controller = makeController(fakeAsr, dispatcher)
        val prewarmer = mockk<LlmConnectionPrewarmer>(relaxed = true)
        coEvery { prewarmer.prewarm() } coAnswers { }
        controller.injectLlmConnectionPrewarmer(prewarmer)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitVerify { coVerify(exactly = 1) { prewarmer.prewarm() } }

        controller.onPttPressed()               // hard stop: must not prewarm again
        awaitReleased(controller)
        coVerify(exactly = 1) { prewarmer.prewarm() }
    }

    @Test fun `ptt session start is not blocked by a slow llm prewarm`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher)
        val prewarmer = mockk<LlmConnectionPrewarmer>(relaxed = true)
        coEvery { prewarmer.prewarm() } coAnswers { delay(Long.MAX_VALUE) }
        controller.injectLlmConnectionPrewarmer(prewarmer)

        controller.onPttPressed()

        // The press returns and listening opens while the prewarm is still suspended.
        awaitTrue { controller.listening.value }
        assertEquals(VoiceUiState.Listening, controller.state.value)
    }

    @Test fun `ptt rejected while voice is disabled never prewarms the llm connection`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, voiceEnabled = false)
        val prewarmer = mockk<LlmConnectionPrewarmer>(relaxed = true)
        coEvery { prewarmer.prewarm() } coAnswers { }
        controller.injectLlmConnectionPrewarmer(prewarmer)

        controller.onPttPressed()               // rejected at the gate, before any session start
        advanceVirtualTime(1_000)               // run anything the press may have launched

        coVerify(exactly = 0) { prewarmer.prewarm() }
        assertFalse(controller.listening.value)
    }

    // --- Android 10 head units (PR #261): listening opens only once the recognizer and the VAD
    // are built, so the first words after the start cue are recorded. Until then the press is
    // answered with the pill in its "Думаю" look. Other cars start at once, as before. ---

    /** warmUp() blocks until the test opens [warmGate]; [warmFails] leaves the engine cold.
     *  The latch wait is residual real time by necessity: warmUp() is a blocking API that
     *  production runs on a real Dispatchers.IO thread (the warm-up path stays real), and
     *  the test thread must hold it there while asserting the pre-warm state. */
    private class WarmingAsr(private val requiresWarm: Boolean) : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        val warmGate = CountDownLatch(1)
        val warmUps = AtomicInteger(0)
        @Volatile var warm = false
        @Volatile var warmFails = false
        override fun isReady(): Boolean = true
        override fun isWarm(): Boolean = warm
        override fun requiresWarmBeforeListening(): Boolean = requiresWarm
        override fun warmUp() {
            warmUps.incrementAndGet()
            warmGate.await(5, TimeUnit.SECONDS)
            if (!warmFails) warm = true
        }
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    /** The warm-up job has started the session and is done: presses count again from here.
     *  Both signals happen on the real Dispatchers.IO warm-up thread, hence [awaitIoTrue]. */
    private fun awaitStartedAfterWarmUp(controller: VoiceController) {
        awaitIoTrue { controller.listening.value }
        awaitIoTrue { controller.warmupJobForTest()?.isActive != true }
    }

    @Test fun `android 10 - listening waits for the warm-up and starts right after it`() {
        val asr = WarmingAsr(requiresWarm = true)
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(asr, mockk(relaxed = true), earcon = earcon, context = stubbedContext())
        val shown = Collections.synchronizedList(mutableListOf<String>())
        val updates = Collections.synchronizedList(mutableListOf<String>())
        controller.showListeningOverlay = { text -> shown.add(text) }
        controller.updateListeningOverlay = { text -> updates.add(text) }

        controller.onPttPressed()
        awaitIoTrue { asr.warmUps.get() == 1 }

        assertEquals(listOf("Думаю"), shown)
        assertFalse(controller.listening.value)
        verify(exactly = 0) { earcon.ok() }

        asr.warmGate.countDown()
        awaitStartedAfterWarmUp(controller)
        awaitSubscribed(asr.events)

        assertEquals("Слушаю", updates.first())
        verify(exactly = 1) { earcon.ok() }
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    @Test fun `android 10 - an already warm engine starts listening at once`() {
        val asr = WarmingAsr(requiresWarm = true).apply { warm = true }
        val controller = makeController(asr, mockk(relaxed = true))

        controller.onPttPressed()

        assertTrue(controller.listening.value)
        assertEquals(0, asr.warmUps.get())
    }

    @Test fun `android 10 - a second press during the warm-up is ignored`() {
        val asr = WarmingAsr(requiresWarm = true)
        val controller = makeController(asr, mockk(relaxed = true))

        controller.onPttPressed()
        awaitIoTrue { asr.warmUps.get() == 1 }
        controller.onPttPressed()
        asr.warmGate.countDown()
        awaitStartedAfterWarmUp(controller)

        assertEquals(1, asr.warmUps.get())
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    @Test fun `android 10 - a warm-up that could not finish still starts the session`() {
        val asr = WarmingAsr(requiresWarm = true).apply { warmFails = true }
        val controller = makeController(asr, mockk(relaxed = true))

        controller.onPttPressed()
        asr.warmGate.countDown()

        awaitStartedAfterWarmUp(controller)
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    @Test fun `other cars start listening at once without waiting for a warm-up`() {
        val asr = WarmingAsr(requiresWarm = false)
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(asr, mockk(relaxed = true), earcon = earcon, context = stubbedContext())
        val shown = Collections.synchronizedList(mutableListOf<String>())
        controller.showListeningOverlay = { text -> shown.add(text) }

        controller.onPttPressed()

        // Same as before the Android 10 change: the cue and the listening state on the press
        // itself, no warm-up job, the pill opens as «Слушаю» and never shows «Думаю».
        assertTrue(controller.listening.value)
        verify(exactly = 1) { earcon.ok() }
        assertNull(controller.warmupJobForTest())
        awaitSubscribed(asr.events)
        awaitTrue { shown.isNotEmpty() }
        assertEquals(listOf("Слушаю"), shown)
        assertEquals(0, asr.warmUps.get())
        controller.onPttPressed()
        awaitTrue { !controller.listening.value }
    }

    // --- Round A: Arabic question mark keeps close-after-command session open ---

    // --- Round C: cloud STT decode failures and missing-cloud-key PTT announcement ---

    @Test fun `DecodeFailed plays fail earcon and keeps the continuous session open`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val controller = makeController(fakeAsr, dispatcher, earcon = earcon, context = stubbedContext())

        startSession(controller, fakeAsr)
        clearMocks(earcon)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.DecodeFailed("timeout"))
        awaitVerify { verify(exactly = 1) { earcon.fail() } }
        assertTrue(controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitVerify { coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
        assertTrue(controller.listening.value)
    }

    @Test fun `ptt when not ready on DE shows cloud stt missing string and speaks DE failed`() {
        val fakeAsr = FakeContinuousAsr(ready = false)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val journal = VoiceJournal()
        val ttsEngine = quietTtsEngine()
        val controller = makeController(
            fakeAsr,
            dispatcher,
            ttsEngine = ttsEngine,
            journal = journal,
            context = stubbedContext(),
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.DE) },
            ttsEnabled = true,
        )
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { text -> answers.add(text) }

        controller.onPttPressed()

        assertEquals(VoiceUiState.NotUnderstood(""), controller.state.value)
        assertEquals(1, journal.entries.value.size)
        assertEquals(VoiceJournalEntry.Outcome.ERROR, journal.entries.value.first().outcome)
        assertFalse(controller.listening.value)
        awaitTrue { answers.contains(cloudSttMissingMsg) }
        awaitVerify { verify(exactly = 1) { ttsEngine.speak(VoiceLanguage.DE.failed) } }
    }

    @Test fun `empty cloud segment does not reset silence countdown for PL and auto-stops at 30s`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(
            fakeAsr,
            mockk(relaxed = true),
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.PL) },
        )

        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(20_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(6_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(11_000L))

        awaitTrue { !controller.listening.value }
    }

    @Test fun `speech start still resets silence countdown for RU when no utterance follows`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        val controller = makeController(
            fakeAsr,
            dispatcher,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.RU) },
        )

        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(20_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(6_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(11_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))

        awaitVerify { coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
        assertTrue(controller.listening.value)
    }

    @Test fun `non-empty utterance restarts silence countdown for PL so session stays open after 11s`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val journal = VoiceJournal()
        val controller = makeController(
            fakeAsr,
            mockk(relaxed = true),
            journal = journal,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = VoiceLanguage.PL) },
        )

        startSession(controller, fakeAsr)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(20_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("otwórz okno"))
        awaitTrue { journal.entries.value.size == 1 && controller.routingJobForTest() == null }

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(6_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(11_000L))
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("jaki zasięg"))
        awaitTrue { journal.entries.value.size == 2 && controller.routingJobForTest() == null }

        assertTrue(controller.listening.value)
    }

    // --- Round 3: card-answer openSession and suspended-window resume ---

    @Test fun `openSession returns REFUSED while a session is running and leaves it untouched`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))

        startSession(controller, fakeAsr)

        assertEquals(
            SessionOpenResult.REFUSED,
            controller.openSession(ListeningMode.QUESTION, 15_000L),
        )
        assertTrue(controller.listening.value)
        // No leaked opening window may close the running session at the requested 15 s.
        advanceVirtualTime(20_000L)
        assertTrue(controller.listening.value)
    }

    @Test fun `openSession returns REFUSED when the recognizer is not ready`() {
        val fakeAsr = FakeContinuousAsr(ready = false)
        val controller = makeController(fakeAsr, mockk(relaxed = true))

        assertEquals(SessionOpenResult.REFUSED, controller.openSession(ListeningMode.CARD, 30_000L))
        assertFalse(controller.listening.value)
    }

    // CLL-01 (real controller seam, plan F3): a programmatic answer-window open must not
    // stop TTS — on the real engine stop() drops queued speech, which is exactly how the
    // ringing announcement used to be cut. The double's stop() clears its queue, so a
    // stopSpeech=true regression empties it observably here.
    @Test fun `CLL-01 openSession while an announcement is queued never stops speech`() {
        val previousInCall = CallActivityProbe.inCall
        CallActivityProbe.inCall = { false }
        try {
            val fakeAsr = FakeContinuousAsr(ready = true)
            val queued = Collections.synchronizedList(mutableListOf<String>())
            val stopCalls = AtomicInteger(0)
            val ttsEngine = mockk<TtsEngine>(relaxed = true) {
                every { speaking } returns MutableStateFlow(false)
                every { audible() } returns false
                every { stop() } answers { stopCalls.incrementAndGet(); queued.clear() }
            }
            val controller = makeController(fakeAsr, mockk(relaxed = true), ttsEngine = ttsEngine)
            queued += "Anna de Vries is calling. Answer?"

            assertEquals(
                SessionOpenResult.OPENED,
                controller.openSession(ListeningMode.QUESTION, 20_000L),
            )
            awaitTrue { controller.listening.value }

            assertEquals("openSession must not stop the queued announcement", 0, stopCalls.get())
            assertEquals(
                "the queued announcement must still be there to play to its end",
                listOf("Anna de Vries is calling. Answer?"),
                queued.toList(),
            )
        } finally {
            CallActivityProbe.inCall = previousInCall
        }
    }

    // CLL-04 (real controller seam): while a call is active no programmatic session opens.
    @Test fun `CLL-04 openSession is refused while a call is active`() {
        val previousInCall = CallActivityProbe.inCall
        CallActivityProbe.inCall = { true }
        try {
            val fakeAsr = FakeContinuousAsr(ready = true)
            val controller = makeController(fakeAsr, mockk(relaxed = true))

            assertEquals(SessionOpenResult.REFUSED, controller.openSession(ListeningMode.QUESTION, 20_000L))
            assertFalse(controller.listening.value)
        } finally {
            CallActivityProbe.inCall = previousInCall
        }
    }

    // CLL-04 (real controller seam): a session still warming up is closed by the Stage
    // Close output (what the bridge sends when a call becomes active) and never opens.
    @Test fun `CLL-04 closing during warm-up means the session never opens`() {
        val previousInCall = CallActivityProbe.inCall
        CallActivityProbe.inCall = { false }
        try {
            val asr = WarmingAsr(requiresWarm = true)
            val controller = makeController(asr, mockk(relaxed = true))

            assertEquals(
                SessionOpenResult.WARMING_UP,
                controller.openSession(ListeningMode.QUESTION, 20_000L),
            )
            awaitIoTrue { asr.warmUps.get() == 1 }
            assertFalse(controller.listening.value)

            controller.applyListening(ListeningOutput.Close)
            asr.warmGate.countDown()

            awaitIoTrue { controller.warmupJobForTest()?.isActive != true }
            assertFalse("a session closed while warming up must never open", controller.listening.value)
            assertEquals(
                "nothing was forwarded to the recognizer",
                0,
                asr.events.subscriptionCount.value,
            )
        } finally {
            CallActivityProbe.inCall = previousInCall
        }
    }

    // CLL-04 (real controller seam): an already-open session is closed by the Stage Close
    // output the bridge applies when a call becomes active.
    @Test fun `CLL-04 an open session closes on the stage close output`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))

        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Close)

        awaitTrue { !controller.listening.value }
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        assertFalse(controller.listening.value)
    }

    // CLL-02 (real controller seam): while the phone rings (probe ringing, not in a call)
    // local resolvers are bypassed — a phrase they would claim is handed to the bridge
    // instead of dispatched; once ringing ends the same phrase dispatches locally again.
    @Test fun `CLL-02 while ringing local resolvers are bypassed and dispatch resumes after`() {
        val previousActive = CallActivityProbe.active
        val previousInCall = CallActivityProbe.inCall
        try {
            val fakeAsr = FakeContinuousAsr(ready = true)
            val dispatcher = mockk<ActionDispatcher>(relaxed = true)
            coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
            val journal = VoiceJournal()
            val controller = makeController(fakeAsr, dispatcher, journal = journal)
            val handedOff = Collections.synchronizedList(mutableListOf<String>())
            CoroutineScope(StandardTestDispatcher(testScheduler)).launch {
                controller.utterances.collect { handedOff += it }
            }

            startSession(controller, fakeAsr)

            CallActivityProbe.active = { true }
            CallActivityProbe.inCall = { false }
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
            awaitTrue { handedOff.toList() == listOf("закрой окна") }
            coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
            awaitTrue {
                journal.entries.value.any { it.refusal == VoiceRefusal.RINGING_CALL }
            }

            CallActivityProbe.active = { false }
            fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
            awaitVerify { coVerify(exactly = 1) { dispatcher.dispatch(match { it.command == "车窗关闭" }, any()) } }
        } finally {
            CallActivityProbe.active = previousActive
            CallActivityProbe.inCall = previousInCall
        }
    }

    @Test fun `card answer window starts at the first capture frame not at session open`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val rawFrames = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        audioCapture.stubFrames(rawFrames)
        val controller = makeController(fakeAsr, mockk(relaxed = true), audioCapture = audioCapture)

        assertEquals(SessionOpenResult.OPENED, controller.openSession(ListeningMode.CARD, 5_000L))
        awaitTrue { controller.listening.value }
        awaitSubscribed(rawFrames)

        // Beyond the whole window: with no frame forwarded yet, nothing may close.
        advanceVirtualTime(10_000L)
        assertTrue("the window must not run before the first frame", controller.listening.value)

        rawFrames.tryEmit(shortArrayOf(1))
        awaitTrue { fakeAsr.recordedFrames.isNotEmpty() }

        advanceVirtualTime(4_900L)
        assertTrue("still inside the window counted from the first frame", controller.listening.value)
        advanceVirtualTime(200L)
        assertFalse("the window runs from the first frame, not from the open", controller.listening.value)
    }

    @Test fun `noise speech start restores the suspended window only at a 1_5s silence tick`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true), followUpSeconds = 8)
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 5_000L))

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        testScheduler.runCurrent()
        advanceVirtualTime(10_000L)
        assertTrue("the suspended window timer must not close the session", controller.listening.value)

        // The 0.8 s closing tick and a 1.499 s tick must not resume the window: had either
        // resumed it, the restarted 5 s timer would have fired during these advances.
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(800L))
        testScheduler.runCurrent()
        advanceVirtualTime(10_000L)
        assertTrue("an 800ms tick must not resume the window", controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(1_499L))
        testScheduler.runCurrent()
        advanceVirtualTime(10_000L)
        assertTrue("a tick below 1500ms must not resume the window", controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(1_500L))
        testScheduler.runCurrent()
        advanceVirtualTime(4_900L)
        assertTrue("inside the resumed full window", controller.listening.value)
        advanceVirtualTime(200L)
        assertFalse("the resumed window closes after its full length", controller.listening.value)
    }

    @Test fun `the 0_8s closing tick before a decode does not close the session and the utterance still routes`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val journal = VoiceJournal()
        val controller = makeController(
            fakeAsr,
            mockk(relaxed = true),
            journal = journal,
            followUpSeconds = 5,
        )
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 5_000L))

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(800L))
        testScheduler.runCurrent()

        // A decode gap longer than the window: a window resumed by the closing tick would
        // have ended the session here and the utterance below would be lost.
        advanceVirtualTime(10_000L)
        assertTrue(controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("hello"))
        awaitTrue {
            journal.entries.value.any { it.transcript == "hello" } && controller.routingJobForTest() == null
        }
        assertTrue("the session survived the decode gap and routed the utterance", controller.listening.value)
    }

    // --- Hand-off order of phrases whose results arrive together -----------------------------

    /** Records each NLU dispatch as it starts and ends; a command in [hold] takes that long. */
    private fun recordingDispatcher(log: MutableList<String>, hold: Map<String, Long>): ActionDispatcher {
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } coAnswers {
            val command = firstArg<ActionDef>().command
            log.add("start $command")
            try {
                delay(hold[command] ?: 0L)
                log.add("end $command")
            } catch (e: CancellationException) {
                log.add("cancelled $command")
                throw e
            }
            DispatchResult(true)
        }
        return dispatcher
    }

    private fun emitTwoPhrases(asr: FakeContinuousAsr) {
        asr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        asr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой люк"))
        testScheduler.runCurrent()
    }

    @Test fun `two phrases arriving together are handed off in spoken order`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val log = Collections.synchronizedList(mutableListOf<String>())
        val controller = makeController(fakeAsr, recordingDispatcher(log, mapOf("车窗关闭" to 500L)))
        startSession(controller, fakeAsr)

        emitTwoPhrases(fakeAsr)
        awaitTrue { log.size == 4 }

        assertEquals(listOf("start 车窗关闭", "end 车窗关闭", "start 天窗打开0", "end 天窗打开0"), log.toList())
    }

    @Test fun `a blocked first dispatch delays the next phrase by at most the order wait`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val log = Collections.synchronizedList(mutableListOf<String>())
        val controller = makeController(fakeAsr, recordingDispatcher(log, mapOf("车窗关闭" to 60_000L)))
        startSession(controller, fakeAsr)

        emitTwoPhrases(fakeAsr)
        advanceVirtualTime(1_400L)
        assertEquals(listOf("start 车窗关闭"), log.toList())

        advanceVirtualTime(200L)
        assertEquals(listOf("start 车窗关闭", "start 天窗打开0", "end 天窗打开0"), log.toList())
    }

    @Test fun `barge-in cancels the dispatching phrase and the one waiting behind it`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val log = Collections.synchronizedList(mutableListOf<String>())
        val ttsEngine = quietTtsEngine()
        val controller = makeController(
            fakeAsr,
            recordingDispatcher(log, mapOf("车窗关闭" to 60_000L)),
            ttsEngine = ttsEngine,
        )
        startSession(controller, fakeAsr)
        emitTwoPhrases(fakeAsr)
        assertEquals(listOf("start 车窗关闭"), log.toList())

        every { ttsEngine.audible() } returns true
        controller.onPttPressed()
        advanceVirtualTime(5_000L)

        assertEquals(listOf("start 车窗关闭", "cancelled 车窗关闭"), log.toList())
        assertTrue(controller.listening.value)
    }

    @Test fun `an older silence tick does not clear driverSpeaking while new speech is heard`() {
        val fakeAsr = FakeContinuousAsr(ready = true)
        val controller = makeController(fakeAsr, mockk(relaxed = true))
        startSession(controller, fakeAsr)
        val speechActivity = fakeAsr.speechActivity!!

        speechActivity(true)
        assertTrue(controller.driverSpeaking.value)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(100L))
        advanceVirtualTime(20L)
        assertTrue(controller.driverSpeaking.value)

        speechActivity(false)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(200L))
        advanceVirtualTime(20L)
        assertFalse(controller.driverSpeaking.value)
    }
}
