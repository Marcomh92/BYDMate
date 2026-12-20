package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.voice.SpeechSink
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P4-T1: [VoiceController] as the real [com.bydmate.app.assistant.voice.VoiceSessionPort]
 * behind a real [com.bydmate.app.assistant.voice.AssistantVoiceBridge] (P2Harness engine +
 * scripted LLM). Adversary angles: a locally unhandled utterance that never reaches the
 * bridge, a listening window that still routes locally, a barge-in swallowed by the
 * controller, a tap-ignored cue that never sounds, an automation `agent_query` that
 * bypasses the real engine, and a one-word echo of a Stage-spoken reply starting a
 * spurious second turn (H1: production priming is SpeechSink.onSpoken at audio start).
 *
 * Plain JUnit like the Ask/Language/Precedence rigs: nothing here needs Robolectric
 * (mock Context, `appStringsOver`, P2Harness is plain JUnit; unitTests return defaults).
 */
class VoiceControllerBridgePortTest {

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    /** Fake [TtsEngine.SpeechQueue] whose message-audio-start the test fires manually. */
    private class FakeSpeechQueue : TtsEngine.SpeechQueue {
        private var listener: TtsEngine.SpeechQueue.MessageListener? = null

        override fun enqueue(text: String): Boolean = text.isNotBlank()

        override fun endMessage() = Unit

        override fun finish() = Unit

        override fun setMessageListener(listener: TtsEngine.SpeechQueue.MessageListener?) {
            this.listener = listener
        }

        fun fireStart(id: Int) = listener?.onMessageAudioStart(id)
    }

    private val harness = P2Harness()
    private val rigs = mutableListOf<Rig>()

    @After fun tearDown() {
        rigs.forEach { it.close() }
        harness.close()
    }

    private inner class Rig(
        val controller: VoiceController,
        val asr: FakeContinuousAsr,
        val tts: TtsEngine,
        val earcon: VoiceEarcon,
        val speaking: MutableStateFlow<Boolean>,
        val journal: VoiceJournal,
    ) {
        val barges = mutableListOf<Unit>()
        val sessionEnded = mutableListOf<Unit>()

        // Collector coroutines live on this scope so tearDown cancels them (L2): the
        // production Dispatchers.Default collectors used to leak one suspended
        // collector per rig for the lifetime of the test JVM.
        // Unconfined (not Default) so both subscriptions register synchronously during
        // Rig construction: the controller emits bargeIns/sessionEnded via tryEmit on
        // replay=0 SharedFlows, and a value emitted with zero subscribers is dropped
        // even with extraBufferCapacity > 0 — collecting later never receives it.
        // Subscribing inline before any test action removes that race entirely.
        private val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        init {
            collectorScope.launch {
                controller.bargeIns.collect { synchronized(barges) { barges += it } }
            }
            collectorScope.launch {
                controller.sessionEnded.collect { synchronized(sessionEnded) { sessionEnded += it } }
            }
        }

        fun bargeCount(): Int = synchronized(barges) { barges.size }

        fun sessionEndedCount(): Int = synchronized(sessionEnded) { sessionEnded.size }

        fun close() = collectorScope.cancel()

        /** Starts a session and speaks [text] as the driver's final utterance. */
        fun say(text: String) {
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitTrue { asr.events.subscriptionCount.value >= 1 }
            asr.events.tryEmit(ContinuousAsrEvent.Utterance(text))
            runBlocking { withTimeout(AWAIT_MS) { controller.routingJobForTest()?.join() } }
        }
    }

