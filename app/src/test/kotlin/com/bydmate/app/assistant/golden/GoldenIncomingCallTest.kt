package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.AssistantBudgets
import android.content.Context
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeDialerPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.services.CallControlService
import com.bydmate.app.assistant.services.CallEventSink
import com.bydmate.app.assistant.services.IncomingCallAnnouncer
import com.bydmate.app.assistant.services.LinkCallControlGateway
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AnswerMatcher
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import java.util.TimeZone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Golden incoming/missed call strip scenarios S56–S57 (plan Section 5): the missed-call strip
 * with its harness Call back tap, and the ringing announcement answered offline through
 * [AnswerMatcher] into a real [CallControlService] (`call_control.answer`), ending in the
 * `call with Anna started` event. Robolectric because the announcer and the Android call-state
 * port take an Android context (the P12 announcer/control suites run the same way); the
 * wiring mirrors those suites at the golden layer. The bridge's closed-question routing
 * (matcher consulted on finals only, handler consumed before any LLM turn) is delegated to
 * `AssistantVoiceBridgeCallAnswerTest`; S57 pins the golden-layer half it feeds — the real
 * matcher, the announcer's handler entry, and the control path.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoldenIncomingCallTest {

    // The strip/call times format with the JVM default zone; pin Europe/Amsterdam (the
    // plan's fixed instant zone) so S56's strip time is deterministic on any host.
    private var defaultTimeZone: TimeZone? = null

    @Before
    fun pinTimeZone() {
        defaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(AssistantV3GoldenFixture.AMSTERDAM_TZ)
    }

    @After
    fun resetGlobals() {
        StripCallSignals.publishCallActive(false)
        CallActivityProbe.active = { false }
        defaultTimeZone?.let { TimeZone.setDefault(it) }
    }

    private class FakeControlGateway : LinkCallControlGateway {
        val calls = mutableListOf<String>()

        override suspend fun answer(): LinkResult<Unit> {
            calls += "answer"
            return LinkResult.Ok(Unit)
        }

        override suspend fun decline(): LinkResult<Unit> {
            calls += "decline"
            return LinkResult.Ok(Unit)
        }

        override suspend fun hangup(): LinkResult<Unit> {
            calls += "hangup"
            return LinkResult.Ok(Unit)
        }
    }

    private class Fixture(
        context: Context,
        scope: kotlinx.coroutines.CoroutineScope,
        callControl: CallControlService,
        val phoneState: MutableStateFlow<PhoneCallStateEvent>,
        val events: MutableList<String>,
    ) {
        val settings = AssistantSettings(FakeSharedPreferences())
        val stage: Stage = mockk(relaxed = true)
        val bridge: AssistantVoiceBridge = mockk(relaxed = true)
        val notifier: Notifier = mockk(relaxed = true)
        val dialer = FakeDialerPort()
        val missed = MutableSharedFlow<PhoneMissedCall>(extraBufferCapacity = 4)
        val entities = EntityStore()
        val phrases = mutableListOf<String>()
        val windows = mutableListOf<com.bydmate.app.assistant.stage.ListeningOutput.Listen>()
        val stripSlot = slot<StripSpec>()
        val dialSlot = slot<com.bydmate.app.assistant.capabilities.DialRequest>()

        val announcer = IncomingCallAnnouncer(
            settings = settings,
            stage = stage,
            bridge = bridge,
            callControl = callControl,
            notifier = notifier,
            dialer = dialer,
            phoneCallState = phoneState,
            missedCalls = missed,
            entities = { entities },
            powered = { true },
            events = CallEventSink { events += it },
            beQuiet = com.bydmate.app.assistant.services.BeQuietSink { },
            scope = scope,
            context = context,
        )

        init {
            // The phrase is queued for speech (true), exercising the announce-then-listen path.
            every { stage.announceAppPhrase(capture(phrases), any()) } returns true
            // Voice-answer ringing uses the 3-arg overload: capture the phrase and drain at
            // once (invoke onDrained) so the answer window opens, as Stage does after speech.
            every { stage.announceAppPhrase(capture(phrases), any(), any()) } answers {
                thirdArg<() -> Unit>().invoke(); true
            }
            every { bridge.openDirectWindow(any(), capture(windows), any()) } just Runs
            every { bridge.closeDirectWindow(any()) } returns true
            // S57's offerAnswer requires a bridge that can really open the microphone.
            every { bridge.canOpenMicrophone() } returns true
            // ...and the voice-answer setting on: its production default is off (O-1), so a
            // fresh fixture would announce without the "Answer?" prompt and open no window.
            settings.setCallsVoiceAnswer(true)
            every { notifier.show(capture(stripSlot)) } just Runs
            every { stage.announceCall(any(), capture(dialSlot)) } just Runs
            settings.setVoiceLanguage(VoiceLanguage.EN)
        }

        fun ringing(name: String? = null, tsMs: Long = 0L) {
            phoneState.value = PhoneCallStateEvent(state = PhoneCallState.RINGING, tsMs = tsMs, name = name)
        }
    }

    @Test
    fun `S56 missed call while driving shows the strip and Call back announces then dials`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val control: CallControlService = mockk(relaxed = true)
        val f = Fixture(
            context,
            backgroundScope,
            control,
            MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L)),
            mutableListOf(),
        )
        runCurrent()

        f.missed.tryEmit(
            PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1234 4821", name = "Anna de Vries"),
        )
        runCurrent()

        val spec = f.stripSlot.captured
        assertEquals(VisibleStripKind.MISSED_CALL, spec.kind)
        assertEquals("Anna de Vries", spec.sender)
        assertNull("the strip outlives the conversation, so it names no ref", spec.ref)
        // tsMs 3_600_000 is 01:00 UTC = 02:00 Europe/Amsterdam (zone pinned in setUp).
        assertEquals("02:00", spec.time)
        assertTrue(spec.canCallBack)
        assertFalse(spec.canPlay)
        assertNotNull(spec.onCallBack)
        assertEquals(listOf("missed call from Anna de Vries (c1)"), f.events)

        spec.onCallBack!!.invoke()
        runCurrent()

        assertEquals(listOf("+31 6 1234 4821"), f.dialer.preflightedNumbers)
        assertEquals("+31 6 1234 4821", f.dialSlot.captured.number)
        assertEquals("Anna de Vries", f.dialSlot.captured.name)
    }

    @Test
    fun `S57 ringing announces Answer, offline answer drives call_control and records the started event`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)
        val phoneState = MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L))
        val events = mutableListOf<String>()
        val linkStates = MutableStateFlow<LinkState>(
            LinkState.Connected(phoneName = "Invented phone", capabilities = caps(ContractNames.CAP_CALLS)),
        )
        val capabilities = MutableStateFlow(caps(ContractNames.CAP_CALLS, ContractNames.CAP_CALL_CONTROL))
        val gateway = FakeControlGateway()
        val control = CallControlService(
            callState = port,
            linkStates = linkStates,
            phoneCallState = phoneState,
            capabilities = capabilities,
            control = gateway,
            events = CallEventSink { events += it },
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
        )
        val f = Fixture(context, backgroundScope, control, phoneState, events)
        runCurrent()

        f.ringing(name = "Anna de Vries")
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling. Answer?"), f.phrases)
        val window = f.windows.single()
        assertEquals(ListeningMode.QUESTION, window.mode)
        assertEquals(AssistantBudgets.answerWindowMs(AssistantBudgets.RING_ANSWER_LISTEN_MS, longWait = true), window.windowMs)
        assertTrue(port.current().ringing)

        // The real matcher: a non-answer utterance matches nothing (bridge fall-through), the
        // closed-vocabulary "answer" matches ANSWER and is consumed by the announcer handler.
        assertNull(AnswerMatcher().match(VoiceLanguage.EN, "what is the weather"))
        val intent = AnswerMatcher().match(VoiceLanguage.EN, "answer")
        assertEquals(AnswerIntent.ANSWER, intent)
        assertTrue(f.announcer.handle(intent!!))
        runCurrent()
        assertEquals(listOf("answer"), gateway.calls)
        assertTrue(
            "the answered event is recorded: $events",
            events.contains("incoming call from Anna de Vries answered"),
        )

        phoneState.value = PhoneCallStateEvent(state = PhoneCallState.OFFHOOK, tsMs = 1_000L)
        runCurrent()
        assertTrue(port.current().active)
        assertTrue(
            "the started event follows the answer: $events",
            events.contains("call with Anna de Vries started"),
        )
        assertEquals("Anna de Vries", control.active(0L)?.name)

        phoneState.value = PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 2_000L)
        runCurrent()
        assertFalse(port.current().active)
    }

    private fun caps(vararg ready: String): LinkCapabilities = LinkCapabilities(
        capabilities = ready.associateWith { LinkCapability(version = 1, state = LinkCapabilityStatus.READY) },
    )
}
