package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.util.appStringsOver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/**
 * Resolver precedence on the continuous path (VoiceController.resolve): an automation phrase
 * equal to the whole utterance first, then the built-in parser, then the agent. A phrase
 * inside a longer utterance never fires.
 */
class VoiceControllerPrecedenceTest {

    private class FakeContinuousAsr : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = true
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    private class Rig(
        val controller: VoiceController,
        val asr: FakeContinuousAsr,
        val dispatcher: ActionDispatcher,
        val engine: AutomationEngine,
        val journal: VoiceJournal,
    ) {
        val dispatched: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** Utterances handed to the v2 assistant through the controller's VoiceSessionPort. */
        val handedOff: MutableList<String> = Collections.synchronizedList(mutableListOf())

        // Cancellation-owned collector scope (L2): close() cancels it at tearDown.
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        fun collectHandedOff() {
            collectorScope.launch {
                controller.utterances.collect { handedOff += it }
            }
        }

        fun close() = collectorScope.cancel()
    }

    private val rigs = mutableListOf<Rig>()

    @After fun tearDown() {
        rigs.forEach { it.close() }
    }

    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    /** A real VoiceAutomationResolver over one enabled rule (id 9, name «Моё») with [automationPhrase]. */
    private fun rig(automationPhrase: String?): Rig {
        val gate = mockk<VoiceGate> {
            every { isEnabled() } returns true
            every { vehicleSnapshot() } returns null
            every { ttsEnabled() } returns false
        }
        val audioCapture = mockk<AudioCapture>(relaxed = true)
        every { audioCapture.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        val rules = listOfNotNull(automationPhrase?.let { voiceRule(it) })
        val resolver = VoiceAutomationResolver(mockk<RuleDao> { coEvery { getEnabled() } returns rules })
        val engine = mockk<AutomationEngine>(relaxed = true)
        coEvery { engine.fireVoiceRule(any(), any()) } returns VoiceFireResult.Fired
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.createConfigurationContext(any()) } returns ctx
        val tts = mockk<TtsEngine>(relaxed = true) { every { speaking } returns MutableStateFlow(false) }
        val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        val asr = FakeContinuousAsr()
        val journal = VoiceJournal()
        val controller = VoiceController(
            audioCapture, dispatcher, mockk(relaxed = true), gate,
            engine, resolver, ctx, tts, journal, asr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(ctx),
        )
        return Rig(controller, asr, dispatcher, engine, journal).also { r ->
            r.collectHandedOff()
            rigs += r
            coEvery { dispatcher.dispatch(any<ActionDef>(), any()) } answers {
                r.dispatched += firstArg<ActionDef>().command
                DispatchResult(true)
            }
        }
    }

    private fun voiceRule(phrase: String) = RuleEntity(
        id = 9L, name = "Моё", enabled = true, triggerLogic = "AND",
        triggers = """[{"param":"Voice","chineseName":"语音","operator":"==","value":"$phrase","displayName":"$phrase","kind":"voice"}]""",
        actions = """[{"command":"","displayName":"x","kind":"app_launch","payload":"{}"}]""",
    )

    /** The journal label the built-in parser alone gives [text]; fails when it does not parse. */
    private fun parserLabel(text: String): String {
        val parsed = NluParser.parse(text)
        assertTrue("parser must understand «$text», got $parsed", parsed is ParseResult.Command)
        return VoiceCommandLabels.of((parsed as ParseResult.Command).commands)
    }

    private fun Rig.say(text: String): VoiceJournalEntry {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitTrue { asr.events.subscriptionCount.value >= 1 }
        asr.events.tryEmit(ContinuousAsrEvent.Utterance(text))
        awaitTrue { journal.entries.value.isNotEmpty() }
        return journal.entries.value.first()
    }

    // --- exact matches outrank the parser ---

    @Test fun `exact automation phrase beats a built-in command phrase`() {
        val r = rig("закрой окна")
        val entry = r.say("закрой окна")

        assertEquals(VoiceJournalEntry.Route.AUTOMATION, entry.route)
        assertEquals("Моё", entry.command)
        coVerify(exactly = 1) { r.engine.fireVoiceRule(9L, any()) }
        assertEquals(emptyList<String>(), r.dispatched.toList())
    }

    @Test fun `automation phrase with fillers around it is exact`() {
        val r = rig("включи режим дом")
        val entry = r.say("эй включи режим дом")

        assertEquals(VoiceJournalEntry.Route.AUTOMATION, entry.route)
        coVerify(exactly = 1) { r.engine.fireVoiceRule(9L, any()) }
    }

    // --- a phrase inside a longer utterance never fires ---

    @Test fun `an automation phrase inside a longer utterance leaves it to the parser`() {
        val text = "открой окно наполовину"
        val expected = parserLabel(text)
        val r = rig("окно")
        val entry = r.say(text)

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(expected, entry.command)
        coVerify(exactly = 0) { r.engine.fireVoiceRule(any(), any()) }
    }

    // --- exact means word for word, not the same stems ---

    @Test fun `another inflection of an automation phrase is not exact and the parser keeps the phrase`() {
        val text = "открой окно"
        val expected = parserLabel(text)
        val r = rig("открой окна")
        val entry = r.say(text)

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(expected, entry.command)
        coVerify(exactly = 0) { r.engine.fireVoiceRule(any(), any()) }
    }

    // --- anything else goes to the agent and no phrase inside it acts ---