    private fun rig(echoFilter: SelfEchoFilter = SelfEchoFilter()): Rig {
        val gate = mockk<VoiceGate> {
            every { isEnabled() } returns true
            every { vehicleSnapshot() } returns null
            every { snapshotAgeMs() } returns null
            every { rangeKm() } returns null
            every { ttsEnabled() } returns true
        }
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns kotlinx.coroutines.flow.flow { }
        val resolver = mockk<VoiceAutomationResolver>()
        coEvery { resolver.match(any()) } returns null
        val ctx = mockk<Context>(relaxed = true)
        val speaking = MutableStateFlow(false)
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { this@mockk.speaking } returns speaking
            every { audible() } answers { speaking.value }
            every { speak(any()) } returns true
        }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val asr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = VoiceController(
            audioCapture,
            mockk<ActionDispatcher>(relaxed = true),
            earcon,
            gate,
            mockk<AutomationEngine>(relaxed = true),
            resolver,
            ctx,
            tts,
            journal,
            asr,
            agentIdentity = { AgentIdentity("Лео", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(ctx),
            echoFilter = echoFilter,
        )
        // Immediate dispatcher, assigned before the lazy process-lifetime scope is first
        // used: launches run eagerly to their first suspension on the caller thread, and
        // delay() (listening windows) stays on the real-time default executor, so awaiting
        // the synchronous route joins below stays deterministic without a test scheduler.
        controller.coroutineDispatcher = Dispatchers.Unconfined
        controller.injectAssistantVoiceBridge(harness.bridge)
        return Rig(controller, asr, tts, earcon, speaking, journal).also { rigs += it }
    }

    @Test fun `unhandled utterance falls back through the bridge and speaks the engine reply`() {
        val r = rig()
        harness.llm.enqueueText("The charge is fine.")

        r.say("how is the charge")

        awaitTrue { harness.speech.allTexts().contains("The charge is fine.") }
        assertEquals(listOf("how is the charge"), harness.transcript.userLines.toList())
    }

    @Test fun `question listening window sends even a local command phrase into a bridge turn`() {
        val r = rig()
        harness.llm.enqueueText("Second one it is.")
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 60_000L))

