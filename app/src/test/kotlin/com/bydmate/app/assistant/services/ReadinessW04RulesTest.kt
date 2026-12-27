package com.bydmate.app.assistant.services

import android.content.Context
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.calendar.CalendarEventMapper
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.TurnDriverInput
import com.bydmate.app.assistant.core.UpcomingEventsSource
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.p13Place
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.phonelink.LinkBackend
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFirstExchange
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkPushBus
import com.bydmate.app.phonelink.LinkTrace
import com.bydmate.app.phonelink.BackendOutcome
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.MessagesActiveResponse
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * W-04 named cases (plan `assistant-v3-production-readiness`): SET-02 calendar off, SET-03/CLL-14
 * calls off, LNK-7/MSG-06 clock offsets, PRO-17 trip-companion zone supplier, SET-19 hiding a
 * calendar updates `<context next>`, CAL-05 third-party mapping.
 *
 * Logic verified: LinkFirstExchange cache-refresh gating, ContextAssembler `<context next>`
 * gating, CalendarService read/snapshot gating, LeaveTimeMonitor contribution gating,
 * CallControlService blank-name active call with no caller events, IncomingCallAnnouncer
 * silence, LinkContentGate/MessagesService phone-clock pruning and last-off under car-clock
 * offsets, TripCompanion per-call zone supplier, CalendarService visibility rebuild, and
 * CalendarEventMapper third-party classification.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ReadinessW04RulesTest {

    private fun phoneContent(calendar: Boolean = true, messages: Boolean = true, calls: Boolean = true): PhoneContentAccess =
        mockk<PhoneContentAccess> {
            every { allows(PhoneContentKind.CALENDAR) } returns calendar
            every { allows(PhoneContentKind.MESSAGES) } returns messages
            every { allows(PhoneContentKind.CALLS) } returns calls
        }

    // --- SET-02: calendar off ---

    private class RecordingBackend : LinkBackend {
        val calls = mutableListOf<Operation>()

        override suspend fun call(
            capability: String?,
            op: Operation,
            body: JsonValue.Obj,
            write: Boolean,
        ): BackendOutcome {
            calls += op
            return BackendOutcome.Ok(
                when (op) {
                    Operation.SESSION_SETTINGS -> SessionCodecs.encodeSettingsResponse(
                        SessionSettingsResponse(applied = listOf("messages.apps"), ignored = emptyList()),
                    )
                    Operation.MESSAGES_ACTIVE -> MessagesCodecs.encodeActiveResponse(MessagesActiveResponse(emptyList()))
                    else -> JsonValue.Obj(emptyMap())
                },
            )
        }
    }

    @Test
    fun `SET-02 calendar off - first exchange does not refresh the calendar cache`() = runTest {
        val backend = RecordingBackend()
        val settings = mockk<AssistantSettings>(relaxed = true)
        every { settings.messagesApps() } returns setOf("com.whatsapp")
        every { settings.messagesSavedLinks() } returns true
        every { settings.messagesLinkDays() } returns 7
        every { settings.messagesBacklogMin() } returns 15
        val pairingStore = mockk<com.bydmate.app.phonelink.LinkPairingStore>(relaxed = true)
        every { pairingStore.captureSettings() } returns null
        var storedCapture: String? = null
        every { pairingStore.setCaptureSettings(any()) } answers { storedCapture = firstArg() }
        val client = mockk<LinkClient>(relaxed = true)
        every { client.connectedStatus } returns MutableSharedFlow(extraBufferCapacity = 4)
        val calendarCache = mockk<LinkCalendarCache>(relaxed = true)
        var refreshes = 0
        coEvery { calendarCache.refresh() } answers { refreshes++; true }

        val exchange = LinkFirstExchange(
            backend = backend,
            client = client,
            settings = settings,
            pairingStore = pairingStore,
            pushBus = LinkPushBus(backgroundScope),
            calendarCache = calendarCache,
            trace = LinkTrace { 0L },
            scope = backgroundScope,
            phoneContent = phoneContent(calendar = false),
        )

        exchange.run(Lp14Vectors.vectorStatus())

        assertEquals("calendar off must not refresh the cache", 0, refreshes)
        assertEquals(
            listOf(Operation.SESSION_SETTINGS, Operation.MESSAGES_ACTIVE),
            backend.calls,
        )
        assertTrue(storedCapture != null)
    }

    @Test
    fun `SET-02 calendar off - context next carries no title or place, on carries them`() {
        val now = 1_700_000_000_000L
        val store = EntityStore()
        val event = com.bydmate.app.assistant.testkit.p13Event(
            store = store,
            title = "SentinelTitleW04",
            startMs = now + 3_600_000L,
            location = "SentinelPlaceW04 1",
        )
        val upcoming = UpcomingEventsSource { listOf(event) }
        val phoneTime = FakePhoneTimeSource.of({ now }, ZoneId.of("UTC"))

        fun assembler(policy: PhoneContentAccess): ContextAssembler = ContextAssembler(
            settings = AssistantSettings(FakeSharedPreferences()),
            phoneTime = phoneTime,
            upcomingEvents = upcoming,
            phoneContent = policy,
        )

        val off = assembler(phoneContent(calendar = false))
            .turnMessage(TurnDriverInput.Utterance("hi"), nowMs = now)
        assertFalse("off must drop <context next>: $off", off.contains("next="))
        assertFalse(off.contains("SentinelTitleW04"))
        assertFalse(off.contains("SentinelPlaceW04"))

        val on = assembler(phoneContent(calendar = true))
            .turnMessage(TurnDriverInput.Utterance("hi"), nowMs = now)
        assertTrue("control (on) must show the sentinel place: $on", on.contains("SentinelPlaceW04"))
    }

    @Test
    fun `SET-02 calendar off - CalendarService reads and snapshot stay empty and never call the phone`() = runTest {
        val h = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness()
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            phoneContent = phoneContent(calendar = false),
        )
        h.port.eventsPage = com.bydmate.app.phonelink.PhoneEventsPage(
            listOf(phoneEvent(eventId = "evt-sentinel", beginMs = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0 + 3_600_000L, location = "SentinelPlaceW04 1")),
            truncated = false,
        )

        assertFalse("refreshNow must refuse while calendar is off", service.refreshNow())
        val agenda = service.readAgenda(
            com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0,
            com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0 + 86_400_000L,
            null,
            8,
            EntityStore(),
            1L,
        )
        assertEquals(com.bydmate.app.assistant.ports.AgendaOutcome.Events::class, agenda::class)
        assertEquals(0, (agenda as com.bydmate.app.assistant.ports.AgendaOutcome.Events).total)
        assertEquals("no phone read while calendar is off", 0, h.port.eventsCalls)
        assertTrue(service.upcoming(com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0, EntityStore()).isEmpty())
    }

    @Test
    fun `SET-02 calendar off - leave monitor contributes no briefing leave line and never queries upcoming`() = runTest {
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLeave(true)
        }
        val calendarService = mockk<CalendarService>(relaxed = true)
        val monitor = LeaveTimeMonitor(
            settings = settings,
            initiativeEngine = mockk<InitiativeEngine>(relaxed = true),
            feed = mockk(),
            signals = mockk(),
            calendarService = calendarService,
            navStore = NavigationStateStore(),
            conversationStore = mockk(relaxed = true),
            clock = { 1_700_000_000_000L },
            phoneContent = phoneContent(calendar = false),
        )

        val contribution = monitor.contribution(1_700_000_000_000L, EntityStore())

        assertNull("calendar off: no leave line for the briefing", contribution)
        io.mockk.verify(exactly = 0) { calendarService.upcoming(any<Long>(), any()) }
    }

    // --- SET-19: hiding a calendar updates <context next> at once ---

    @Test
    fun `SET-19 hiding a calendar removes its events from upcoming at once`() = runTest {
        val h = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness()
        val service = CalendarService(
            port = h.port,
            cache = h.cache,
            settings = h.settings,
            phoneTime = FakePhoneTimeSource.overLinkClockSync(h.clockSync),
            contentGate = mockk<LinkContentGate>(relaxed = true),
            leaveBy = h.leaveBy,
            scope = backgroundScope,
        )
        service.start()
        h.cacheUpdatedAt.value = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0
        h.cacheCalendars.value = listOf(
            com.bydmate.app.assistant.capabilities.calendar.phoneCalendar(calendarId = "cal-1"),
            com.bydmate.app.assistant.capabilities.calendar.phoneCalendar(calendarId = "cal-2", name = "Other"),
        )
        h.cacheEvents.value = listOf(
            phoneEvent(eventId = "evt-cal1", calendarId = "cal-1", beginMs = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0 + 3_600_000L),
            phoneEvent(eventId = "evt-cal2", calendarId = "cal-2", beginMs = com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0 + 3_600_000L),
        )
        assertTrue(service.refreshNow())
        runCurrent()

        val store = EntityStore()
        assertEquals(
            listOf("evt-cal1", "evt-cal2"),
            service.upcoming(com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0, store).map { it.eventId },
        )

        h.settings.setCalendarVisibleIds(setOf("cal-1"))
        runCurrent()

        assertEquals(
            listOf("evt-cal1"),
            service.upcoming(com.bydmate.app.assistant.capabilities.calendar.CalendarHarness.T0, store).map { it.eventId },
        )
    }

    // --- CAL-05: organizer={self:false}, no names, attendeeCount=1 -> third party ---

    @Test
    fun `CAL-05 organizer self false with no names and one attendee counts as third party`() {
        val store = EntityStore()
        val mapped = CalendarEventMapper.map(
            phone = phoneEvent(
                eventId = "evt-invite",
                beginMs = 1_700_000_000_000L,
                organizer = PhoneOrganizer(name = null, self = false),
                attendees = emptyList(),
                attendeeCount = 1,
                selfStatus = com.bydmate.app.phonelink.PhoneSelfStatus.NONE,
            ),
            calendarName = "Personal",
            store = store,
            turnId = 1L,
        )

        assertTrue("organizer is not the driver: third party", mapped.isThirdParty)
        assertFalse("and not an own event", mapped.isOwnEvent)
        assertFalse(mapped.isOrganizedByDriver)
        assertEquals(1, mapped.attendeeCount)
        assertTrue(mapped.organizerKnown)
        assertNull(mapped.organizerName)
        assertTrue(mapped.attendees.isEmpty())
    }

    @Test
    fun `CAL-05 own event with driver organizer and no other people stays own`() {
        val store = EntityStore()
        val mapped = CalendarEventMapper.map(
            phone = phoneEvent(
                eventId = "evt-own",
                beginMs = 1_700_000_000_000L,
                organizer = PhoneOrganizer(name = null, self = true),
                attendees = emptyList(),
                attendeeCount = 0,
            ),
            calendarName = "Personal",
            store = store,
            turnId = 1L,
        )

        assertTrue(mapped.isOwnEvent)
        assertFalse(mapped.isThirdParty)
    }

    // --- SET-03 / CLL-14: calls off ---

    @Test
    fun `SET-03 calls off - CallControlService knows a call is active but with blank name and no call events`() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val port = com.bydmate.app.assistant.signals.AndroidCallStatePort(context)
        val phoneState = MutableSharedFlowCache()
        val events = mutableListOf<String>()
        var nowMs = 100_000L
        val service = CallControlService(
            callState = port,
            linkStates = kotlinx.coroutines.flow.MutableStateFlow(
                com.bydmate.app.phonelink.LinkState.Connected(
                    phoneName = "Phone",
                    capabilities = com.bydmate.app.phonelink.LinkCapabilities(
                        capabilities = mapOf(
                            com.bydmate.app.phonelink.protocol.ContractNames.CAP_CALLS to
                                com.bydmate.app.phonelink.LinkCapability(version = 1, state = com.bydmate.app.phonelink.LinkCapabilityStatus.READY),
                        ),
                    ),
                ),
            ),
            phoneCallState = phoneState.flow,
            capabilities = kotlinx.coroutines.flow.MutableStateFlow(
                com.bydmate.app.phonelink.LinkCapabilities(
                    capabilities = mapOf(
                        com.bydmate.app.phonelink.protocol.ContractNames.CAP_CALLS to
                            com.bydmate.app.phonelink.LinkCapability(version = 1, state = com.bydmate.app.phonelink.LinkCapabilityStatus.READY),
                        com.bydmate.app.phonelink.protocol.ContractNames.CAP_CALL_CONTROL to
                            com.bydmate.app.phonelink.LinkCapability(version = 1, state = com.bydmate.app.phonelink.LinkCapabilityStatus.READY),
                    ),
                ),
            ),
            control = object : LinkCallControlGateway {
                override suspend fun answer(): LinkResult<Unit> = LinkResult.Ok(Unit)
                override suspend fun decline(): LinkResult<Unit> = LinkResult.Ok(Unit)
                override suspend fun hangup(): LinkResult<Unit> = LinkResult.Ok(Unit)
            },
            events = CallEventSink { events += it },
            settings = AssistantSettings(FakeSharedPreferences()),
            scope = backgroundScope,
            appContext = context,
            clock = { nowMs },
            phoneContent = phoneContent(calls = false),
        )
        runCurrent()

        phoneState.flow.value = com.bydmate.app.phonelink.PhoneCallStateEvent(
            state = com.bydmate.app.phonelink.PhoneCallState.RINGING, tsMs = 0L, name = "Anna Sentinel", number = "+31612345678",
        )
        runCurrent()
        phoneState.flow.value = com.bydmate.app.phonelink.PhoneCallStateEvent(
            state = com.bydmate.app.phonelink.PhoneCallState.OFFHOOK, tsMs = 1L, name = "Anna Sentinel", number = "+31612345678",
        )
        runCurrent()

        assertTrue("knowing a call is active stays allowed", service.isCallActive())
        assertEquals("blank name without caller details", "", service.active(nowMs)?.name)
        assertTrue("no caller-named call events while calls are off: $events", events.none { it.contains("Sentinel") || it.contains("Anna") })
        assertFalse(service.canControl())

        phoneState.flow.value = com.bydmate.app.phonelink.PhoneCallStateEvent(
            state = com.bydmate.app.phonelink.PhoneCallState.IDLE, tsMs = 2L,
        )
        runCurrent()
        assertTrue(events.none { it.contains("Sentinel") || it.contains("Anna") })
        assertNull(service.active(nowMs))
    }

    /** MutableStateFlow holder so the test can push call states by reassigning [value]-style. */
    private class MutableSharedFlowCache {
        val flow = kotlinx.coroutines.flow.MutableStateFlow(
            com.bydmate.app.phonelink.PhoneCallStateEvent(state = com.bydmate.app.phonelink.PhoneCallState.IDLE, tsMs = 0L),
        )
    }

    @Test
    fun `SET-03 calls off - incoming announcement and missed-call strip stay silent`() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setCallsVoiceAnswer(false)
        }
        val phrases = mutableListOf<String>()
        val stage = mockk<Stage>(relaxed = true)
        every { stage.announceAppPhrase(capture(phrases), any()) } returns false
        val bridge = mockk<com.bydmate.app.assistant.voice.AssistantVoiceBridge>(relaxed = true)
        val callControl = mockk<CallControlService>(relaxed = true)
        every { callControl.canControl() } returns false
        every { callControl.isCallActive() } returns false
        val notifier = mockk<Notifier>(relaxed = true)
        var shown = 0
        every { notifier.show(any()) } answers { shown++; Unit }
        val phoneState = kotlinx.coroutines.flow.MutableStateFlow(
            com.bydmate.app.phonelink.PhoneCallStateEvent(state = com.bydmate.app.phonelink.PhoneCallState.IDLE, tsMs = 0L),
        )
        val missed = MutableSharedFlow<com.bydmate.app.phonelink.PhoneMissedCall>(extraBufferCapacity = 4)
        val events = mutableListOf<String>()

        IncomingCallAnnouncer(
            settings = settings,
            stage = stage,
            bridge = bridge,
            callControl = callControl,
            notifier = notifier,
            dialer = com.bydmate.app.assistant.fakes.FakeDialerPort(),
            phoneCallState = phoneState,
            missedCalls = missed,
            entities = { EntityStore() },
            powered = { true },
            events = CallEventSink { events += it },
            beQuiet = BeQuietSink { },
            scope = backgroundScope,
            context = context,
            phoneContent = phoneContent(calls = false),
        )
        runCurrent()

        phoneState.value = com.bydmate.app.phonelink.PhoneCallStateEvent(
            state = com.bydmate.app.phonelink.PhoneCallState.RINGING, tsMs = 0L, name = "Anna Sentinel", number = "+31612345678",
        )
        runCurrent()
        missed.tryEmit(
            com.bydmate.app.phonelink.PhoneMissedCall(tsMs = 0L, number = "+31612345678", name = "Anna Sentinel"),
        )
        runCurrent()

        assertTrue("no announcement while calls are off: $phrases", phrases.none { it.contains("Sentinel") })
        assertEquals("no missed-call strip while calls are off", 0, shown)
        assertTrue(events.none { it.contains("Sentinel") })
    }

    // --- LNK-7 / MSG-06: clock offsets ---

    private class RecordingHolder : com.bydmate.app.phonelink.LinkContentHolder {
        val prunes = mutableListOf<Pair<Long, Long>>()
        override fun clearLinkContent() = Unit
        override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
            prunes += nowWallMs to maxAgeMs
        }
    }

    @Test
    fun `LNK-7 two-hour prune uses the phone-aligned clock at every car-clock offset`() {
        val t0 = 1_700_000_000_000L
        for (offsetMs in listOf(10 * 60_000L, 2 * 3_600_000L, 3 * 3_600_000L, -3 * 3_600_000L)) {
            var carNow = t0
            val clockSync = LinkClockSync(wallClock = { carNow }, logWarn = {})
            clockSync.onPhoneTime(t0 - offsetMs, "UTC")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val gate = LinkContentGate(scope, wallClock = { clockSync.phoneNowMs() })
            val holder = RecordingHolder()
            gate.register(holder)

            gate.prune()

            assertEquals(
                "offset $offsetMs: prune now must be phone time, not car time",
                listOf((t0 - offsetMs) to LinkContentGate.MAX_ITEM_AGE_MS),
                holder.prunes,
            )
            scope.cancel()
        }
    }

    private class MessagesFixture(offsetMs: Long, phoneNow0: Long) {
        var carNow: Long = phoneNow0 + offsetMs
        val clockSync = LinkClockSync(wallClock = { carNow }, logWarn = {})
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val posted = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 8)
        val removed = MutableSharedFlow<com.bydmate.app.phonelink.PhoneMessagesRemoved>(extraBufferCapacity = 8)
        val active = MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 8)
        val settings = AssistantSettings(FakeSharedPreferences()).apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setMessagesKeepMin(60)
        }
        val service: MessagesService

        init {
            clockSync.onPhoneTime(phoneNow0, "UTC")
            val linkMessages = mockk<LinkMessagesSource> {
                every { posted } returns this@MessagesFixture.posted
                every { removed } returns this@MessagesFixture.removed
                every { activeThreads } returns this@MessagesFixture.active
                every { sessionReady } returns MutableSharedFlow<Unit>()
                coEvery { markRead(any()) } returns LinkResult.Ok(Unit)
            }
            service = MessagesService(
                settings = settings,
                linkMessages = linkMessages,
                notifier = mockk<Notifier>(relaxed = true),
                stage = mockk<Stage>(relaxed = true),
                contentGate = LinkContentGate(scope) { clockSync.phoneNowMs() },
                engine = Provider { mockk<AssistantEngine>(relaxed = true) },
                initiatives = Provider { mockk<InitiativeEngine>(relaxed = true) },
                scope = scope,
                phoneTime = FakePhoneTimeSource.overLinkClockSync(clockSync),
            )
            service.start()
        }

        fun threadAt(threadId: String, tsMs: Long, text: String, sender: String = "Anna"): PhoneMessageThread = PhoneMessageThread(
            threadId = threadId,
            app = "com.whatsapp",
            appLabel = "WhatsApp",
            group = false,
            title = "",
            messages = listOf(PhoneMessage(tsMs = tsMs, from = sender, text = text)),
            canReply = true,
            canMarkRead = true,
            sender = PhoneMessageSender(name = sender, number = "+31612345678"),
        )

        fun listedTexts(): List<String> =
            service.list(EntityStore(), 1L).flatMap { thread -> thread.messages.map { it.text } }

        fun close() = scope.cancel()
    }

    @Test
    fun `MSG-06 keep-unread expiry uses the phone clock at offsets plus ten minutes plus two and three hours minus three hours`() {
        val phoneNow0 = 1_700_000_000_000L
        for (offsetMs in listOf(600_000L, 7_200_000L, 10_800_000L, -10_800_000L)) {
            val f = MessagesFixture(offsetMs, phoneNow0)
            try {
                f.posted.tryEmit(f.threadAt("th-offset", phoneNow0, "hello offset"))
                assertEquals(
                    "offset $offsetMs: thread present at ingest",
                    listOf("hello offset"),
                    f.listedTexts(),
                )

                // 30 phone-minutes later: inside the 60-minute keep window on phone time.
                f.carNow += 30 * 60_000L
                assertEquals(
                    "offset $offsetMs: still kept after 30 phone minutes",
                    listOf("hello offset"),
                    f.listedTexts(),
                )

                // 61 phone-minutes after the message: pruned on phone time.
                f.carNow += 31 * 60_000L
                assertEquals(
                    "offset $offsetMs: pruned after 61 phone minutes",
                    emptyList<String>(),
                    f.listedTexts(),
                )
            } finally {
                f.close()
            }
        }
    }

    @Test
    fun `MSG-06 last-off check compares message and last-off on the phone clock when the car clock is three hours ahead`() {
        val phoneNow0 = 1_700_000_000_000L
        val f = MessagesFixture(3 * 3_600_000L, phoneNow0)
        try {
            f.settings.setLastOffAtMs(f.carNow) // the car-clock stamp of the same switch-off (D2)
            f.settings.setLastOffPhoneMs(phoneNow0)
            f.posted.tryEmit(f.threadAt("th-before-off", phoneNow0 - 60_000L, "before off", sender = "BeforeAnna"))
            f.posted.tryEmit(f.threadAt("th-after-off", phoneNow0 + 60_000L, "after off", sender = "AfterAnna"))

            val unreadSenders = f.service.unread(phoneNow0 + 120_000L).map { it.sender }
            assertEquals(
                "only the message after last-off (phone time) is unread",
                listOf("AfterAnna"),
                unreadSenders,
            )
        } finally {
            f.close()
        }
    }

    // --- PRO-17: trip companion zone supplier ---

    private class TripFixture {
        var zone: ZoneId = ZoneId.of("UTC")
        val settings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveClosing(true)
        }
        val engine = P13EngineHarness()
        val feed = P13FeedHandle()
        val navStore = NavigationStateStore()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        var now: Long = P13_T0

        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = engine.signals,
            navStore = navStore,
            weather = FakeWeatherPort(),
            travelTime = P13TravelTimePort(),
            tripRepository = mockk(relaxed = true),
            conversationStore = conversations,
            clock = { now },
            liveTrip = { null },
            zone = { zone },
        )

        init {
            engine.startDrive(P13_T0)
        }

        fun deliveredTexts(): List<String> = engine.deliverer.delivered.map { it.first.text }
    }

    @Test
    fun `PRO-17 trip companion reads the zone supplier per evaluation not once at construction`() = runTest {
        // Zone flips to the phone zone after construction (phone connected late): the closing
        // warning must use Europe/Amsterdam and fire for a 10:00 closing at 09:55 arrival.
        val flipped = TripFixture()
        flipped.zone = ZoneId.of("Europe/Amsterdam")
        val conversation = flipped.conversations.acquire(markActivity = false)
        p13Place(store = conversation.entityStore, name = "Museum", closesAt = "10:00", openNow = true)
        flipped.navStore.set(
            NavigationStateStore.Route(
                providerId = "google-maps",
                destination = "Museum",
                waypoints = emptyList(),
                startedAtMs = P13_T0,
                destinationLat = 52.10,
                destinationLon = 5.13,
            ),
        )
        flipped.companion.onTick(
            p13Tick(nav = com.bydmate.app.assistant.signals.NavSignals(guidanceActive = true, etaSeconds = 3300)),
        )
        flipped.engine.pump()
        assertTrue(
            "zone supplier flipped after construction: closing warning fires: ${flipped.deliveredTexts()}",
            flipped.deliveredTexts().any { it.contains("closes at 10:00") },
        )

        // Control: staying in UTC, a 10:00 UTC closing is an hour after the 08:55 UTC arrival.
        val utc = TripFixture()
        val utcConversation = utc.conversations.acquire(markActivity = false)
        p13Place(store = utcConversation.entityStore, name = "Museum", closesAt = "10:00", openNow = true)
        utc.navStore.set(
            NavigationStateStore.Route(
                providerId = "google-maps",
                destination = "Museum",
                waypoints = emptyList(),
                startedAtMs = P13_T0,
                destinationLat = 52.10,
                destinationLon = 5.13,
            ),
        )
        utc.companion.onTick(
            p13Tick(nav = com.bydmate.app.assistant.signals.NavSignals(guidanceActive = true, etaSeconds = 3300)),
        )
        utc.engine.pump()
        assertTrue("UTC control stays silent: ${utc.deliveredTexts()}", utc.deliveredTexts().isEmpty())
    }
}

/*
 * Logic verified: see class doc.
 * Bugs documented: none found while writing (uncompiled in PARALLEL mode).
 * Fakes updated: none; reuses CalendarHarness, P13 testkit and recording doubles.
 */
