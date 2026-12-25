package com.bydmate.app.assistant.services

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.telecom.TelecomManager
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.fakes.FakeDialerPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AnswerMatcher
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.di.AssistantV3CallsModule
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Take-over second round, voice-calls H-B, M-A and L-D. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CallsSecondRoundTest {

    private val probeActive = CallActivityProbe.active
    private val probeInCall = CallActivityProbe.inCall

    @After
    fun restoreCallProbes() {
        CallActivityProbe.active = probeActive
        CallActivityProbe.inCall = probeInCall
        StripCallSignals.clearForTest()
    }

    /** A real call-state port over a mocked TelecomManager and a manual elapsed clock. */
    private class PortRig {
        var telecomInCall = false
        var elapsedMs = 0L
        val port: AndroidCallStatePort

        init {
            val telecom = mockk<TelecomManager> { every { isInCall } answers { telecomInCall } }
            val context = mockk<Context>(relaxed = true)
            every { context.applicationContext } returns context
            every { context.checkPermission(any(), any<Int>(), any<Int>()) } returns
                PackageManager.PERMISSION_GRANTED
            every { context.getSystemService(TelecomManager::class.java) } returns telecom
            port = AndroidCallStatePort(context, elapsedClock = { elapsedMs })
        }
    }

    // --- H-B ---

    @Test
    fun `H-B a ringing push overrules telecom and audio mode that reported a call first`() {
        val rig = PortRig()
        rig.telecomInCall = true
        rig.port.onCallAudioMode(AudioManager.MODE_IN_CALL)
        assertTrue(rig.port.current().active)

        rig.port.onLinkRinging()

        assertTrue(rig.port.current().ringing)
        assertFalse(rig.port.current().active)
    }

    @Test
    fun `H-B a second ringing call leaves the call the link reports active`() {
        val rig = PortRig()
        rig.port.onLinkState(active = true, ringing = false)

        rig.port.onLinkRinging()

        assertTrue(rig.port.current().active)
        assertFalse(rig.port.current().ringing)
    }

    @Suppress("LongMethod") // one end-to-end scenario over the real service and announcer
    @Test
    fun `H-B a ring that telecom saw first is still announced and can be answered`() = runTest {
        val rig = PortRig()
        rig.telecomInCall = true
        rig.port.refresh()
        val ready = LinkCapability(version = 1, state = LinkCapabilityStatus.READY)
        val gatewayCalls = mutableListOf<String>()
        val control = object : LinkCallControlGateway {
            override suspend fun answer(): LinkResult<Unit> = LinkResult.Ok(Unit).also { gatewayCalls += "answer" }
            override suspend fun decline(): LinkResult<Unit> = LinkResult.Ok(Unit)
            override suspend fun hangup(): LinkResult<Unit> = LinkResult.Ok(Unit)
        }
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.NL)
            setCallsVoiceAnswer(true)
        }
        // The service never sees the push itself: the announcer's collector runs first.
        val service = CallControlService(
            callState = rig.port,
            linkStates = MutableStateFlow<LinkState>(
                LinkState.Connected(phoneName = "Phone", capabilities = LinkCapabilities()),
            ),
            phoneCallState = MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L)),
            capabilities = MutableStateFlow(
                LinkCapabilities(
                    capabilities = mapOf(ContractNames.CAP_CALLS to ready, ContractNames.CAP_CALL_CONTROL to ready),
                ),
            ),
            control = control,
            events = CallEventSink { },
            settings = settings,
            scope = backgroundScope,
            appContext = RuntimeEnvironment.getApplication(),
        )
        val phrases = mutableListOf<String>()
        val stage = mockk<Stage>(relaxed = true)
        val drained = slot<() -> Unit>()
        every { stage.announceAppPhrase(capture(phrases), any(), capture(drained)) } returns true
        val bridge = mockk<AssistantVoiceBridge>(relaxed = true)
        every { bridge.canOpenMicrophone() } returns true
        val ringing = MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L))
        val announcer = IncomingCallAnnouncer(
            settings = settings,
            stage = stage,
            bridge = bridge,
            callControl = service,
            notifier = mockk<Notifier>(relaxed = true),
            dialer = FakeDialerPort(),
            phoneCallState = ringing,
            missedCalls = MutableSharedFlow<PhoneMissedCall>(),
            entities = { null },
            powered = { true },
            events = CallEventSink { },
            beQuiet = BeQuietSink { },
            scope = backgroundScope,
            context = RuntimeEnvironment.getApplication(),
            callStates = rig.port.state,
        )
        runCurrent()

        ringing.value = PhoneCallStateEvent(state = PhoneCallState.RINGING, tsMs = 1L, name = "Anna de Vries")
        runCurrent()

        assertEquals(phrases.toString(), 1, phrases.size)
        assertTrue(phrases.single(), phrases.single().contains("Anna de Vries"))
        drained.captured()
        assertEquals(AnswerIntent.ANSWER, AnswerMatcher().matchRinging(VoiceLanguage.NL, "opnemen"))
        assertTrue(announcer.handle(AnswerIntent.ANSWER))
        runCurrent()
        assertEquals(listOf("answer"), gatewayCalls)
    }

    // --- M-A ---

    @Test
    fun `M-A a missed call over an idled-out conversation gives a strip without ref and a resolvable event`() {
        val harness = P2Harness()
        try {
            val expired = harness.conversation()
            harness.advance((harness.settings.idleMinutes() + 1) * 60_000L)
            val strip = slot<StripSpec>()
            val notifier = mockk<Notifier>(relaxed = true)
            every { notifier.show(capture(strip)) } returns Unit
            val missed = MutableSharedFlow<PhoneMissedCall>(replay = 1)
            IncomingCallAnnouncer(
                settings = harness.settings,
                stage = harness.stage,
                bridge = harness.bridge,
                callControl = mockk<CallControlService>(relaxed = true),
                notifier = notifier,
                dialer = FakeDialerPort(),
                phoneCallState = MutableStateFlow(PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L)),
                missedCalls = missed,
                entities = { null },
                powered = { true },
                events = AssistantV3CallsModule.provideCallEventSink(harness.engine, harness.store),
                beQuiet = BeQuietSink { },
                scope = harness.scope,
                context = RuntimeEnvironment.getApplication(),
            )

            missed.tryEmit(PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1111 2222", name = "Jan Bakker"))
            P2Harness.awaitTrue { strip.isCaptured }

            assertEquals(VisibleStripKind.MISSED_CALL, strip.captured.kind)
            assertNull(strip.captured.ref)
            val conversation = harness.conversation()
            assertTrue(conversation !== expired)
            val event = conversation.drainEvents().single { it.text.startsWith("missed call") }
            val ref = conversation.entityStore.all().single().ref
            assertEquals("missed call from Jan Bakker (${ref.value})", event.text)
        } finally {
            harness.close()
        }
    }

    // --- L-D ---

    @Test
    fun `L-D an audio mode alone stops counting after 15 minutes while the link reports no call`() {
        val rig = PortRig()
        rig.port.onLinkState(active = false, ringing = false)
        rig.port.onCallAudioMode(AudioManager.MODE_IN_COMMUNICATION)

        rig.elapsedMs = 15 * 60 * 1_000L - 1L
        assertTrue(rig.port.current().active)

        rig.elapsedMs += 1L
        assertFalse(rig.port.current().active)
    }
}
