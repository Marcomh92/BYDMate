package com.bydmate.app.assistant.golden

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.calendar.CalendarChangeTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarHarness
import com.bydmate.app.assistant.capabilities.calendar.CalendarTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteHandler
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteStore
import com.bydmate.app.assistant.capabilities.calendar.phoneCalendar
import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.capabilities.reminders.PlaceResolution
import com.bydmate.app.assistant.capabilities.reminders.ReminderPlaceResolver
import com.bydmate.app.assistant.capabilities.reminders.ReminderProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessagesTool
import com.bydmate.app.assistant.capabilities.messages.SendMessageTool
import com.bydmate.app.assistant.capabilities.reminders.ReminderTool
import com.bydmate.app.assistant.capabilities.reminders.ResolvedPlace
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.testkit.fakeDiPars
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderEngine
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAttendeeStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneNumberKind
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneEventsPage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Reusable golden fixture for assistant v3 (plan Section 5, P14-U3A): a full [TurnRunner]
 * session wired with the real v2 tool set plus the real v3 calendar, reminder and `confirm`
 * tools, backed by deterministic fakes and a fake clock fixed to Friday 18 December 2026,
 * 08:41 Europe/Amsterdam (the plan Section 5 default instant). The calendar side reuses the
 * production [CalendarService] over the recording calendar-port fake from the P10 suites; the
 * reminder side runs the real [ReminderService] and [ReminderRepository] over an in-memory DAO,
 * with the phone-calendar gateway stubbed at its seam and recording every create through the
 * same calendar port, so time reminders land as observable phone-calendar items.
 *
 * The persisted capability snapshot is set before the first turn (calendar and reminders on),
 * mirroring a paired phone at session start. Scenarios drive GPS evaluation through
 * [reminderEngine] over [ticksFlow] ticks and [carSignals] edges.
 */
