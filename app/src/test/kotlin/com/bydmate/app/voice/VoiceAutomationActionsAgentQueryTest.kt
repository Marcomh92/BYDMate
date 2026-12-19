package com.bydmate.app.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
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

// Robolectric: the refusal reasons come from the app strings, the Russian texts below are the real ones.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceAutomationActionsAgentQueryTest {

    private val strings = AppStrings(ApplicationProvider.getApplicationContext())

    private fun lang(tag: String) = LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage(tag)

    init {
        lang("ru")
    }

    @After fun restoreLanguage() = lang("ru")

    // Factory duplicated from VoiceAutomationActionsSpeakTest — duplication in tests is fine.
    @Suppress("LongParameterList") // test factory: one knob per collaborator the cases tweak
    private fun makeActions(
        ttsEnabled: Boolean = true,
        voiceEnabled: Boolean = true,
        listening: Boolean = false,
        speakOk: Boolean = true,
        ttsEngine: TtsEngine = mockk(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { speak(any()) } returns speakOk
        },
        audioCapture: AudioCapture = mockk(relaxed = true),
        engine: AssistantEngine = mockk(relaxed = true),
    ): Pair<VoiceAutomationActions, TtsEngine> {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns voiceEnabled
        every { gate.ttsEnabled() } returns ttsEnabled
        val controller = mockk<VoiceController>()
        every { controller.listening } returns MutableStateFlow(listening)
        every { controller.sessionActive() } returns listening
        val actions = VoiceAutomationActions(
            ttsEngine = ttsEngine,
            audioCapture = audioCapture,
            gate = gate,
            assistantEngine = dagger.Lazy { engine },
            voiceController = dagger.Lazy { controller },
            settings = mockk<AssistantSettings> { every { voiceLanguage() } returns VoiceLanguage.RU },
            context = mockk<Context>(relaxed = true),
            strings = strings,
        )
        // Never touch the real static overlay in JVM tests.
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }
        return actions to ttsEngine
    }

    /** A detached turn that completed with [reply] (null = no reply text). */
    private fun completed(reply: String?): DetachedTurnResult = DetachedTurnResult.Completed(
        mockk<TurnOutput> {
            every { outcome } returns TurnOutcome.COMPLETED
            every { finalReply } returns reply
            every { failure } returns null
        },
    )

    /** A detached turn that failed with the typed [key]. */
    private fun failed(key: AssistantFailure): DetachedTurnResult = DetachedTurnResult.Completed(
        mockk<TurnOutput> {
            every { outcome } returns TurnOutcome.FAILED
            every { failure } returns key
            every { finalReply } returns null
        },
    )

    @Test fun `answer is spoken and reported as success`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached("сводка погоды") } returns completed("Солнечно")
        val (actions, tts) = makeActions(engine = engine)
        val r = actions.agentQuery("сводка погоды")
        assertTrue(r.success)
        verify(exactly = 1) { tts.speak("Солнечно") }
    }

    // L4: COMPLETED with no reply text (null finalReply) is the blank-reply branch of
    // speakAgentOutput: failure with the speak-failed reason, and nothing is spoken.
    @Test fun `completed turn with null reply fails with speak failed reason and never speaks`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns completed(null)
        val (actions, tts) = makeActions(engine = engine)
        val r = actions.agentQuery("тест")
        assertFalse(r.success)
        assertEquals("озвучка не запустилась", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
    }

    @Test fun `agent disabled maps to failure with reason`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns failed(AssistantFailure.DISABLED)
        val (actions, _) = makeActions(engine = engine)
        val r = actions.agentQuery("тест")
        assertFalse(r.success)
        assertEquals("агент выключен в настройках", r.reason)
    }

    @Test fun `blank prompt - refused without calling the agent`() = runTest {
        val engine = mockk<AssistantEngine>(relaxed = true)
        val (actions, _) = makeActions(engine = engine)
        val r = actions.agentQuery("   ")
        assertFalse(r.success)
        assertEquals("не задан запрос", r.reason)
        coVerify(exactly = 0) { engine.runDetached(any()) }
    }

    @Test fun `busy engine maps to the voice busy reason`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns DetachedTurnResult.Busy
        val (actions, _) = makeActions(engine = engine)
        val r = actions.agentQuery("тест")
        assertFalse(r.success)
        assertEquals("другое голосовое действие ещё выполняется", r.reason)
    }

    @Test fun `cancelled turn maps to the session active reason`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns DetachedTurnResult.Completed(
            mockk<TurnOutput> {
                every { outcome } returns TurnOutcome.CANCELLED
                every { finalReply } returns null
                every { failure } returns null
            },
        )
        val (actions, _) = makeActions(engine = engine)
        val r = actions.agentQuery("тест")
        assertFalse(r.success)
        assertEquals("идёт голосовая сессия, действие пропущено", r.reason)
    }

    @Test fun `agent error message is surfaced as the failure reason`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns failed(AssistantFailure.NO_CONNECTION)
        val (actions, _) = makeActions(engine = engine)
        assertEquals("Нет связи с сервером, скажи простую команду", actions.agentQuery("тест").reason)
    }

    @Test fun `cooldown blocks a second query and lets it pass after the window`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns completed("ок")
        val (actions, _) = makeActions(engine = engine)
        var clock = 1_000_000L
        actions.nowMs = { clock }
        assertTrue(actions.agentQuery("раз").success)
        assertFalse(actions.agentQuery("два").success)          // inside cooldown
        clock += VoiceAutomationActions.AGENT_QUERY_COOLDOWN_MS + 1
        assertTrue(actions.agentQuery("три").success)           // window passed
        coVerify(exactly = 2) { engine.runDetached(any()) }
    }

    @Test fun `prompt is trimmed to the length cap`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } returns completed("ок")
        val (actions, _) = makeActions(engine = engine)
        actions.agentQuery("а".repeat(2_000))
        coVerify { engine.runDetached(match { it.length == VoiceAutomationActions.MAX_PROMPT_CHARS }) }
    }

    @Test fun `live voice session drops the query without calling the agent`() = runTest {
        val engine = mockk<AssistantEngine>(relaxed = true)
        val (actions, _) = makeActions(engine = engine, listening = true)
        assertFalse(actions.agentQuery("тест").success)
        coVerify(exactly = 0) { engine.runDetached(any()) }
    }

    // Race condition: session becomes active WHILE the agent query is in flight.
    // The agent returns an answer, but speakGuarded must detect listening=true and drop it
    // WITHOUT calling ttsEngine.speak() or audioCapture.duckMusic().
    @Test fun `answer arrives while live session became active mid-query - speech is dropped`() = runTest {
        val listeningFlow = MutableStateFlow(false)
        val tts = mockk<TtsEngine>(relaxed = true) {
            every { speaking } returns MutableStateFlow(false)
            every { speak(any()) } returns true
        }
        val capture = mockk<AudioCapture>(relaxed = true)
        val engine = mockk<AssistantEngine>()
        // Flip listening=true before returning the answer, simulating a session that started
        // while the LLM call was in flight.
        coEvery { engine.runDetached(any()) } coAnswers {
            listeningFlow.value = true
            completed("Ответ агента")
        }
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.ttsEnabled() } returns true
        val controller = mockk<VoiceController>()
        every { controller.listening } returns listeningFlow
        // sessionActive() must mirror the dynamic listeningFlow state for the race-condition check.
        every { controller.sessionActive() } answers { listeningFlow.value }
        val actions = VoiceAutomationActions(
            ttsEngine = tts,
            audioCapture = capture,
            gate = gate,
            assistantEngine = dagger.Lazy { engine },
            voiceController = dagger.Lazy { controller },
            settings = mockk<AssistantSettings> { every { voiceLanguage() } returns VoiceLanguage.RU },
            context = mockk(relaxed = true),
            strings = strings,
        )
        actions.isOrbShowing = { false }
        actions.canShowOrb = { false }

        val r = actions.agentQuery("тест")
        assertFalse(r.success)
        assertEquals("идёт голосовая сессия, действие пропущено", r.reason)
        verify(exactly = 0) { tts.speak(any()) }
        verify(exactly = 0) { capture.duckMusic() }
    }

    // Timeout: runDetached suspends longer than AGENT_QUERY_TIMEOUT_MS.
    // The returned reason must be the exact timeout string, AND the cooldown must be stamped
    // before the call so a second immediate call is blocked (stamp-before-call invariant).
    @Test fun `timeout returns correct reason and stamps cooldown`() = runTest {
        val engine = mockk<AssistantEngine>()
        coEvery { engine.runDetached(any()) } coAnswers {
            delay(120_000L) // exceeds AGENT_QUERY_TIMEOUT_MS (60 s) under virtual time
            completed("никогда")
        }
        val (actions, _) = makeActions(engine = engine)
        var clock = 1_000_000L
        actions.nowMs = { clock }

        val r1 = actions.agentQuery("раз")
        assertFalse(r1.success)
        assertEquals("агент не ответил вовремя", r1.reason)

        // Cooldown must be stamped: second call at the same clock tick must be dropped.
        val r2 = actions.agentQuery("два")
        assertFalse(r2.success)
        assertEquals(
            "запрос агенту не чаще раза в ${VoiceAutomationActions.AGENT_QUERY_COOLDOWN_MS / 1000} секунд",
            r2.reason,
        )
    }

    @Test fun `refusals follow the app language`() = runTest {
        lang("en")
        val disabled = mockk<AssistantEngine>()
        coEvery { disabled.runDetached(any()) } returns failed(AssistantFailure.DISABLED)
        val slow = mockk<AssistantEngine>()
        coEvery { slow.runDetached(any()) } coAnswers {
            delay(120_000L)
            completed("never")
        }
        val (timed, _) = makeActions(engine = slow)
        timed.nowMs = { 1_000_000L }

        val reasons = listOf(
            makeActions().first.agentQuery(" ").reason!!,
            makeActions(engine = disabled).first.agentQuery("x").reason!!,
            timed.agentQuery("x").reason!!,
            timed.agentQuery("x").reason!!,    // inside the cooldown
        )

        assertEquals("the agent did not answer in time", reasons[2])
        assertEquals("the agent can be asked at most once every 30 seconds", reasons[3])
        reasons.forEach { assertFalse(it, it.any { c -> c in 'Ѐ'..'ӿ' }) }
    }
}
