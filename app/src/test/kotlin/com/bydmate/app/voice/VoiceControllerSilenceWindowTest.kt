package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.di.VoiceModule
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Voice-speed U1 controller/gate wiring: the suspended-window resume silence derived from the
 * configured silence threshold, and the [VoiceGate] default plus the production gate's prefs
 * decoding that feeds it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerSilenceWindowTest {

    // Virtual-time scheduler for the controller under test (fresh per test method).
    private val testScheduler = TestCoroutineScheduler()

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow { emitAll(events) }
    }

    private class MutableThresholdGate(var thresholdMs: Int) : VoiceGate {
        override fun isEnabled(): Boolean = true
        override fun vehicleSnapshot(): DiParsData? = null
        override fun ttsEnabled(): Boolean = false
        override fun silenceThresholdMs(): Int = thresholdMs
    }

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

    private fun advanceVirtualTime(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    private fun makeController(fakeAsr: FakeContinuousAsr, gate: VoiceGate): VoiceController {
        val audioCapture = mockk<AudioCapture>(relaxed = true).also {
            every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        }
        val ttsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
        }
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null
        val context = mockk<Context>(relaxed = true)
        val controller = VoiceController(
            audioCapture,
            mockk<ActionDispatcher>(relaxed = true),
            mockk(relaxed = true),
            gate,
            mockk<AutomationEngine>(relaxed = true),
            automationResolver,
            context,
            ttsEngine,
            VoiceJournal(),
            fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context),
        )
        // Virtual-time seam: must be set before the lazy scope is first used.
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
        return controller
    }

    private fun startSession(controller: VoiceController, asr: FakeContinuousAsr) {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitTrue { asr.events.subscriptionCount.value >= 1 }
    }

    private fun defaultGate(): VoiceGate = object : VoiceGate {
        override fun isEnabled(): Boolean = true
        override fun vehicleSnapshot(): DiParsData? = null
        override fun ttsEnabled(): Boolean = true
    }

    private fun contextReturning(prefs: FakeSharedPreferences): Context = mockk {
        every { getSharedPreferences("voice", Context.MODE_PRIVATE) } returns prefs
    }

    @Test
    fun `window resume silence is the 1500 ms floor raised above threshold plus 200 ms`() {
        val cases = mapOf(
            -500 to 1500L,
            0 to 1500L,
            300 to 1500L,
            800 to 1500L,
            1299 to 1500L,
            1300 to 1500L,
            1301 to 1501L,
            8000 to 8200L,
            10_000 to 10_200L,
        )
        for ((threshold, expected) in cases) {
            assertEquals(
                "threshold $threshold",
                expected,
                VoiceController.windowResumeSilenceMs(threshold),
            )
        }
    }

    @Test
    fun `a gate that does not override the silence threshold keeps the 800 ms default`() {
        assertEquals(800, defaultGate().silenceThresholdMs())
        assertEquals(
            AssistantSettings.DEFAULT_SILENCE_THRESHOLD_MS,
            defaultGate().silenceThresholdMs(),
        )
        assertEquals(GigaAmAsrEngine.VAD_MIN_SILENCE_MS, defaultGate().silenceThresholdMs())
    }

    @Test
    fun `provideVoiceGate reads the configured silence threshold from the voice prefs`() {
        fun gateWith(stored: Any?): VoiceGate = VoiceModule.provideVoiceGate(
            contextReturning(
                FakeSharedPreferences().seed(AssistantSettings.KEY_SILENCE_THRESHOLD_MS, stored),
            ),
        )

        assertEquals(1200, gateWith(1200).silenceThresholdMs())
        assertEquals(1500, gateWith(1500L).silenceThresholdMs())
        assertEquals(
            "above-range stored values clamp to the 10000 ms maximum",
            10_000,
            gateWith(99_999).silenceThresholdMs(),
        )
        assertEquals(
            "below-range stored values clamp to the 300 ms minimum",
            300,
            gateWith(10).silenceThresholdMs(),
        )
        assertEquals(800, gateWith("junk").silenceThresholdMs())
        assertEquals(
            800,
            VoiceModule.provideVoiceGate(contextReturning(FakeSharedPreferences())).silenceThresholdMs(),
        )
    }

    @Test
    fun `session with a 2000 ms threshold resumes the suspended window only at a 2200 ms silence tick`() {
        val fakeAsr = FakeContinuousAsr()
        val gate = MutableThresholdGate(thresholdMs = 800)
        val controller = makeController(fakeAsr, gate)
        // Changed after construction but before the session starts: the resume silence
        // must be read at session start (2000 + 200 = 2200 ms), not frozen at construction
        // (which would resume at the 1500 ms floor).
        gate.thresholdMs = 2000
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 5_000L))

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SpeechStart)
        testScheduler.runCurrent()
        advanceVirtualTime(10_000L)
        assertTrue("the suspended window timer must not close the session", controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(2_199L))
        testScheduler.runCurrent()
        advanceVirtualTime(10_000L)
        assertTrue("a 2199ms tick must not resume the window for a 2000ms threshold", controller.listening.value)

        fakeAsr.events.tryEmit(ContinuousAsrEvent.SilenceTick(2_200L))
        testScheduler.runCurrent()
        advanceVirtualTime(4_900L)
        assertTrue("inside the resumed full window", controller.listening.value)
        advanceVirtualTime(200L)
        assertFalse("the resumed window closes after its full length", controller.listening.value)
    }

    private fun emit(asr: FakeContinuousAsr, event: ContinuousAsrEvent) {
        asr.events.tryEmit(event)
        testScheduler.runCurrent()
    }

    @Test
    fun `a 60 s answer window is not cut at the 30 s auto-stop`() {
        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(fakeAsr, MutableThresholdGate(thresholdMs = 800))
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.CARD, AssistantBudgets.MAX_LISTEN_MS))
        testScheduler.runCurrent()

        advanceVirtualTime(AssistantBudgets.MAX_LISTEN_MS - 1)
        assertTrue("open until the window ends", controller.listening.value)
        advanceVirtualTime(1L)
        assertFalse(controller.listening.value)
    }

    @Test
    fun `silence inside a 60 s answer window stops the session only when the window is used up`() {
        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(fakeAsr, MutableThresholdGate(thresholdMs = 800))
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.CARD, AssistantBudgets.MAX_LISTEN_MS))
        // The first tick after a window opens only restarts the silence count.
        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L))

        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L + 59_999L))
        assertTrue("59999 ms of silence is inside the window", controller.listening.value)
        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L + 60_000L))
        assertFalse(controller.listening.value)
    }

    @Test
    fun `a short window leaves the 30 s silence auto-stop as it was`() {
        val fakeAsr = FakeContinuousAsr()
        val controller = makeController(fakeAsr, MutableThresholdGate(thresholdMs = 800))
        startSession(controller, fakeAsr)
        controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 8_000L))
        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L))

        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L + 29_999L))
        assertTrue(controller.listening.value)
        emit(fakeAsr, ContinuousAsrEvent.SilenceTick(100L + 30_000L))
        assertFalse(controller.listening.value)
    }}
