package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.voice.SessionOpenResult
import com.bydmate.app.util.appStringsOver
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Take-over second round, voice-calls L-A: a call that becomes active while the real
 * [VoiceController] is still warming up, reported by the real bridge.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class StopForCallWarmUpTest {

    private val previousInCall = CallActivityProbe.inCall

    @After
    fun restoreProbe() {
        CallActivityProbe.inCall = previousInCall
    }

    /** warmUp() blocks on [warmGate], the way the real recognizer build blocks an IO thread. */
    private class WarmingAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 4)
        val warmStarted = CountDownLatch(1)
        val warmGate = CountDownLatch(1)
        @Volatile private var warm = false
        override fun isReady(): Boolean = true
        override fun isWarm(): Boolean = warm
        override fun requiresWarmBeforeListening(): Boolean = true
        override fun warmUp() {
            warmStarted.countDown()
            warmGate.await(5, TimeUnit.SECONDS)
            warm = true
        }
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    @Test
    fun `L-A a call during the warm-up means the session never opens`() = runTest {
        CallActivityProbe.inCall = { false }
        val asr = WarmingAsr()
        val context = mockk<Context>(relaxed = true)
        val gate = mockk<VoiceGate>(relaxed = true)
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        val tts = mockk<TtsEngine>(relaxed = true)
        every { tts.speaking } returns MutableStateFlow(false)
        val controller = VoiceController(
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), gate,
            mockk(relaxed = true), mockk(relaxed = true), context, tts, VoiceJournal(), asr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context),
        )
        controller.coroutineDispatcher = StandardTestDispatcher(testScheduler)
        val harness = P2Harness()
        try {
            controller.injectAssistantVoiceBridge(harness.bridge)
            // The bridge believes no session is open: it never saw a Listen for this one.
            harness.bridge.closeVoiceSession()
            assertEquals(SessionOpenResult.WARMING_UP, controller.openSession(ListeningMode.QUESTION, 20_000L))
            runCurrent()
            asr.warmStarted.await(5, TimeUnit.SECONDS)
            val warmUp = controller.warmupJobForTest()!!

            harness.bridge.stopForCall()
            asr.warmGate.countDown()
            warmUp.join()
            runCurrent()

            assertFalse("a session closed while warming up must never open", controller.listening.value)
            assertEquals(0, asr.events.subscriptionCount.value)
        } finally {
            harness.close()
        }
    }
}
