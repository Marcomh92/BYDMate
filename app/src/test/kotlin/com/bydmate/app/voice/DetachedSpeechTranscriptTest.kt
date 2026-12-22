package com.bydmate.app.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.SessionTranscriptStore
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * I1 detached speech attribution: the recorder appends a detached spoken line only to the
 * detached automation chain remembered by its detached [SessionTranscriptRecorder.onTurn],
 * never to the live chain, and unknown/blank/live ids are safe no-ops. End to end,
 * [VoiceAutomationActions] reports the spoken line only after guarded speech succeeds for a
 * completed detached turn; a failed speech or a failed turn records nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DetachedSpeechTranscriptTest {

    private val strings = AppStrings(ApplicationProvider.getApplicationContext())
    private val localePreferences = LocalePreferences(ApplicationProvider.getApplicationContext())
    private val previousLanguage: String? = localePreferences.getLanguage()

    init {
        localePreferences.setLanguage("en")
    }

    @After
    fun restoreLanguage() {
        previousLanguage?.let { localePreferences.setLanguage(it) }
    }

    private fun output(
        reply: String?,
        turnId: Long = 42L,
        origin: TurnOrigin = TurnOrigin.AUTOMATION,
    ): TurnOutput =
        TurnOutput.cancelled(origin).copy(
            turnId = turnId,
            outcome = TurnOutcome.COMPLETED,
            finalReply = reply,
        )

    private fun detachedOutput(turnOutcome: TurnOutcome, reply: String?): TurnOutput {
        val failureValue = if (turnOutcome == TurnOutcome.FAILED) AssistantFailure.INTERNAL_ERROR else null
        return TurnOutput.cancelled(TurnOrigin.AUTOMATION).copy(
            outcome = turnOutcome,
            finalReply = reply,
            failure = failureValue,
            chainId = "detached-chain",
            sessionId = "detached-session",
        )
    }

    private fun makeActions(
        speakOk: Boolean,
        engine: AssistantEngine,
        recorder: SessionTranscriptRecorder,
    ): Pair<VoiceAutomationActions, TtsEngine> {
        val ttsEngine = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { speak(any()) } returns speakOk
        }
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.ttsEnabled() } returns true
        val controller = mockk<VoiceController>()
        every { controller.listening } returns MutableStateFlow(false)
        every { controller.sessionActive() } returns false
        val actions = VoiceAutomationActions(
            ttsEngine = ttsEngine,
            audioCapture = mockk(relaxed = true),
            gate = gate,
            assistantEngine = dagger.Lazy { engine },
            voiceController = dagger.Lazy { controller },
            settings = mockk<AssistantSettings> { every { voiceLanguage() } returns VoiceLanguage.EN },
            context = mockk<Context>(relaxed = true),
            strings = strings,
            transcript = recorder,
        )
        // Never touch the real static overlay in JVM tests.
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }
        return actions to ttsEngine
    }

    @Test
    fun `detached spoken line appends to the detached chain and leaves the live chain untouched`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(
            TurnInput.voice("live question"),
            output("live reply", origin = TurnOrigin.VOICE),
            "live-session",
            "live-chain",
        )
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")

        recorder.onDetachedSpokenLine("detached-chain", "spoken answer")

        val detached = checkNotNull(store.getChain("detached-chain"))
        assertEquals(listOf("spoken answer"), detached.turns.single().tts.spoken)
        assertTrue(detached.finalized)
        val live = checkNotNull(store.getChain("live-chain"))
        assertTrue(live.turns.single().tts.spoken.isEmpty())
        assertFalse("the live chain is never finalized by detached speech", live.finalized)
    }

    @Test
    fun `unknown blank chain ids and blank text are safe no-ops`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")

        recorder.onDetachedSpokenLine("no-such-chain", "must not land")
        recorder.onDetachedSpokenLine("  ", "must not land")
        recorder.onDetachedSpokenLine("detached-chain", "   ")

        assertEquals(listOf("detached-chain"), store.current().map { it.chainId })
        assertTrue(checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken.isEmpty())
    }

    @Test
    fun `the live chain id is not a detached chain`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(
            TurnInput.voice("live question"),
            output("live reply", origin = TurnOrigin.VOICE),
            "live-session",
            "live-chain",
        )
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")

        recorder.onDetachedSpokenLine("live-chain", "must not land")

        assertTrue(checkNotNull(store.getChain("live-chain")).turns.single().tts.spoken.isEmpty())
        assertTrue(checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken.isEmpty())
    }

    @Test
    fun `detached spoken line is redacted like every other recorded line`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")

        recorder.onDetachedSpokenLine("detached-chain", "call 06 12345678")

        val turn = checkNotNull(store.getChain("detached-chain")).turns.single()
        assertEquals(listOf("call <phone>"), turn.tts.spoken)
        assertTrue(turn.tts.redacted)
    }

    @Test
    fun `automation success records the spoken line on the detached chain`() = runTest {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached("weather summary") } returns DetachedTurnResult.Completed(
            detachedOutput(TurnOutcome.COMPLETED, "Answer text"),
        )
        val (actions, tts) = makeActions(speakOk = true, engine = engine, recorder = recorder)

        val result = actions.agentQuery("weather summary")

        assertTrue(result.success)
        verify(exactly = 1) { tts.speak("Answer text") }
        assertEquals(
            listOf("Answer text"),
            checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken,
        )
    }

    @Test
    fun `automation speech failure records nothing`() = runTest {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached("weather summary") } returns DetachedTurnResult.Completed(
            detachedOutput(TurnOutcome.COMPLETED, "Answer text"),
        )
        val (actions, _) = makeActions(speakOk = false, engine = engine, recorder = recorder)

        val result = actions.agentQuery("weather summary")

        assertFalse(result.success)
        assertTrue(checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken.isEmpty())
    }

    @Test
    fun `automation failed turn never speaks and records nothing`() = runTest {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached("weather summary") } returns DetachedTurnResult.Completed(
            detachedOutput(TurnOutcome.FAILED, null),
        )
        val (actions, tts) = makeActions(speakOk = true, engine = engine, recorder = recorder)

        val result = actions.agentQuery("weather summary")

        assertFalse(result.success)
        verify(exactly = 0) { tts.speak(any()) }
        assertTrue(checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken.isEmpty())
    }

    @Test
    fun `automation cancelled turn never speaks and records nothing`() = runTest {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.automation("ping"), output("detached reply"), "detached-session", "detached-chain")
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached("weather summary") } returns DetachedTurnResult.Completed(
            detachedOutput(TurnOutcome.CANCELLED, null),
        )
        val (actions, tts) = makeActions(speakOk = true, engine = engine, recorder = recorder)

        val result = actions.agentQuery("weather summary")

        assertFalse(result.success)
        verify(exactly = 0) { tts.speak(any()) }
        assertTrue(checkNotNull(store.getChain("detached-chain")).turns.single().tts.spoken.isEmpty())
    }
}
