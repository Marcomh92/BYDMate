package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * U3 live-partial isolation in [VoiceController]: a [ContinuousAsrEvent.Partial] reaches only
 * the overlay hook - it must never mutate timers, state, the journal or the utterance flow -
 * and the interim text is cleared on Utterance, SpeechStart, PartialCleared and session end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerPartialTest {

    private val testScheduler = TestCoroutineScheduler()

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = flow { emitAll(events) }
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

    private inner class Harness {
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val partials = mutableListOf<String?>()
        val controller: VoiceController

        init {
            val audioCapture = mockk<AudioCapture>(relaxed = true).also {
                every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
            }
            val ttsEngine = mockk<TtsEngine>(relaxed = true) {
                every { speaking } returns MutableStateFlow(false)
            }
            val automationResolver = mockk<VoiceAutomationResolver>()
            coEvery { automationResolver.match(any()) } returns null
            val context = mockk<Context>(relaxed = true)
            val gate = object : VoiceGate {
                override fun isEnabled(): Boolean = true
                override fun vehicleSnapshot(): com.bydmate.app.data.remote.DiParsData? = null
                override fun ttsEnabled(): Boolean = false
            }
            controller = VoiceController(
                audioCapture,
                mockk<ActionDispatcher>(relaxed = true),
                mockk(relaxed = true),
                gate,
                mockk<AutomationEngine>(relaxed = true),
                automationResolver,
                context,
                ttsEngine,
                journal,
                fakeAsr,
                agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
                ttsModelManager = mockk(relaxed = true),
                ruStressMarker = RuStressMarker { null },
                selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
                appStrings = appStringsOver(context),
            )
            controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
            controller.showPartialHook = { text -> partials += text }
        }

        fun startSession() {
            controller.onPttPressed()
            awaitTrue { controller.listening.value }
            awaitTrue { fakeAsr.events.subscriptionCount.value >= 1 }
            partials.clear()
        }

        fun emit(event: ContinuousAsrEvent) {
            fakeAsr.events.tryEmit(event)
            testScheduler.runCurrent()
        }

        fun lastPartial(): String? = partials.lastOrNull()
    }

    @Test
    fun `Partial reaches only the overlay hook and mutates no state, journal or speaking flag`() {
        val harness = Harness()
        harness.startSession()
        harness.emit(ContinuousAsrEvent.SpeechStart)
        val stateAfterSpeech = harness.controller.state.value
        assertTrue(harness.controller.driverSpeaking.value)

        harness.emit(ContinuousAsrEvent.Partial("open the win"))

        assertEquals(listOf(null, "open the win"), harness.partials)
        assertEquals(stateAfterSpeech, harness.controller.state.value)
        assertTrue("session must keep listening", harness.controller.listening.value)
        assertTrue("driverSpeaking must stay set", harness.controller.driverSpeaking.value)
        assertTrue(
            "no journal entry may mention the interim text: ${harness.journal.entries.value}",
            harness.journal.entries.value.none { it.transcript.contains("open the win") },
        )
    }

    @Test
    fun `Partial before any speech still only reaches the hook`() {
        val harness = Harness()
        harness.startSession()
        harness.emit(ContinuousAsrEvent.Partial("early words"))
        assertEquals("early words", harness.lastPartial())
        assertTrue(harness.controller.listening.value)
        assertFalse(harness.controller.driverSpeaking.value)
        assertTrue(harness.journal.entries.value.isEmpty())
    }

    @Test
    fun `Utterance clears the interim text and journals only the final transcript`() {
        val harness = Harness()
        harness.startSession()
        harness.emit(ContinuousAsrEvent.SpeechStart)
        harness.emit(ContinuousAsrEvent.Partial("open the win"))
        harness.emit(ContinuousAsrEvent.Utterance("open the window"))

        assertNull("Utterance must clear the partial", harness.lastPartial())
        awaitTrue {
            harness.journal.entries.value.any { it.transcript == "open the window" }
        }
        assertTrue(
            harness.journal.entries.value.none { it.transcript == "open the win" },
        )
    }

    @Test
    fun `SpeechStart clears the previous phrase partial and PartialCleared clears without an utterance`() {
        val harness = Harness()
        harness.startSession()
        harness.emit(ContinuousAsrEvent.SpeechStart)
        harness.emit(ContinuousAsrEvent.Partial("first phrase words"))
        assertEquals("first phrase words", harness.lastPartial())

        harness.emit(ContinuousAsrEvent.SpeechStart)
        assertNull("new phrase SpeechStart must clear interim text", harness.lastPartial())

        harness.emit(ContinuousAsrEvent.Partial("second phrase words"))
        assertEquals("second phrase words", harness.lastPartial())
        harness.emit(ContinuousAsrEvent.PartialCleared)
        assertNull("PartialCleared must clear interim text", harness.lastPartial())
    }

    @Test
    fun `session end by PTT stop clears the interim text`() {
        val harness = Harness()
        harness.startSession()
        harness.emit(ContinuousAsrEvent.SpeechStart)
        harness.emit(ContinuousAsrEvent.Partial("words never finished"))
        assertEquals("words never finished", harness.lastPartial())

        harness.controller.onPttPressed()
        awaitTrue { !harness.controller.listening.value }
        assertNull("session teardown must clear interim text", harness.lastPartial())
    }

    @Test
    fun `a throwing partial hook never tears down the session`() {
        val harness = Harness()
        harness.startSession()
        harness.controller.showPartialHook = { throw IllegalStateException("overlay gone") }

        harness.emit(ContinuousAsrEvent.SpeechStart)
        harness.emit(ContinuousAsrEvent.Partial("whatever"))
        harness.emit(ContinuousAsrEvent.PartialCleared)

        assertTrue("session must survive a throwing overlay hook", harness.controller.listening.value)
    }
}
