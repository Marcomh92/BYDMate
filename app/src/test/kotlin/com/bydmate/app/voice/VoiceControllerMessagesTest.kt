package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.AgentResult
import com.bydmate.app.agent.AssistantMessage
import com.bydmate.app.agent.AssistantMessageKind
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/**
 * U4: [VoiceController] message-list collection from [AgentOrchestrator.ask] onMessage.
 * Adversary angles: id-indexed rows with gap fill, endMessage only on complete, TTS-off display,
 * single-answer fallback, joined text for dwell/close, hard-stop gating of all callbacks.
 */
class VoiceControllerMessagesTest {

    private fun quietTtsEngine(): TtsEngine = mockk(relaxed = true) {
        every { speaking } returns MutableStateFlow(false)
    }

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        if (!condition()) fail("condition not met within ${timeoutMs}ms")
    }

    private fun awaitRouted(controller: VoiceController, journal: VoiceJournal) =
        awaitTrue { journal.entries.value.isNotEmpty() && controller.routingJobForTest() == null }

    private fun awaitSubscribed(events: MutableSharedFlow<*>) =
        awaitTrue { events.subscriptionCount.value >= 1 }

    private fun makeController(
        agentOrchestrator: AgentOrchestrator,
        ttsEnabled: Boolean = false,
        ttsEngine: TtsEngine = quietTtsEngine(),
        closeAfterCommand: Boolean = false,
    ): Triple<VoiceController, FakeContinuousAsr, VoiceJournal> {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled
        every { gate.closeAfterCommand() } returns closeAfterCommand
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        val earcon = mockk<VoiceEarcon>(relaxed = true)
        val automationEngine = mockk<com.bydmate.app.data.automation.AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null
        coEvery { agentOrchestrator.expectsFollowUp() } returns false
        every { agentOrchestrator.markTriggered() } returns Unit
        every { agentOrchestrator.clearTrigger() } returns Unit
        val fakeAsr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = VoiceController(
            audioCapture, mockk(relaxed = true), earcon, gate,
            automationEngine, automationResolver, agentOrchestrator, mockk<Context>(relaxed = true), ttsEngine, journal, fakeAsr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(mockk<Context>(relaxed = true)),
        )
        return Triple(controller, fakeAsr, journal)
    }

    @Test fun `incomplete snapshots update rows without endMessage, complete closes the message`() {
        val agent = mockk<AgentOrchestrator>()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        val tts = quietTtsEngine()
        every { tts.startQueue() } returns queue
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "Первое.", false))
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "Первое. Второе.", false))
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, "Первое. Второе.", true))
            AgentResult.Answer("Первое. Второе.", emptyList())
        }
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = true, ttsEngine = tts)
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { answers.add(it) }
        controller.clearDialogHook = {}

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)

        assertEquals(
            listOf(listOf("Первое."), listOf("Первое. Второе."), listOf("Первое. Второе.")),
            shown.toList(),
        )
        verify(exactly = 1) { queue.endMessage() }
        assertTrue("fallback must not fire when messages arrived", answers.isEmpty())
    }

    @Test fun `message rows are id-indexed and blanks filtered`() {
        val agent = mockk<AgentOrchestrator>()
        val tts = quietTtsEngine()
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(2, AssistantMessageKind.FINAL, "Третье.", true))
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, "Первое.", true))
            AgentResult.Answer("Первое. Третье.", emptyList())
        }
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = false, ttsEngine = tts)
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        controller.clearDialogHook = {}
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        // Id-indexed rows: id 0 lands first even though it arrived second (an append
        // would show "Третье." before "Первое.").
        assertEquals(listOf(listOf("Третье."), listOf("Первое.", "Третье.")), shown.toList())
    }

    @Test fun `TTS off still shows messages and never starts a queue`() {
        val agent = mockk<AgentOrchestrator>()
        val tts = quietTtsEngine()
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, "Ответ.", true))
            AgentResult.Answer("Ответ.", emptyList())
        }
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = false, ttsEngine = tts)
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        controller.clearDialogHook = {}
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertEquals(listOf(listOf("Ответ.")), shown.toList())
        verify(exactly = 0) { tts.startQueue() }
    }

    @Test fun `no messages falls back to single showAnswerHook`() {
        val agent = mockk<AgentOrchestrator>()
        val tts = quietTtsEngine()
        coEvery { agent.ask(any(), any(), any(), any()) } returns AgentResult.Answer("Ответ.")
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = false, ttsEngine = tts)
        val answers = Collections.synchronizedList(mutableListOf<String>())
        controller.showAnswerHook = { answers.add(it) }
        controller.clearDialogHook = {}
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitRouted(controller, journal)
        assertEquals(listOf("Ответ."), answers.toList())
    }

    @Suppress("UNCHECKED_CAST") // callback args are captured by position (args[2]/args[3]).
    @Test fun `hard stop gates late onMessage and its endMessage`() {
        val agent = mockk<AgentOrchestrator>()
        val queue = mockk<TtsEngine.SpeechQueue>(relaxed = true)
        val tts = quietTtsEngine()
        every { tts.startQueue() } returns queue
        val askStarted = java.util.concurrent.CountDownLatch(1)
        val releaseAsk = CompletableDeferred<Unit>()
        val lateCallbacksFired = CompletableDeferred<Unit>()
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            askStarted.countDown()
            // Survive the hard stop's cancellation like a real in-flight backend call, so
            // the late callbacks below land after the stop and the gate must drop them.
            withContext(NonCancellable) { releaseAsk.await() }
            (invocation.args[2] as ((AssistantMessage) -> Unit)?)?.invoke(
                AssistantMessage(0, AssistantMessageKind.FINAL, "поздний ответ", true))
            (invocation.args[3] as ((String) -> Unit)?)?.invoke("поздний ответ")
            lateCallbacksFired.complete(Unit)
            throw CancellationException("ask cancelled")
        }
        coEvery { agent.noteAction(any()) } returns Unit
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = true, ttsEngine = tts)
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        controller.showAnswerHook = {}
        controller.clearDialogHook = {}
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("расскажи"))
        awaitTrue { askStarted.count == 0L }
        controller.onPttPressed()
        awaitTrue { !controller.listening.value && controller.routingJobForTest() == null }
        releaseAsk.complete(Unit)
        awaitTrue(5_000L) { lateCallbacksFired.isCompleted }
        assertTrue(shown.isEmpty())
        verify(exactly = 0) { queue.endMessage() }
    }

    @Test fun `dialog clear waits for the joined shown text, not the short fallback dwell`() {
        val agent = mockk<AgentOrchestrator>()
        val tts = quietTtsEngine()
        // ~156 chars each: the joined rows read for ~19 s, while the short result text
        // below would clear after its ~50 ms fallback dwell.
        val first = "Агент отвечает подробно и неторопливо. ".repeat(4)
        val second = "Вторая часть ответа тоже длинная. ".repeat(4)
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, first, true))
            onMessage?.invoke(AssistantMessage(1, AssistantMessageKind.FINAL, second, true))
            AgentResult.Answer("Ответ.", emptyList())
        }
        val (controller, fakeAsr, journal) = makeController(agent, ttsEnabled = false, ttsEngine = tts)
        controller.dialogClearDelayMs = 50L
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        val cleared = Collections.synchronizedList(mutableListOf<Unit>())
        controller.clearDialogHook = { cleared.add(Unit) }
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        awaitTrue { shown.size == 2 }
        // The 50 ms fallback dwell would have cleared by now; the joined-text dwell must not have.
        Thread.sleep(600)
        assertTrue(cleared.isEmpty())
        assertEquals(listOf(listOf(first), listOf(first, second)), shown.toList())
        verify(exactly = 0) { tts.startQueue() }
    }

    @Test fun `close-after-command uses the joined shown text for the reading dwell`() {
        val agent = mockk<AgentOrchestrator>()
        val tts = quietTtsEngine()
        // ~650 chars: the capped 30 s fallback dwell if the long result text were used.
        // The session must close after the ~180 ms dwell of the short joined messages.
        val longAnswer = "Маршрут проходит через центр, дальше по набережной. ".repeat(12)
        coEvery { agent.ask(any(), any(), any(), any()) } coAnswers {
            val onMessage = thirdArg<((AssistantMessage) -> Unit)?>()
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.INTERMEDIATE, "OK.", false))
            onMessage?.invoke(AssistantMessage(0, AssistantMessageKind.FINAL, "OK.", true))
            AgentResult.Answer(longAnswer, emptyList())
        }
        val (controller, fakeAsr, journal) = makeController(
            agent, ttsEnabled = false, ttsEngine = tts, closeAfterCommand = true,
        )
        controller.dialogClearDelayMs = 50L
        val shown = Collections.synchronizedList(mutableListOf<List<String>>())
        controller.showMessagesHook = { msgs -> shown.add(msgs.toList()) }
        controller.showAnswerHook = {}
        controller.clearDialogHook = {}
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitSubscribed(fakeAsr.events)
        fakeAsr.events.tryEmit(ContinuousAsrEvent.Utterance("навигатор"))
        // Joined "OK." reads in ~180 ms; a 30 s fallback dwell would time out this await.
        awaitTrue { !controller.listening.value }
        assertEquals(listOf(listOf("OK."), listOf("OK.")), shown.toList())
    }
}