class AssistantV3GoldenFixture(
    configureSettings: (AssistantSettings) -> Unit = {},
) {
    val ports: FakePorts = FakePorts()
    val mono: FakeClock = FakeClock(startMs = 0L)
    val wall: FakeClock = FakeClock(startMs = FRI_T0)
    val prefs = FakeSharedPreferences()
    val screen = FakeScreen()
    val settings: AssistantSettings = AssistantSettings(prefs)

    /** Calendar wiring from the P10 harness, re-pointed at the Friday golden instant. */
    // Shares this fixture's settings instance: CalendarTool's service reads its settings
    // (detail levels) from the harness, so a second instance would silently ignore levels
    // set through [settings] (the D13 busy-projection case).
    val calendarHarness: CalendarHarness = CalendarHarness(settings = settings).apply {
        wallNow = FRI_T0
        syncPhoneClock(FRI_T0)
        mapsKeyPresent = true
        geocodeResult = AddressCandidate(
            formatted = "Zijlweg 120, Haarlem",
            lat = 52.387,
            lon = 4.646,
            precision = AddressPrecision.HOUSE,
        )
        travel.outcome = TravelTimeOutcome.Estimate(TravelTimeEstimate(minutes = 24))
    }
    val calendarPort = calendarHarness.port
    val clockSync = calendarHarness.clockSync

    /** Mutable virtual "now" for the reminder service and engine clocks. */
    var reminderNow: Long = FRI_T0

    /** Whether the phone link is up, as the reminder gateway reports it. */
    var phoneConnected: Boolean = true

    val linkStateFlow = MutableStateFlow<LinkState>(LinkState.Disconnected)
    val reminderDao = FakeReminderDao()
    val reminderRepository = ReminderRepository(reminderDao)
    val ticksFlow = MutableSharedFlow<CarSignalsTick>(extraBufferCapacity = 64)
    var latestLocation: CarLocation? = null

    val carSignals: FakeCarSignals = FakeCarSignals(CarSignals(powered = true, driveReady = true))

    val feed: CarSignalsFeed = mockk {
        every { ticks } returns ticksFlow
        every { latestLocation() } answers { this@AssistantV3GoldenFixture.latestLocation }
    }

    /** Every (opKey, draft) the phone-calendar gateway was asked to create, in order. */
    val gatewayCreates = mutableListOf<Pair<String, PhoneEventDraft>>()
    val gatewayDeleted = mutableListOf<Pair<String, String>>()

    val gateway: ReminderCalendarGateway = mockk {
        every { linkState } returns linkStateFlow
        every { phoneZone() } returns ZONE
        every { nowMs() } answers { reminderNow }
        every { isConnected() } answers { phoneConnected }
        coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-1")
        every { draft(any<String>(), any<Long>(), any(), any<String>()) } answers {
            PhoneEventDraft(
                calendarId = arg(3),
                title = firstArg(),
                beginMs = secondArg(),
                endMs = secondArg(),
                tz = ZONE_ID,
                rrule = thirdArg(),
                alertMin = 0,
                availability = PhoneAvailability.FREE,
                kind = PhoneItemKind.REMINDER,
            )
        }
        every { draft(any<ReminderEntity>(), any<String>()) } answers {
            val row = firstArg<ReminderEntity>()
            PhoneEventDraft(
                calendarId = secondArg(),
                title = row.text,
                beginMs = row.atMs ?: 0L,
                endMs = row.atMs ?: 0L,
                tz = ZONE_ID,
                rrule = row.rrule,
                alertMin = 0,
                availability = PhoneAvailability.FREE,
                kind = PhoneItemKind.REMINDER,
            )
        }
        coEvery { create(any(), any()) } coAnswers {
            val opKey = firstArg<String>()
            val draft = secondArg<PhoneEventDraft>()
            gatewayCreates += opKey to draft
            calendarPort.create(opKey, draft)
        }
        coEvery { delete(any(), any()) } answers {
            gatewayDeleted += firstArg<String>() to secondArg()
            LinkResult.Ok(Unit)
        }
        coEvery { event(any()) } answers {
            LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        }
    }

    val placeResolver: ReminderPlaceResolver = mockk {
        coEvery { resolve(any(), any()) } answers {
            val query = firstArg<String>().lowercase()
            if ("work" in query) {
                PlaceResolution.Found(ResolvedPlace(WORK_LAT, WORK_LON, "work"))
            } else {
                PlaceResolution.Found(ResolvedPlace(HOME_LAT, HOME_LON, "home"))
            }
        }
    }

    lateinit var engine: AssistantEngine
    val engineProvider: Provider<AssistantEngine> = Provider { engine }

    val reminderService: ReminderService = ReminderService(
        repository = reminderRepository,
        refs = ReminderRefs(),
        gateway = gateway,
        settings = settings,
        feed = feed,
        signals = carSignals,
        engine = engineProvider,
        clock = { reminderNow },
    )

    val submittedInitiatives = mutableListOf<Initiative>()
    private val pendingInitiativeIds = mutableSetOf<String>()
    val recordingInitiatives: InitiativeEngine = mockk {
        every { submit(any()) } answers {
            val initiative = firstArg<Initiative>()
            submittedInitiatives += initiative
            pendingInitiativeIds += initiative.id
            true
        }
        every { pendingSnapshot() } answers {
            submittedInitiatives.filter { it.id in pendingInitiativeIds }
        }
        // ReminderEngine marks late deliveries (after a late submit, and pending P1s at
        // ignition off); the recording fake accepts the mark without queue semantics.
        every { markLate(any()) } returns true
    }

    private val cardFactory: EntityCardFactory = mockk {
        every { reminderCard(any(), any(), any()) } returns mockk<EntityCard>(relaxed = true)
    }

    /** Every app phrase the production proposal handlers asked the Stage to speak, in order. */
    val announcedAppPhrases = mutableListOf<String>()

    val stage: Stage = mockk(relaxed = true) {
        every { announceAppPhrase(any(), any()) } answers {
            announcedAppPhrases += firstArg<String>()
            // Matches this mock's previous relaxed default; handlers ignore the result.
            false
        }
    }

    val calendarWriteStore = CalendarWriteStore(wallClock = { wall.nowMs() })

    /**
     * P14-U3D phone wiring: the real `MessagesService` over a recording link fake backed by
     * `ports.v3State`, sharing this fixture's settings and wall clock. Its events queue into
     * the real engine below, so the next turn carries them (S48/S52/S78).
     */
    /** Kinds the D-1 off-switch eviction cleared, in order (W-19b D-1 golden). */
    val evictedPhoneKinds = mutableListOf<com.bydmate.app.assistant.core.PhoneContentKind>()

    /** The real D-1 off-switch policy over this fixture's settings, as Hilt wires it. */
    val phoneContentAccess: com.bydmate.app.assistant.core.PhoneContentAccess =
        com.bydmate.app.assistant.core.PhoneContentAccess(
            settings,
            com.bydmate.app.assistant.ports.PhoneContentEvictionPort { kind -> evictedPhoneKinds += kind },
        )

    val messagesHarness: GoldenMessagesHarness = GoldenMessagesHarness(
        settings = settings,
        state = ports.v3State,
        wallClock = { wall.nowMs() },
        engineProvider = engineProvider,
        zone = ZONE,
        phoneContent = phoneContentAccess,
    )

    // `realTools` carries all 33 production tools, including the seven v3 tools over the eval
    // fakes. The fixture supplies six of those seven itself over the golden harness services
    // (P10 calendar harness, real ReminderService, real MessagesService), so every
    // fixture-supplied name is filtered out of `realTools` before appending below: the result
    // stays at exactly 33 unique names, `call_history` keeps its eval wiring over
    // `ports.v3State`, and the custom v3 wiring wins deterministically (no by-name dedupe).
    private val customV3Tools: List<Tool> = listOf(
        CalendarTool(
            calendarHarness.service,
            com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(clockSync),
        ),
        CalendarChangeTool(
            port = calendarPort,
            settings = settings,
            clockSync = clockSync,
            service = calendarHarness.service,
            store = calendarWriteStore,
        ),
        ReminderTool(
            service = reminderService,
            placeResolver = placeResolver,
            gateway = gateway,
            settings = settings,
        ),
        MessagesTool(messages = messagesHarness.service, settings = settings),
        SendMessageTool(
            messages = messagesHarness.service,
            linkMessages = messagesHarness.linkMessages,
            linkContacts = messagesHarness.linkContacts,
            settings = settings,
        ),
        ConfirmTool(
            com.bydmate.app.assistant.fakes.fakeWriteRunner(
                ProposalHandlers(
                setOf(
                    CalendarWriteHandler(
                        port = calendarPort,
                        store = calendarWriteStore,
                        settings = settings,
                        cache = calendarHarness.cache,
                        stage = stage,
                    ),
                    ReminderProposalHandler(
                        service = reminderService,
                        settings = settings,
                        stage = stage,
                    ),
                    MessageProposalHandler(
                        messages = messagesHarness.service,
                        linkMessages = messagesHarness.linkMessages,
                        linkSms = messagesHarness.linkSms,
                        settings = settings,
                        stage = stage,
                        engine = engineProvider,
                    ),
                ),
                ),
                settings = settings,
                stage = stage,
                engine = dagger.Lazy { engine },
                bridge = dagger.Lazy {
                    mockk<com.bydmate.app.assistant.voice.AssistantVoiceBridge>(relaxed = true)
                },
            ),
        ),
    )

    val tools: List<Tool> =
        realTools(ports).filterNot { candidate -> customV3Tools.any { it.name == candidate.name } } +
            customV3Tools

    val llm: ScriptedLlm = ScriptedLlm()

    val assembler: ContextAssembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = AMSTERDAM_TZ),
        screenState = screen,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, AMSTERDAM_TZ),
        unreadThreads = messagesHarness.service,
    )

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = screen,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = AMSTERDAM_TZ),
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
        // Production wiring (AV-22): the frozen session snapshot feeds both System[0]'s
        // capability lines and the registry's offered set. Without this the store resolves
        // the empty no-phone snapshot and System[0] drops the Calendar/Messages/Calls lines
        // even though the registry offers the tools (the EvalHarness pattern).
        resolveCapabilities = { CapabilityAvailability(calendar = true, messages = true, linkCalls = true) },
        onSessionStart = { registry.updateAvailability(it) },
    )

    val registry = TestToolRegistry.build(tools)
    val executor = TestToolRegistry.executor(registry, clock = mono)
    val runner: TurnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = executor,
        settings = settings,
        liveContext = LiveContextProvider.Empty,
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
    )

    init {
        // Applied before any turn runs: the first turn freezes the session system (AV-08).
        // Spoken output on, as for a driver who gets read-outs and questions.
        prefs.edit().putBoolean(com.bydmate.app.data.repository.SettingsRepository.KEY_TTS_ENABLED, true).apply()
        configureSettings(settings)
        engine = AssistantEngine(runner)
        messagesHarness.service.start()
        // Persisted capability snapshot of a paired phone at session start (AV-22).
        registry.updateAvailability(
            CapabilityAvailability(calendar = true, messages = true, linkCalls = true),
        )
    }

    /** Epoch ms of a local time in December 2026 (Europe/Amsterdam). */
    fun at(day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, ZONE).toInstant().toEpochMilli()

    /**
     * A GPS fix [meters] north of the invented home place, stamped as a good REM-05 fix
     * (accuracy 10 m, at [atWallMs]) so place triggers may arm/disarm/fire on it.
     */
    fun locationNorthOfHome(meters: Double, atWallMs: Long = FRI_T0): CarLocation =
        CarLocation(
            latitude = HOME_LAT + meters / METERS_PER_DEGREE_LAT,
            longitude = HOME_LON,
            accuracyMeters = 10f,
            atWallMs = atWallMs,
        )

    /**
     * A feed tick at [location] and virtual instant [atMs], crawling at [speedKmh]. The fix
     * is re-stamped to [atMs] (accuracy 10 m) so its age at the tick is zero (REM-05), even
     * when the tick is well after the golden T0.
     */
    fun tickAt(location: CarLocation, atMs: Long, speedKmh: Int = 10): CarSignalsTick =
        CarSignalsTick(
            data = fakeDiPars(speed = speedKmh),
            measuredAtElapsedMs = 0L,
            receivedAtWallMs = atMs,
            location = location.copy(accuracyMeters = 10f, atWallMs = atMs),
        )

    /** The real reminder engine over this fixture's fakes, recording submitted initiatives. */
    fun reminderEngine(): ReminderEngine = ReminderEngine(
        feed = feed,
        signals = carSignals,
        repository = reminderRepository,
        service = reminderService,
        gateway = gateway,
        initiativeEngine = recordingInitiatives,
        conversationStore = store,
        engine = engineProvider,
        settings = settings,
        cardFactory = cardFactory,
        navStore = NavigationStateStore(),
        clock = { reminderNow },
    )

    /**
     * Marks this turn's staged proposals shown, as the Stage does for a confirmation card,
     * then drains the spoken question (D-5): `markShown` alone leaves the listening window
     * null, so the golden confirm turn is presented by anchoring `onQuestionFinished` at the
     * fixture's monotonic clock, which starts the QUESTION_LISTEN_MS answer window.
     */
    fun markProposalsShown(output: TurnOutput) {
        val conversation = store.current() ?: return
        output.confirmationProposals.forEach { proposal ->
            val shown = conversation.gate.markShown(proposal.action, proposal.target)
            val ref = shown?.ref ?: proposal.ref
            if (ref != null) {
                conversation.gate.registry.onQuestionFinished(ref, mono.nowMs())
            }
        }
    }

    /** History validity (AV-07): tool results follow their calls, in order, with no orphans. */
    fun assertHistoryValid(label: String) {
        val history = store.current()!!.history
        val matched = mutableSetOf<Int>()
        for ((index, message) in history.withIndex()) {
            if (message !is LlmMessage.Assistant || message.toolCalls.isEmpty()) continue
            val following = history.drop(index + 1).take(message.toolCalls.size)
            assertEquals("$label: assistant at $index call count", message.toolCalls.size, following.count { it is LlmMessage.Tool })
            assertEquals(
                "$label: tool results after index $index in call order",
                message.toolCalls.map { it.id },
                following.filterIsInstance<LlmMessage.Tool>().map { it.toolCallId },
            )
            assertTrue(
                "$label: stray tool result after index $index",
                history.getOrNull(index + 1 + message.toolCalls.size) !is LlmMessage.Tool,
            )
            for (offset in message.toolCalls.indices) matched += index + 1 + offset
        }
        history.forEachIndexed { index, message ->
            if (message is LlmMessage.Tool) assertTrue("$label: orphan tool result at $index", index in matched)
        }
    }

    /**
     * Seeds the plan Section 5 Friday agenda on the phone fake: the dentist at 09:30 in
     * Haarlem (self-organized, located, 24-minute drive), Petra's 14:00 team meeting online
     * (invitation, Jan Bakker attending with a phone contact), and the gym at 18:00. Ref
     * allocation is deterministic: e1 dentist, e2 meeting, e3 gym, and Jan's attendee contact
     * registers as c1.
     */
    fun seedTodayAgenda() {
        calendarPort.eventsPage = PhoneEventsPage(
            listOf(
                phoneEvent(
                    eventId = "evt-dentist",
                    title = "Dentist",
                    beginMs = at(18, 9, 30),
                    endMs = at(18, 10, 0),
                    location = "Zijlweg 120, Haarlem",
                ),
                phoneEvent(
                    eventId = "evt-meeting",
                    title = "Team meeting",
                    beginMs = at(18, 14),
                    endMs = at(18, 15),
                    online = true,
                    location = "https://meet.example.invalid/invented",
                    organizer = PhoneOrganizer(name = "Petra Smit", self = false),
                    attendees = listOf(
                        PhoneAttendee(name = "Petra Smit", self = false, status = PhoneAttendeeStatus.ACCEPTED),
                        PhoneAttendee(
                            name = "Jan Bakker",
                            self = false,
                            status = PhoneAttendeeStatus.ACCEPTED,
                            contact = PhoneContact(
                                contactId = "link-jan-bakker",
                                name = "Jan Bakker",
                                numbers = listOf(
                                    PhoneContactNumber(
                                        number = "+31612345678",
                                        kind = PhoneNumberKind.MOBILE,
                                        primary = true,
                                        e164 = "+31612345678",
                                    ),
                                ),
                            ),
                        ),
                    ),
                    attendeeCount = 2,
                ),
                phoneEvent(
                    eventId = "evt-gym",
                    title = "Gym",
                    beginMs = at(18, 18),
                    endMs = at(18, 19),
                    location = "Invented Sports Centre 1",
                ),
            ),
            truncated = false,
        )
        seedCalendars()
    }

    /** The two invented calendars the agenda events belong to (cal-1 Personal, cal-2 Work). */
    private fun seedCalendars() {
        calendarPort.calendarsResult = LinkResult.Ok(
            listOf(
                phoneCalendar(calendarId = "cal-1", name = "Personal"),
                phoneCalendar(
                    calendarId = "cal-2",
                    name = "Work",
                    accountName = "invented-work@example.invalid",
                    accountType = "exchange",
                    primary = false,
                ),
            ),
        )
    }

    companion object {
        const val ZONE_ID: String = "Europe/Amsterdam"
        val ZONE: ZoneId = ZoneId.of(ZONE_ID)
        val AMSTERDAM_TZ: TimeZone = TimeZone.getTimeZone(ZONE_ID)

        /** Friday 2026-12-18 08:41 Europe/Amsterdam, the plan Section 5 default instant. */
        val FRI_T0: Long = ZonedDateTime.of(2026, 12, 18, 8, 41, 0, 0, ZONE).toInstant().toEpochMilli()

        const val HOME_LAT: Double = 52.09
        const val HOME_LON: Double = 5.12
        const val WORK_LAT: Double = 52.15
        const val WORK_LON: Double = 5.20
        const val METERS_PER_DEGREE_LAT: Double = 111_320.0
    }
}