        // "закрой окна" resolves locally without the window (pinned in PrecedenceTest); the
        // QUESTION policy must bypass the local resolvers and hand it to the bridge verbatim.
        r.asr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))

        awaitTrue { harness.speech.allTexts().contains("Second one it is.") }
        assertEquals(listOf("закрой окна"), harness.transcript.userLines.toList())
        val entry = r.journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceRefusal.AGENT_FOLLOWUP_WINDOW, entry.refusal)
    }

    @Test fun `stage close output ends the voice session and emits sessionEnded once`() {
        val r = rig()
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }

        r.controller.applyListening(ListeningOutput.Close)

        awaitTrue { !r.controller.listening.value }
        awaitTrue { r.sessionEndedCount() >= 1 }
    }

    @Test fun `ptt while audible barges in and stops playback`() {
        val r = rig()
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        r.speaking.value = true

        r.controller.onPttPressed()

        awaitTrue { r.bargeCount() >= 1 }
        verify(atLeast = 1) { r.tts.stop() }
        assertTrue(r.controller.listening.value)
    }

    // A5: every reset trigger must invalidate the scheduled window close; the session
    // outlives the original window while no session-ended is emitted. Windows are short
    // real-time (the rig's delay runs on the real executor) with a wide margin.

    @Test fun `Cancel output drops the open window so its timer cannot end the session`() {
        val r = rig()
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, WINDOW_MS))

        r.controller.applyListening(ListeningOutput.Cancel)
        Thread.sleep(PAST_WINDOW_MS)

        assertTrue("the session survives past the cancelled window", r.controller.listening.value)
        assertEquals(0, r.sessionEndedCount())
    }

    @Test fun `PTT barge-in drops the open window without ending the session`() {
        val r = rig()
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, WINDOW_MS))
        r.speaking.value = true

        r.controller.onPttPressed()
        awaitTrue { r.bargeCount() >= 1 }
        Thread.sleep(PAST_WINDOW_MS)

        assertTrue(r.controller.listening.value)
        assertEquals(0, r.sessionEndedCount())
    }

    @Test fun `ASR SpeechStart suspends the window timer but keeps the question mode for the utterance`() {
        val r = rig()
        harness.llm.enqueueText("After speech start.")
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, WINDOW_MS))

        r.asr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        Thread.sleep(PAST_WINDOW_MS)

        assertTrue("the suspended window timer must not end the session", r.controller.listening.value)
        assertEquals(0, r.sessionEndedCount())

        r.asr.events.tryEmit(ContinuousAsrEvent.Utterance("yes please"))
        awaitTrue { harness.speech.allTexts().contains("After speech start.") }
        assertTrue(
            "the utterance still routes as the answer to the held question",
            r.journal.entries.value.any {
                it.route == VoiceJournalEntry.Route.AGENT &&
                    it.refusal == VoiceRefusal.AGENT_FOLLOWUP_WINDOW
            },
        )
    }

    @Test fun `a driver utterance clears the window timer while routing as the follow-up answer`() {
        val r = rig()
        harness.llm.enqueueText("Window answer.")
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, WINDOW_MS))

        // A phrase the local resolvers would claim without a window (see PrecedenceTest):
        // the QUESTION window must route it verbatim and drop its own timer.
        r.asr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { harness.speech.allTexts().contains("Window answer.") }
        assertEquals(listOf("закрой окна"), harness.transcript.userLines.toList())

        Thread.sleep(PAST_WINDOW_MS)
        assertTrue("the answered window's timer must not end the session afterwards", r.controller.listening.value)
        assertEquals(0, r.sessionEndedCount())
    }

    @Test fun `ignored tap plays the busy earcon`() {
        val r = rig()

        r.controller.onTapIgnored()

        verify(exactly = 1) { r.earcon.busy() }
    }

    @Test fun `stage spoken reply primes the echo filter so its one word echo is refused without a second turn`() {
        // E2E H1 guard. Production priming is SpeechSink.onSpoken at audio start, wired to
        // the shared SelfEchoFilter in AssistantModule.provideStageSpeech and unit-pinned in
        // SpeechSinkTest. P2Harness' FakeStageSpeech bypasses SpeechSink, so this test feeds
        // the exact reply text the Stage enqueued through a real SpeechSink into the same
        // filter instance the controller routes with; the capture-thread playback-end mark
        // (onPlaybackEnd on the audible true->false frame transition) is called directly
        // because this rig's captureSession is an empty flow with no frame mark.
        val echoFilter = SelfEchoFilter()
        val r = rig(echoFilter = echoFilter)
        harness.llm.enqueueText("The windows are closed.")

        r.say("how are the windows")
        awaitTrue { harness.speech.allTexts().contains("The windows are closed.") }
        awaitTrue { r.controller.listening.value }

        val queue = FakeSpeechQueue()
        val sinkTts = mockk<TtsEngine>(relaxed = true) {
            every { startQueue() } returns queue
        }
        val sink = SpeechSink(sinkTts, ttsEnabled = { true }, onSpoken = echoFilter::noteSpoken)
        val handle = sink.start(object : SpeechEventListener {
            override fun onMessageAudioStart(id: Int) = Unit
            override fun onMessageAudioEnd(id: Int) = Unit
            override fun onDrained() = Unit
        })
        assertNotNull(handle)
        assertTrue(handle!!.enqueue("The windows are closed."))
        queue.fireStart(0)
        echoFilter.onPlaybackEnd()

        // One-word echo inside the 1.5 s single-word window, right after playback end.
        r.asr.events.tryEmit(ContinuousAsrEvent.Utterance("closed"))

        awaitTrue {
            r.journal.entries.value.any {
                it.transcript == "closed" &&
                    it.route == VoiceJournalEntry.Route.REFUSED &&
                    it.refusal == VoiceRefusal.ECHO
            }
        }
        // The REFUSED journal record is written on the echo path before any hand-off could
        // happen, so the bridge transcript is deterministically still turn-free for "closed".
        assertEquals(listOf("how are the windows"), harness.transcript.userLines.toList())
    }

    @Test fun `automation agent_query runs a detached turn on the real engine and speaks the reply`() = runTest {
        harness.llm.enqueueText("Detached answer.")
        val speaking = MutableStateFlow(false)
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { this@mockk.speaking } returns speaking
            every { speak(any()) } returns true
        }
        val gate = mockk<VoiceGate> {
            every { isEnabled() } returns true
            every { ttsEnabled() } returns true
        }
        val actions = VoiceAutomationActions(
            ttsEngine = tts,
            audioCapture = mockk(relaxed = true),
            gate = gate,
            assistantEngine = dagger.Lazy { harness.engine },
            voiceController = dagger.Lazy { mockk<VoiceController> {
                every { listening } returns MutableStateFlow(false)
                every { sessionActive() } returns false
            } },
            settings = harness.settings,
            context = mockk<Context>(relaxed = true),
            strings = appStringsOver(mockk(relaxed = true)),
        )
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }

        // runTest virtual time: speakGuarded's SPEAK_START_TIMEOUT_MS wait is skipped
        // instead of costing ~3 s of real time when `speaking` never flips (L1).
        val result = actions.agentQuery("what is the charge")

        assertTrue("agent_query not fired: $result", result.success)
        verify(exactly = 1) { tts.speak("Detached answer.") }
    }

    private fun awaitTrue(timeoutMs: Long = AWAIT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    private companion object {
        const val AWAIT_MS = 10_000L
        const val WINDOW_MS = 500L
        const val PAST_WINDOW_MS = 1_300L
    }
}
