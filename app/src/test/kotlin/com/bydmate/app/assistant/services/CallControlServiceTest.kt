package com.bydmate.app.assistant.services

import android.content.Context
import android.media.AudioManager
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.voice.CommunicationSpeechMode
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * P12-T1 (plan Section 4.7.4): `CallStatePort` prefers the link push over the fallbacks,
 * link disconnect returns to them, ringing/active drive the call events and holds, the
 * idle probe follows busy state, and `call_control` is sent only while the capability is
 * ready (with answered/declined events on success).
 *
 * The service collectors and `call_control` launches run on `backgroundScope`, so tests
 * advance them with `runCurrent()` (kotlinx-coroutines-test 1.9.0 `advanceUntilIdle()`
 * stops once only background coroutines remain and would never run them).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CallControlServiceTest {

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

    @After
    fun resetGlobals() {
        StripCallSignals.publishCallActive(false)
        CallActivityProbe.active = { false }
    }

    private fun caps(vararg ready: String): LinkCapabilities = LinkCapabilities(
        capabilities = ready.associateWith { LinkCapability(version = 1, state = LinkCapabilityStatus.READY) },
    )

    private fun event(
        state: PhoneCallState,
        name: String? = null,
        number: String? = null,
    ): PhoneCallStateEvent = PhoneCallStateEvent(state = state, tsMs = 0L, name = name, number = number)

    @Test
    fun `link state takes precedence over audio mode and clearing it restores the fallback`() {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)

        port.onCallAudioMode(AudioManager.MODE_RINGTONE)
        assertTrue(port.current().ringing)
        assertTrue("ringing counts as busy for the probes", CallActivityProbe.active())

        port.onLinkState(active = false, ringing = false)
        assertFalse(port.current().ringing)

        port.clearLinkState()
        assertTrue(port.current().ringing)

        port.onCallAudioMode(AudioManager.MODE_IN_CALL)
        assertTrue(port.current().active)
        assertFalse(port.current().ringing)

        port.refresh()
        assertTrue(CallActivityProbe.active())
        port.onCallAudioMode(AudioManager.MODE_NORMAL)
        port.refresh()
        assertFalse(CallActivityProbe.active())
    }

    @Test
    fun `speech in our own communication mode is not a call, a real call mode still is`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val audioManager = context.getSystemService(AudioManager::class.java)
        val port = AndroidCallStatePort(context)
        var isSounding = true
        CommunicationSpeechMode(context, { false }, backgroundScope).sync { isSounding }
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
        CallControlService(
            callState = port,
            linkStates = MutableStateFlow<LinkState>(LinkState.Disconnected),
            phoneCallState = MutableStateFlow(event(PhoneCallState.IDLE)),
            capabilities = MutableStateFlow(LinkCapabilities()),
            control = FakeControlGateway(),
            events = CallEventSink {},
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
            audioModeRingingEnabled = true,
        )
        fun poll() {
            advanceTimeBy(5_000)
            runCurrent()
        }

        poll()
        assertFalse("own mode", port.current().active)

        isSounding = false
        poll()
        audioManager.mode = AudioManager.MODE_IN_CALL
        poll()
        assertTrue("phone call", port.current().active)

        audioManager.mode = AudioManager.MODE_NORMAL
        poll()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        poll()
        assertTrue("another app's call", port.current().active)
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun `ringing then offhook then idle records started and ended events with duration`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)
        val linkStates = MutableStateFlow<LinkState>(
            LinkState.Connected(phoneName = "Phone", capabilities = caps(ContractNames.CAP_CALLS)),
        )
        val phoneState = MutableStateFlow(event(PhoneCallState.IDLE))
        val capabilities = MutableStateFlow(caps(ContractNames.CAP_CALLS, ContractNames.CAP_CALL_CONTROL))
        val gateway = FakeControlGateway()
        val events = mutableListOf<String>()
        var nowMs = 100_000L
        val service = CallControlService(
            callState = port,
            linkStates = linkStates,
            phoneCallState = phoneState,
            capabilities = capabilities,
            control = gateway,
            events = CallEventSink { events += it },
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
            clock = { nowMs },
        )
        runCurrent()

        phoneState.value = event(PhoneCallState.RINGING, name = "Anna de Vries")
        runCurrent()
        assertTrue(port.current().ringing)
        assertTrue(StripCallSignals.isCallActive())
        assertTrue(CallActivityProbe.active())

        phoneState.value = event(PhoneCallState.OFFHOOK)
        runCurrent()
        assertTrue(port.current().active)
        assertEquals(listOf("call with Anna de Vries started"), events)
        assertEquals("Anna de Vries", service.active(nowMs)?.name)

        nowMs += 252_000L
        phoneState.value = event(PhoneCallState.IDLE)
        runCurrent()
        assertEquals(
            listOf("call with Anna de Vries started", "call with Anna de Vries ended after 4:12"),
            events,
        )
        assertFalse(StripCallSignals.isCallActive())
        assertFalse(CallActivityProbe.active())
    }

    @Test
    fun `answer and decline send call control only while ready and record voice events`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)
        val linkStates = MutableStateFlow<LinkState>(
            LinkState.Connected(phoneName = "Phone", capabilities = caps(ContractNames.CAP_CALLS)),
        )
        val phoneState = MutableStateFlow(event(PhoneCallState.IDLE))
        val capabilities = MutableStateFlow(LinkCapabilities())
        val gateway = FakeControlGateway()
        val events = mutableListOf<String>()
        val service = CallControlService(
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
        runCurrent()

        service.answer()
        runCurrent()
        assertTrue(gateway.calls.isEmpty())

        capabilities.value = caps(ContractNames.CAP_CALLS, ContractNames.CAP_CALL_CONTROL)
        phoneState.value = event(PhoneCallState.RINGING, name = "Anna de Vries")
        runCurrent()

        service.answer()
        runCurrent()
        assertEquals(listOf("answer"), gateway.calls)
        assertEquals(listOf("incoming call from Anna de Vries answered"), events)

        phoneState.value = event(PhoneCallState.RINGING, name = "Jan Bakker")
        runCurrent()
        service.decline()
        runCurrent()
        assertEquals(listOf("answer", "decline"), gateway.calls)
        assertEquals("incoming call from Jan Bakker declined by voice", events.last())
    }

    @Test
    fun `M7 call events are PHONE content so they do not block a spoken yes`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)
        val phoneState = MutableStateFlow(event(PhoneCallState.IDLE))
        val origins = mutableListOf<ContentOrigin>()
        CallControlService(
            callState = port,
            linkStates = MutableStateFlow<LinkState>(
                LinkState.Connected(phoneName = "Phone", capabilities = caps(ContractNames.CAP_CALLS)),
            ),
            phoneCallState = phoneState,
            capabilities = MutableStateFlow(caps(ContractNames.CAP_CALLS)),
            control = FakeControlGateway(),
            events = object : CallEventSink {
                // The origin-less form would be recorded as CAR.
                override fun record(text: String) {
                    origins += ContentOrigin.CAR
                }

                override fun record(text: String, origin: ContentOrigin) {
                    origins += origin
                }
            },
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
        )
        runCurrent()

        phoneState.value = event(PhoneCallState.OFFHOOK, name = "Anna de Vries")
        runCurrent()
        phoneState.value = event(PhoneCallState.IDLE)
        runCurrent()

        assertEquals(listOf(ContentOrigin.PHONE, ContentOrigin.PHONE), origins)
    }

    @Test
    fun `link disconnect clears the pushed state so the fallback applies again`() = runTest {
        val context = RuntimeEnvironment.getApplication() as Context
        val port = AndroidCallStatePort(context)
        val linkStates = MutableStateFlow<LinkState>(
            LinkState.Connected(phoneName = "Phone", capabilities = caps(ContractNames.CAP_CALLS)),
        )
        val phoneState = MutableStateFlow(event(PhoneCallState.RINGING, name = "Anna de Vries"))
        val capabilities = MutableStateFlow(caps(ContractNames.CAP_CALLS))
        CallControlService(
            callState = port,
            linkStates = linkStates,
            phoneCallState = phoneState,
            capabilities = capabilities,
            control = FakeControlGateway(),
            events = CallEventSink { },
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
        )
        runCurrent()
        assertTrue(port.current().ringing)

        linkStates.value = LinkState.Disconnected
        runCurrent()
        assertFalse(port.current().ringing)
    }

    @Test
    fun `idle expiry is suspended while a call is active and resumes after it ends`() {
        val fixture = RunnerFixture(tools = listOf(fakeTool("noop_tool")))
        val first = fixture.store.acquire(now = 0L)

        CallActivityProbe.active = { true }
        assertSame(first, fixture.store.acquire(now = 601_000L))

        CallActivityProbe.active = { false }
        assertNotSame(first, fixture.store.acquire(now = 601_000L))
    }
}