    /**
     * [text] was handed to the v2 assistant with [reason] and nothing acted on it locally.
     * (v1 journaled REFUSED when its orchestrator was disabled; v2 always hands off and the
     * engine's own gates decide downstream.)
     */
    private fun Rig.assertHandedToAgent(text: String, reason: String) {
        val entry = say(text)
        awaitTrue { handedOff.toList() == listOf(text) }
        assertEquals(text, VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(text, VoiceJournalEntry.Outcome.OK, entry.outcome)
        assertEquals(text, reason, entry.refusal)
        assertEquals(text, emptyList<String>(), dispatched.toList())
        coVerify(exactly = 0) { engine.fireVoiceRule(any(), any()) }
    }

    @Test fun `an automation phrase inside an utterance the parser does not read goes to the agent`() {
        rig("задраить трюм").assertHandedToAgent("ну задраить трюм быстро", VoiceRefusal.UNRECOGNIZED)
        rig("открой окно").assertHandedToAgent("открой окно в салоне на палец", VoiceRefusal.UNRECOGNIZED)
        rig("открой люк").assertHandedToAgent("открой люк позже", VoiceRefusal.UNRECOGNIZED)
    }

    @Test fun `negation around an automation phrase goes to the agent`() {
        rig("задраить трюм").assertHandedToAgent("нельзя задраить трюм", VoiceRefusal.UNRECOGNIZED)
    }

    @Test fun `phrases the dictionary does not hold go to the agent`() {
        rig("открой окно").assertHandedToAgent("открой окно полностью наполовину", VoiceRefusal.UNRECOGNIZED)
    }

    // --- no automation phrase ---

    @Test fun `without automation phrase the parser handles the phrase`() {
        val r = rig(null)
        val entry = r.say("закрой окна")

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(listOf("车窗关闭"), r.dispatched.toList())
    }

    @Test fun `nothing matched goes to the agent with the unrecognized reason`() {
        val r = rig(null)
        val entry = r.say("расскажи анекдот")

        awaitTrue { r.handedOff.toList() == listOf("расскажи анекдот") }
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceRefusal.UNRECOGNIZED, entry.refusal)
        assertEquals(emptyList<String>(), r.dispatched.toList())
    }

    // --- the Stage listening window outranks local resolution only while a question is open ---

    /** Starts a session, runs [before] (e.g. a Stage listening output), then says [text]. */
    private fun Rig.sayWith(text: String, before: () -> Unit): VoiceJournalEntry {
        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        awaitTrue { asr.events.subscriptionCount.value >= 1 }
        before()
        asr.events.tryEmit(ContinuousAsrEvent.Utterance(text))
        awaitTrue { journal.entries.value.isNotEmpty() }
        return journal.entries.value.first()
    }

    @Test fun `a QUESTION listening window sends even a local command phrase to the agent verbatim`() {
        val r = rig(null)
        val entry = r.sayWith("закрой окна") {
            r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 60_000L))
        }

        awaitTrue { r.handedOff.toList() == listOf("закрой окна") }
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceRefusal.AGENT_FOLLOWUP_WINDOW, entry.refusal)
        assertEquals(emptyList<String>(), r.dispatched.toList())
        coVerify(exactly = 0) { r.engine.fireVoiceRule(any(), any()) }
    }

    @Test fun `a CARD listening window sends even a local command phrase to the agent verbatim`() {
        val r = rig(null)
        val entry = r.sayWith("закрой окна") {
            r.controller.applyListening(ListeningOutput.Listen(ListeningMode.CARD, 60_000L))
        }

        awaitTrue { r.handedOff.toList() == listOf("закрой окна") }
        assertEquals(VoiceJournalEntry.Route.AGENT, entry.route)
        assertEquals(VoiceRefusal.AGENT_FOLLOWUP_WINDOW, entry.refusal)
        assertEquals(emptyList<String>(), r.dispatched.toList())
    }

    @Test fun `a FOLLOW_UP listening window keeps the local fast path`() {
        val r = rig(null)
        val entry = r.sayWith("закрой окна") {
            r.controller.applyListening(ListeningOutput.Listen(ListeningMode.FOLLOW_UP, 60_000L))
        }

        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(listOf("车窗关闭"), r.dispatched.toList())
        assertTrue("handed off: ${r.handedOff}", r.handedOff.isEmpty())
    }

    @Test fun `closing the listening window restores local resolution in the next session`() {
        val r = rig(null)
        r.sayWith("закрой окна") {
            r.controller.applyListening(ListeningOutput.Listen(ListeningMode.QUESTION, 60_000L))
        }
        awaitTrue { r.handedOff.toList() == listOf("закрой окна") }

        r.controller.applyListening(ListeningOutput.Close)
        awaitTrue { !r.controller.sessionActive() }

        // A fresh session has no open question: the same phrase parses locally again.
        r.controller.onPttPressed()
        awaitTrue { r.controller.listening.value }
        awaitTrue { r.asr.events.subscriptionCount.value >= 1 }
        r.asr.events.tryEmit(ContinuousAsrEvent.Utterance("закрой окна"))
        awaitTrue { r.journal.entries.value.size >= 2 }

        val entry = r.journal.entries.value.first()
        assertEquals(VoiceJournalEntry.Route.NLU, entry.route)
        assertEquals(listOf("车窗关闭"), r.dispatched.toList())
        assertEquals(listOf("закрой окна"), r.handedOff.toList())
    }
}
