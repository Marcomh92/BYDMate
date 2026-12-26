package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.core.AssistantBudgets
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.media.AudioManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPermissions
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeDialerPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.CallHistoryFilter
import com.bydmate.app.assistant.ports.CallHistoryQueryResult
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.formatCallTime
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.stage.InterruptResult
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkCapabilitiesStore
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneCallLogEntry
import com.bydmate.app.phonelink.PhoneCallLogQuery
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneCallType
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * W-15 named readiness cases (plan `plans/assistant-v3-production-readiness-plan.md`):
 * CLL-01 (announcer half: the window opens only from the drained callback), CLL-03,
 * CLL-04 (announcer half: an active call closes the session and the window), CLL-09,
 * CLL-10, CLL-11, CLL-12, CLL-13, CLL-15, CLL-16, CLL-17, HAR-05/CLL-06 (SDK 29
 * TelecomManager + audio-mode sources), OPN-1 (`pbapCalls` only for a phone) and O-1
 * (`calls_voice_answer` defaults off). The real-bridge halves of CLL-01/CLL-04 and the
 * CLL-07 self-echo cases live in `assistant/voice/CallsReadinessBridgeW15Test.kt`.
 *
 * Logic verified: [IncomingCallAnnouncer] over a mocked Stage/bridge (the drained
 * callback is captured and fired by hand, so ordering is observable), real
 * [CallHistoryService] over recording gateway fakes, real [DialerService] over a
 * mockked platform, real [AndroidCallStatePort] over a mockked TelecomManager, and
 * real [CapabilityAvailabilityResolver] over a statically mocked BluetoothAdapter.
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CallsReadinessW15Test {

    private val probeActive = CallActivityProbe.active
    private val probeInCall = CallActivityProbe.inCall

    /** `AndroidCallStatePort.refresh` rebinds the process-wide probes. */
    @After
    fun restoreCallProbes() {
        CallActivityProbe.active = probeActive
        CallActivityProbe.inCall = probeInCall
        StripCallSignals.clearForTest()
    }

    // ---------- IncomingCallAnnouncer fixture (mirrors IncomingCallAnnouncerTest) ----------

    private class Fixture(
        scope: CoroutineScope,
        contentGate: LinkContentGate? = null,
    ) {
        val context: Context = RuntimeEnvironment.getApplication()
        val settings = AssistantSettings(FakeSharedPreferences())
        val stage: Stage = mockk(relaxed = true)
        val bridge: AssistantVoiceBridge = mockk(relaxed = true)
        val callControl: CallControlService = mockk(relaxed = true)
        val notifier: Notifier = mockk(relaxed = true)
        val dialer = FakeDialerPort()
        val phoneState = MutableStateFlow(
            PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 0L),
        )
        val missed = MutableSharedFlow<PhoneMissedCall>(extraBufferCapacity = 4)
        val entities = EntityStore()
        val callStates = MutableStateFlow(CallState())

        var canControlFlag = false
        var callActiveFlag = false
        var canOpenMicFlag = true

        val events = mutableListOf<String>()
        val missedEvents = mutableListOf<Pair<String, Entity.Contact>>()
        val missedOrigins = mutableListOf<ContentOrigin>()
        val phrases = mutableListOf<String>()
        val windows = mutableListOf<ListeningOutput.Listen>()
        val drainedSlot = slot<() -> Unit>()
        val stripSlot = slot<StripSpec>()
        val answerSlot = slot<(Boolean) -> Unit>()
        val declineSlot = slot<(Boolean) -> Unit>()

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
            events = object : CallEventSink {
                override fun record(text: String) {
                    this@Fixture.events += text
                }

                override fun recordMissedCall(text: String, contact: Entity.Contact) {
                    missedEvents += text to contact
                }

                override fun recordMissedCall(text: String, contact: Entity.Contact, origin: ContentOrigin) {
                    missedEvents += text to contact
                    missedOrigins += origin
                }
            },
            beQuiet = BeQuietSink { },
            scope = scope,
            context = context,
            callStates = callStates,
            contentGate = contentGate,
        )

        init {
            every { stage.interrupt(any()) } returns InterruptResult(interrupted = false, heardText = "")
            every { stage.announceAppPhrase(capture(phrases), any()) } returns true
            every { stage.announceAppPhrase(capture(phrases), any(), capture(drainedSlot)) } returns true
            every { bridge.openDirectWindow(any(), capture(windows), any()) } just Runs
            every { bridge.closeDirectWindow(any()) } returns true
            every { bridge.canOpenMicrophone() } answers { canOpenMicFlag }
            every { notifier.show(capture(stripSlot)) } just Runs
            every { stage.announceCall(any(), any()) } just Runs
            every { callControl.canControl() } answers { canControlFlag }
            every { callControl.isCallActive() } answers { callActiveFlag }
            every { callControl.answer(capture(answerSlot)) } just Runs
            every { callControl.decline(capture(declineSlot)) } just Runs
            every { callControl.hangup() } just Runs
            settings.setVoiceLanguage(VoiceLanguage.EN)
            settings.setCallsVoiceAnswer(true)
        }

        fun ringing(name: String? = "Anna de Vries", number: String? = null, tsMs: Long = 0L) {
            phoneState.value = PhoneCallStateEvent(
                state = PhoneCallState.RINGING,
                tsMs = tsMs,
                name = name,
                number = number,
            )
        }

        // No openWindow() shortcut: the ringing event reaches the announcer through its
        // backgroundScope collector, so a test must runCurrent() after ringing() before the
        // drained callback exists to fire. Inline that sequence at each call site.
    }

    @Test
    fun `CLL-01 answer window opens only after the announcement drained`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()

        f.ringing()
        runCurrent()

        assertEquals(listOf("Anna de Vries is calling. Answer?"), f.phrases)
        assertTrue(
            "no listening window may open while the announcement is still playing",
            f.windows.isEmpty(),
        )

        f.drainedSlot.captured()

        val window = f.windows.single()
        assertEquals(ListeningMode.QUESTION, window.mode)
        assertEquals(AssistantBudgets.answerWindowMs(AssistantBudgets.RING_ANSWER_LISTEN_MS, longWait = true), window.windowMs)
    }

    @Test
    fun `CLL-03 second call during an active call gets no speech window chime or ended event`() = runTest {
        val f = Fixture(backgroundScope)
        f.callActiveFlag = true
        runCurrent()

        f.ringing(name = "Jan Bakker", number = "+31 6 1111 2222")
        runCurrent()

        assertTrue("call waiting must not be announced into the active call", f.phrases.isEmpty())
        assertTrue(f.windows.isEmpty())
        verify(exactly = 0) { f.bridge.interruptForCall() }
        assertTrue("the active call must not be recorded as ended", f.events.isEmpty())

        // A missed-call strip may still follow, but CLL-03 defers it until the active
        // call ends: no surface into a call. The caller event/contact are still recorded.
        f.missed.tryEmit(
            PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1111 2222", name = "Jan Bakker"),
        )
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }
        assertEquals(1, f.missedEvents.size)

        // The active call ends (phone goes IDLE, no call active): the deferred strip shows.
        f.callActiveFlag = false
        f.phoneState.value = PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 9_999L)
        runCurrent()
        assertEquals("Jan Bakker", f.stripSlot.captured.sender)
    }

    @Test
    fun `CLL-04 active call closes the ringing window and every voice session`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()
        f.ringing()
        runCurrent()
        f.drainedSlot.captured()
        runCurrent()
        assertEquals(1, f.windows.size)

        f.callStates.value = CallState(active = true)
        runCurrent()

        verify(exactly = 1) { f.bridge.stopForCall() }
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        assertFalse("answers stop once the call is active", f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 0) { f.callControl.answer(any()) }
    }

    @Test
    fun `CLL-09 answer is offered only when the microphone can really open`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        f.canOpenMicFlag = false
        runCurrent()

        f.ringing()
        runCurrent()

        assertEquals(listOf("Anna de Vries is calling."), f.phrases)
        assertTrue("no answer prompt without an openable microphone", f.windows.isEmpty())
        verify(exactly = 0) { f.bridge.openDirectWindow(any(), any(), any()) }
    }

    @Test
    fun `CLL-10 failed answer while ringing says so briefly and reopens the window`() = runTest {
        val f = Fixture(backgroundScope)
        f.canControlFlag = true
        runCurrent()
        f.ringing()
        runCurrent()
        f.drainedSlot.captured()
        runCurrent()

        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 1) { f.callControl.answer(any()) }

        // The phone rejects the answer while the call still rings.
        f.answerSlot.captured(false)
        runCurrent()

        val catalog = PhraseCatalog()
        val expectedRetry =
            catalog.writeFailed(VoiceLanguage.EN) + " " + catalog.answerPrompt(VoiceLanguage.EN)
        assertEquals(expectedRetry, f.phrases.last())
        assertEquals("the retry phrase must be queued, not yet a window", 1, f.windows.size)

        f.drainedSlot.captured()
        assertEquals(2, f.windows.size)

        // A second try is possible.
        assertTrue(f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 2) { f.callControl.answer(any()) }
    }

    @Test
    fun `CLL-13 missed-call contact is delivered with the event in the same conversation`() = runTest {
        val f = Fixture(backgroundScope)
        runCurrent()

        f.missed.tryEmit(
            PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1234 4821", name = "Anna de Vries"),
        )
        runCurrent()

        val (text, contact) = f.missedEvents.single()
        // M7: an arrival line without message text is PHONE (D-9 phone content, never the
        // CAR default), so it does not taint the turn and block a "yes".
        assertEquals(listOf(ContentOrigin.PHONE), f.missedOrigins)
        assertEquals("missed call from Anna de Vries (${contact.ref.value})", text)
        assertEquals("Anna de Vries", contact.name)
        assertEquals(listOf("+31 6 1234 4821"), contact.numbers.map { it.number })
        // The strip outlives the conversation that owns the ref, so only the event carries it.
        assertEquals(null, f.stripSlot.captured.ref)
        assertTrue(f.events.isEmpty())
    }

    // ---------- D-1 (W-24 re-review): calls switch-off withdraws every call surface ----------

    @Test
    fun `D-1 clearKind CALLS during an in-flight announcement interrupts it and a stale drain opens no window`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 0L }, elapsedClock = { 0L })
        val f = Fixture(backgroundScope, contentGate = gate)
        f.canControlFlag = true
        runCurrent()
        f.ringing()
        runCurrent()
        assertEquals(listOf("Anna de Vries is calling. Answer?"), f.phrases)
        assertTrue("the announcement is still playing: no window yet", f.windows.isEmpty())
        verify(exactly = 0) { f.stage.interrupt(any()) }

        // Calls off while the announcement is in flight (D-1).
        gate.clearKind(PhoneContentKind.CALLS)

        verify(exactly = 1) { f.stage.interrupt(any()) }
        verify(exactly = 1) { f.notifier.hideCallStrips() }
        assertFalse("a withdrawn ring takes no answer", f.announcer.handle(AnswerIntent.ANSWER))
        verify(exactly = 0) { f.callControl.answer(any()) }

        // The late drained callback of the stopped announcement must open nothing.
        f.drainedSlot.captured()
        runCurrent()
        assertTrue("no answer window may open from a stale announcement callback", f.windows.isEmpty())
        verify(exactly = 0) { f.bridge.openDirectWindow(any(), any(), any()) }
    }

    @Test
    fun `D-1 clearKind CALLS with the answer window open closes it and cancels its timer`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 0L }, elapsedClock = { 0L })
        val f = Fixture(backgroundScope, contentGate = gate)
        f.canControlFlag = true
        runCurrent()
        f.ringing()
        runCurrent()
        f.drainedSlot.captured()
        runCurrent()
        assertEquals(1, f.windows.size)

        gate.clearKind(PhoneContentKind.CALLS)

        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        verify(exactly = 1) { f.notifier.hideCallStrips() }
        // The announcement had already drained, so there is no in-flight speech to stop.
        verify(exactly = 0) { f.stage.interrupt(any()) }
        assertFalse(f.announcer.handle(AnswerIntent.ANSWER))

        // The cancelled answer timer must not close (or resurrect) anything later.
        advanceTimeBy(20_001L)
        runCurrent()
        verify(exactly = 1) { f.bridge.closeDirectWindow(any()) }
        assertEquals(1, f.windows.size)
    }

    @Test
    fun `D-1 clearKind CALLS drops a deferred missed strip and hides a shown one`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 0L }, elapsedClock = { 0L })
        val f = Fixture(backgroundScope, contentGate = gate)
        f.callActiveFlag = true
        runCurrent()

        // Deferred behind the active call (CLL-03), then calls off before the call ends.
        f.missed.tryEmit(PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1111 2222", name = "Jan Bakker"))
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }

        gate.clearKind(PhoneContentKind.CALLS)
        verify(exactly = 1) { f.notifier.hideCallStrips() }

        // The active call ends: the deferred strip was withdrawn, it must not resurface.
        f.callActiveFlag = false
        f.phoneState.value = PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 9_999L)
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }

        // A strip already on screen is taken down by the same switch-off.
        f.missed.tryEmit(PhoneMissedCall(tsMs = 3_700_000L, number = "+31 6 1234 4821", name = "Anna de Vries"))
        runCurrent()
        assertEquals("Anna de Vries", f.stripSlot.captured.sender)

        gate.clearKind(PhoneContentKind.CALLS)
        verify(exactly = 2) { f.notifier.hideCallStrips() }
    }

    @Test
    fun `D-1 clearAll after unpair withdraws a deferred missed strip so nothing stale shows`() = runTest {
        val gate = LinkContentGate(backgroundScope, wallClock = { 0L }, elapsedClock = { 0L })
        val f = Fixture(backgroundScope, contentGate = gate)
        f.callActiveFlag = true
        runCurrent()
        f.missed.tryEmit(PhoneMissedCall(tsMs = 3_600_000L, number = "+31 6 1234 4821", name = "Anna de Vries"))
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }

        // Unpair/power-off clears everything (resetLinkContent, not just clearKind).
        gate.clearAll()
        verify(exactly = 1) { f.notifier.hideCallStrips() }

        f.callActiveFlag = false
        f.phoneState.value = PhoneCallStateEvent(state = PhoneCallState.IDLE, tsMs = 9_999L)
        runCurrent()
        verify(exactly = 0) { f.notifier.show(any()) }
    }

    // ---------- CallHistoryService: CLL-11, CLL-15, CLL-16, CLL-17 ----------

    private class FakeLinkGateway(var result: LinkResult<List<PhoneCallLogEntry>>) : LinkCallLogGateway {
        var onQuery: () -> Unit = {}
        val queries = mutableListOf<PhoneCallLogQuery>()

        override suspend fun query(query: PhoneCallLogQuery): LinkResult<List<PhoneCallLogEntry>> {
            queries += query
            onQuery()
            return result
        }
    }

    private class FakePbapSource(var result: PbapCallHistoryRead) : PbapCallHistorySource {
        val reads = mutableListOf<Pair<List<PhoneCallType>, Long>>()

        override suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead {
            reads += types to budgetMs
            return result
        }
    }

    private fun historySettings(linkUseCalls: Boolean = true): AssistantSettings =
        AssistantSettings(FakeSharedPreferences()).apply {
            setLinkUseCalls(linkUseCalls)
        }

    private fun readyCaps(): LinkCapabilities = LinkCapabilities(
        capabilities = mapOf(
            LinkCallsSource.CAPABILITY to LinkCapability(version = 1, state = LinkCapabilityStatus.READY),
        ),
    )

    @Suppress("LongParameterList") // test factory mirroring PhoneCallLogEntry fields
    private fun logEntry(
        id: String,
        type: PhoneCallType,
        tsMs: Long,
        number: String? = null,
        name: String? = null,
        contactId: String? = null,
    ): PhoneCallLogEntry = PhoneCallLogEntry(
        callId = id,
        type = type,
        tsMs = tsMs,
        durationS = 0,
        isNew = true,
        number = number,
        e164 = null,
        name = name,
        contactId = contactId,
    )

    @Test
    fun `CLL-15 missed and outgoing calls to the same person are not merged`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    logEntry("m2", PhoneCallType.MISSED, 3_000L, "+31 6 1111 4821", "Anna", "c-anna"),
                    logEntry("o1", PhoneCallType.OUTGOING, 2_000L, "+31 6 1111 4821", "Anna", "c-anna"),
                    logEntry("m1", PhoneCallType.MISSED, 1_000L, "+31 6 1111 4821", "Anna", "c-anna"),
                ),
            ),
        )
        val service = CallHistoryService(
            historySettings(), { readyCaps() }, link, FakePbapSource(PbapCallHistoryRead.Unavailable),
        )

        val result = service.query(
            CallHistoryFilter.ALL, 10, EntityStore(), turnId = 1L,
        ) as CallHistoryQueryResult.Loaded

        assertEquals(listOf("missed", "outgoing", "missed"), result.entries.map { it.type })
        assertEquals(listOf(1, 1, 1), result.entries.map { it.count })
    }

    @Test
    fun `CLL-15 a call earlier than today carries its day while todays call is clock only`() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val now = LocalDateTime.of(2026, 12, 21, 9, 0).atZone(zone).toInstant().toEpochMilli()
        val todayCall = LocalDateTime.of(2026, 12, 21, 8, 15).atZone(zone).toInstant().toEpochMilli()
        val sundayCall = LocalDateTime.of(2026, 12, 20, 8, 15).atZone(zone).toInstant().toEpochMilli()

        assertEquals("08:15", formatCallTime(todayCall, now, zone))
        assertEquals("Sun 08:15", formatCallTime(sundayCall, now, zone))
    }

    @Test
    fun `CLL-11 call back uses the number that called not an older stored one`() = runTest {
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    logEntry("a1", PhoneCallType.MISSED, 1_000L, "+31 6 1111 1111", "Anna", "c-anna"),
                ),
            ),
        )
        val service = CallHistoryService(
            historySettings(), { readyCaps() }, link, FakePbapSource(PbapCallHistoryRead.Unavailable),
        )
        val entities = EntityStore()
        service.query(CallHistoryFilter.MISSED, 10, entities, turnId = 1L)

        link.result = LinkResult.Ok(
            listOf(
                logEntry("a2", PhoneCallType.MISSED, 2_000L, "+31 6 9999 9999", "Anna", "c-anna"),
            ),
        )
        val second = service.query(
            CallHistoryFilter.MISSED, 10, entities, turnId = 2L,
        ) as CallHistoryQueryResult.Loaded

        val contact = entities.get(second.entries.single().ref) as Entity.Contact
        assertEquals(listOf("+31 6 9999 9999"), contact.numbers.map { it.number })
    }

    @Test
    fun `H2 one call log with a newer mobile and an older home call keeps the mobile`() = runTest {
        val home = logEntry("o1", PhoneCallType.OUTGOING, 1_000L, "+31 20 111 1111", "Anna", "c-anna")
        val link = FakeLinkGateway(
            LinkResult.Ok(
                listOf(
                    logEntry("m1", PhoneCallType.MISSED, 2_000L, "+31 6 9999 9999", "Anna", "c-anna"),
                    home,
                ),
            ),
        )
        val service = CallHistoryService(
            historySettings(), { readyCaps() }, link, FakePbapSource(PbapCallHistoryRead.Unavailable),
        )
        val entities = EntityStore()

        val first = service.query(
            CallHistoryFilter.ALL, 10, entities, turnId = 1L,
        ) as CallHistoryQueryResult.Loaded
        val ref = first.entries.first().ref
        val afterBoth = (entities.get(ref) as Entity.Contact).numbers.map { it.number }

        // A later query that only returns the older call must not overwrite it either.
        link.result = LinkResult.Ok(listOf(home))
        service.query(CallHistoryFilter.OUTGOING, 10, entities, turnId = 2L)
        val afterOlder = (entities.get(ref) as Entity.Contact).numbers.map { it.number }

        assertEquals(listOf("+31 6 9999 9999"), afterBoth)
        assertEquals(listOf("+31 6 9999 9999"), afterOlder)
    }

    @Test
    fun `CLL-16 partly failed Bluetooth list is reported partial`() = runTest {
        val link = FakeLinkGateway(LinkResult.Err(LinkFailure(LinkStatus.PERMISSION_MISSING)))
        val pbap = FakePbapSource(
            PbapCallHistoryRead.Loaded(
                records = listOf(
                    CallHistoryRecord(PhoneCallType.MISSED, 3_000L, "+31 6 4444 2210", name = "Sanne"),
                ),
                asOfMs = 9_000L,
                partial = true,
            ),
        )
        val service = CallHistoryService(historySettings(), { readyCaps() }, link, pbap)

        val result = service.query(
            CallHistoryFilter.MISSED, 10, EntityStore(), turnId = 1L,
        ) as CallHistoryQueryResult.Loaded

        assertTrue("a partly answered PBAP pull must be reported partial", result.partial)
    }

    @Test
    fun `CLL-17 Bluetooth fallback runs within the time left after the failed link attempt`() = runTest {
        var monoMs = 0L
        val link = FakeLinkGateway(LinkResult.Err(LinkFailure(LinkStatus.PERMISSION_MISSING)))
        link.onQuery = { monoMs += 4_000L }
        val pbap = FakePbapSource(PbapCallHistoryRead.Loaded(emptyList(), asOfMs = 42L))
        val service = CallHistoryService(
            historySettings(), { readyCaps() }, link, pbap, monotonicMs = { monoMs },
        )

        service.query(CallHistoryFilter.MISSED, 10, EntityStore(), turnId = 1L, budgetMs = 5_000L)

        assertEquals(
            "the fallback budget is what remains after the link attempt consumed 4 s",
            1_000L,
            pbap.reads.single().second,
        )
    }

    // ---------- CLL-12: DialerService during an active call ----------

    private class RecordingStarter : CallStarter {
        val started = mutableListOf<String>()

        override suspend fun start(number: String): CallOutcome {
            started += number
            return CallOutcome.Started
        }
    }

    @Test
    fun `CLL-12 during an active call preflight and dial open only the dial screen`() = runTest {
        val starter = RecordingStarter()
        val launched = slot<Intent>()
        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                applicationInfo = ApplicationInfo().apply { packageName = "com.android.dialer" }
                packageName = "com.android.dialer"
                name = "com.android.dialer.DialActivity"
            }
        }
        val fakePackageManager = mockk<PackageManager> {
            every { resolveActivity(any<Intent>(), any<Int>()) } returns resolveInfo
        }
        val telecom = mockk<TelecomManager> {
            every { callCapablePhoneAccounts } returns listOf(mockk<PhoneAccountHandle>())
        }
        // Same non-relaxed wiring as DialerServiceDialStringTest's proven fixture: every stub
        // targets this mock directly (a relaxed Context lets the property stubs drift).
        val context = mockk<Context> {
            every { checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_GRANTED
            every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_GRANTED
            every { getSystemService(TelecomManager::class.java) } returns telecom
            every { packageManager } returns fakePackageManager
            every { startActivity(capture(launched)) } just Runs
        }
        val resolver = mockk<CallStarterResolver> { every { resolve() } returns starter }
        val service = DialerService(context, resolver)

        val previousProbe = CallActivityProbe.inCall
        CallActivityProbe.inCall = { true }
        try {
            assertEquals(DialPreflight.DialScreenOnly, service.preflight("+31 6 1234 4821"))
            assertEquals(DialOutcome.DialOpened, service.dial("+31 6 1234 4821"))
        } finally {
            CallActivityProbe.inCall = previousProbe
        }

        assertTrue("no call may be placed into the running call", starter.started.isEmpty())
        assertEquals(Intent.ACTION_DIAL, launched.captured.action)
    }

    // ---------- HAR-05 / CLL-06: both fallback sources on SDK 29 ----------

    @Test
    fun `CLL-06 TelecomManager isInCall and the audio-mode source both report an active call`() {
        var telecomInCall = true
        val telecom = mockk<TelecomManager> { every { isInCall } answers { telecomInCall } }
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.checkPermission(any(), any<Int>(), any<Int>()) } returns
            PackageManager.PERMISSION_GRANTED
        every { context.getSystemService(TelecomManager::class.java) } returns telecom

        val port = AndroidCallStatePort(context)
        assertTrue("TelecomManager.isInCall alone reports the call", port.current().active)

        telecomInCall = false
        port.refresh()
        assertFalse(port.current().active)
        port.onCallAudioMode(AudioManager.MODE_IN_COMMUNICATION)
        assertTrue("the audio-mode source reports the call too", port.current().active)
        port.onCallAudioMode(AudioManager.MODE_RINGTONE)
        assertTrue(port.current().ringing)
        assertFalse(port.current().active)

        // The link push decides ringing; for an active call it may only add evidence.
        port.onLinkState(active = false, ringing = false)
        assertFalse(port.current().ringing)
        port.onLinkState(active = true)
        assertTrue(port.current().active)
    }

    /** A call-state port over a mocked TelecomManager and a manual elapsed clock. */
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

    @Test
    fun `M3 a call the phone app does not report is still seen with the link connected`() {
        val rig = PortRig()
        rig.port.onLinkState(active = false, ringing = false)

        rig.telecomInCall = true

        assertTrue(rig.port.current().active)
    }

    @Test
    fun `L5 a ringing phone without the link is not an active call until it is answered`() {
        val rig = PortRig()
        rig.telecomInCall = true
        rig.port.onCallAudioMode(AudioManager.MODE_RINGTONE)

        assertTrue(rig.port.current().ringing)
        assertFalse("TelecomManager counts ringing too", rig.port.current().active)

        rig.port.onCallAudioMode(AudioManager.MODE_IN_CALL)
        assertTrue(rig.port.current().active)
    }

    @Test
    fun `M3 a left behind audio mode is ignored after the link saw the call end`() {
        val rig = PortRig()
        rig.port.onLinkState(active = true, ringing = false)
        rig.port.onCallAudioMode(AudioManager.MODE_IN_CALL)

        rig.port.onLinkState(active = false)

        assertFalse(rig.port.current().active)
    }

    @Test
    fun `M3 an audio mode without other evidence stops counting after two hours until it leaves the call`() {
        val rig = PortRig()
        rig.port.onCallAudioMode(AudioManager.MODE_IN_COMMUNICATION)
        rig.elapsedMs = 2 * 60 * 60 * 1_000L - 1L
        assertTrue(rig.port.current().active)

        rig.elapsedMs += 1L
        assertFalse(rig.port.current().active)

        rig.port.onCallAudioMode(AudioManager.MODE_NORMAL)
        rig.port.onCallAudioMode(AudioManager.MODE_IN_COMMUNICATION)
        assertTrue("the next call counts again", rig.port.current().active)
    }

    // ---------- OPN-1: pbapCalls needs a phone, not any bonded device ----------

    @Test
    fun `OPN-1 pbapCalls availability is true only for a bonded phone`() {
        val capabilities = mockk<LinkCapabilitiesStore> {
            every { load() } returns LinkCapabilities(capabilities = emptyMap())
        }
        val pairing = mockk<LinkPairingStore> { every { isPaired() } returns false }
        val access = mockk<PhoneContentAccess>()
        every { access.permissions } returns MutableStateFlow(PhoneContentPermissions())
        val resolver = CapabilityAvailabilityResolver(capabilities, pairing, access)

        fun bondedWith(majorClass: Int): BluetoothAdapter {
            val bluetoothClass = mockk<BluetoothClass>()
            every { bluetoothClass.majorDeviceClass } returns majorClass
            every { bluetoothClass.deviceClass } returns majorClass
            val device = mockk<BluetoothDevice>()
            every { device.bluetoothClass } returns bluetoothClass
            val adapter = mockk<BluetoothAdapter>()
            every { adapter.bondedDevices } returns setOf(device)
            return adapter
        }

        mockkStatic(BluetoothAdapter::class)
        try {
            every { BluetoothAdapter.getDefaultAdapter() } returns
                bondedWith(BluetoothClass.Device.Major.PHONE)
            assertTrue("a bonded phone enables the PBAP fallback", resolver.snapshot().pbapCalls)

            every { BluetoothAdapter.getDefaultAdapter() } returns
                bondedWith(BluetoothClass.Device.Major.AUDIO_VIDEO)
            assertFalse("a bonded audio device must not enable pbapCalls", resolver.snapshot().pbapCalls)
        } finally {
            unmockkStatic(BluetoothAdapter::class)
        }
    }

    // ---------- O-1: voice answer defaults off ----------

    @Test
    fun `O-1 calls_voice_answer defaults off and a stored choice is respected`() {
        assertFalse(AssistantSettings.DEFAULT_CALLS_VOICE_ANSWER)

        val settings = AssistantSettings(FakeSharedPreferences())
        assertFalse("fresh installs must not offer voice answering before G5", settings.callsVoiceAnswer())

        settings.setCallsVoiceAnswer(true)
        assertTrue(settings.callsVoiceAnswer())

        val stored = AssistantSettings(FakeSharedPreferences().seed("assistant_calls_voice_answer", true))
        assertTrue("a stored on choice is respected", stored.callsVoiceAnswer())
    }
}
