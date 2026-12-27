@file:Suppress("TooManyFunctions") // shared fake ports plus the neutral v3 fake wiring (moved out of eval)
package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.capabilities.automations.AutomationsTool
import com.bydmate.app.assistant.capabilities.automations.CreateAutomationTool
import com.bydmate.app.assistant.capabilities.cardata.CarDataTool
import com.bydmate.app.assistant.capabilities.cardata.LogChargeTool
import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.help.AppHelpTool
import com.bydmate.app.assistant.capabilities.media.MediaTool
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.capabilities.navigation.RouteStatusTool
import com.bydmate.app.assistant.capabilities.navigation.TravelTimeTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.capabilities.places.FindChargersTool
import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.capabilities.session.EndConversationTool
import com.bydmate.app.assistant.capabilities.system.SystemControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleControlTool
import com.bydmate.app.assistant.capabilities.vehicle.VehicleStatusTool
import com.bydmate.app.assistant.capabilities.weather.GetWeatherTool
import com.bydmate.app.assistant.capabilities.web.WebSearchTool
import com.bydmate.app.assistant.cards.CardAvailability
import com.bydmate.app.assistant.cards.CloseCardTool
import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.EntityDetailUpgrader
import com.bydmate.app.assistant.cards.ShowCardTool
import com.bydmate.app.assistant.cards.ShowInfoTool
import com.bydmate.app.assistant.cards.ShowListTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.memory.ForgetTool
import com.bydmate.app.assistant.memory.RememberTool
import com.bydmate.app.assistant.memory.SetPlaceTool
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolValidator
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.ValidationResult
import com.bydmate.app.assistant.ports.AppHelpPort
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.ChargerPort
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MediaPort
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WebSearchPort
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.calendar.CalendarChangeTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarLeaveByResolver
import com.bydmate.app.assistant.capabilities.calendar.CalendarTool
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteHandler
import com.bydmate.app.assistant.capabilities.calendar.CalendarWriteStore
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.messages.MessagesTool
import com.bydmate.app.assistant.capabilities.messages.SendMessageTool
import com.bydmate.app.assistant.capabilities.phone.CallHistoryTool
import com.bydmate.app.assistant.capabilities.reminders.PlaceResolution
import com.bydmate.app.assistant.capabilities.reminders.ReminderPlaceResolver
import com.bydmate.app.assistant.capabilities.reminders.ReminderProposalHandler
import com.bydmate.app.assistant.capabilities.reminders.ReminderTool
import com.bydmate.app.assistant.capabilities.reminders.ResolvedPlace
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.WriteRunner
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.services.CallHistoryService
import com.bydmate.app.assistant.services.LinkCallLogGateway
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.services.PbapCallHistoryRead
import com.bydmate.app.assistant.services.PbapCallHistorySource
import com.bydmate.app.assistant.services.ReminderService
import com.bydmate.app.assistant.ports.ReplyTarget
import com.bydmate.app.assistant.ports.ThreadMessageLine
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.FakeReminderDao
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderRefs
import com.bydmate.app.data.reminders.ReminderRepository
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkCapability
import com.bydmate.app.phonelink.LinkCapabilityStatus
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAttendeeStatus
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneCallLogEntry
import com.bydmate.app.phonelink.PhoneCallLogQuery
import com.bydmate.app.phonelink.PhoneCallType
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneNumberKind
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.phonelink.PhoneSendStatus
import com.bydmate.app.phonelink.PhoneWriteScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Every fake domain port in one bundle, so a test wires one object and mutates knobs. */
class FakePorts {
    val places = FakePlaceSearchPort()
    val chargers = FakeChargerPort()
    val contacts = FakeContactsPort()
    val dialer = FakeDialerPort()
    val routeLauncher = FakeRouteLauncherPort()
    val navigatorApps = FakeNavigatorAppsPort()
    val routeStatus = FakeRouteStatusPort()
    val travelTime = FakeTravelTimePort()
    val location = FakeLocationPort()
    val weather = FakeWeatherPort()
    val vehicle = FakeVehiclePort()
    val carData = FakeCarDataPort()
    val media = FakeMediaPort()
    val system = FakeSystemPort()
    val webSearch = FakeWebSearchPort()
    val automations = FakeAutomationPort()
    val appHelp = FakeAppHelpPort()
    val memory = FakeMemoryPort()
    val savedPlaces = FakeSavedPlacesPort()

    /** P14-U3B: state behind the seven v3 tools of [realTools] (messages, calls, reminders). */
    val v3State = EvalV3State()

    /** The fake phone calendar behind the v3 `calendar`/`calendar_change` tools. */
    val calendarPort = EvalCalendarPort(v3State)

    /** Seeds the memory with the horse-ready home slot (unset by default for home_not_set tests). */
    fun seedHome() {
        memory.seedSlot(Section5Fixtures.homeSlot)
    }

    fun seedWork() {
        memory.seedSlot(Section5Fixtures.workSlot)
    }
}

/**
 * The port interfaces behind the 26 v2 tools, so [fakeCoreTools] can build the shared v2 tool
 * list over either the shared [FakePorts] fakes or the eval kit's `EvalPorts` fakes (M9 dedupe:
 * one tool list, not two hand-mirrored copies).
 */
@Suppress("LongParameterList") // one field per tool-facing port interface
class FakeToolPorts(
    val places: PlaceSearchPort,
    val chargers: ChargerPort,
    val contacts: ContactsPort,
    val dialer: DialerPort,
    val routeLauncher: RouteLauncherPort,
    val memory: MemoryPort,
    val savedPlaces: SavedPlacesPort,
    val location: LocationPort,
    val routeStatus: RouteStatusPort,
    val travelTime: TravelTimePort,
    val weather: WeatherPort,
    val vehicle: VehiclePort,
    val carData: CarDataPort,
    val media: MediaPort,
    val system: SystemPort,
    val webSearch: WebSearchPort,
    val automations: AutomationPort,
    val appHelp: AppHelpPort,
)

/** The 26 v2 tools over [ports], sharing the one [settings] instance across every tool. */
@Suppress("LongParameterList") // builder: ports bundle plus settings/card wiring are all load-bearing
fun fakeCoreTools(
    ports: FakeToolPorts,
    settings: AssistantSettings,
    factory: EntityCardFactory,
    upgrader: EntityDetailUpgrader,
    cardAvailability: CardAvailability,
    isHybrid: () -> Boolean,
): List<Tool> = listOf(
    PlaceDetailsTool(ports.places),
    FindChargersTool(ports.chargers),
    ContactDetailsTool(ports.contacts),
    CallTool(ports.contacts, ports.places, ports.dialer),
    NavigateTool(ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings),
    RouteStatusTool(ports.routeStatus),
    TravelTimeTool(ports.travelTime, ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings),
    GetWeatherTool(ports.weather),
    VehicleStatusTool(ports.vehicle, isHybrid),
    VehicleControlTool(ports.vehicle),
    CarDataTool(ports.carData),
    LogChargeTool(ports.carData),
    MediaTool(ports.media),
    SystemControlTool(ports.system),
    WebSearchTool(ports.webSearch),
    RememberTool(ports.memory),
    ForgetTool(ports.memory),
    SetPlaceTool(ports.memory, ports.savedPlaces, ports.location),
    ShowCardTool(factory = factory, upgrader = upgrader, availability = cardAvailability),
    ShowListTool(factory = factory, availability = cardAvailability),
    ShowInfoTool(availability = cardAvailability),
    CloseCardTool(availability = cardAvailability),
    AutomationsTool(ports.automations),
    CreateAutomationTool(ports.automations),
    AppHelpTool(ports.appHelp),
    EndConversationTool(),
)

/**
 * The full 33 production tools bound to fake ports (card tools always available): the 26 v2
 * tools from [fakeCoreTools] plus the seven v3 tools (calendar, calendar_change, reminders,
 * messages, send_message, call_history, confirm) over the shared v3 fakes in this file, so this
 * mirror carries working behavior and not schema-only doubles. One [AssistantSettings] instance
 * is shared by every tool in the returned list (M9): the caller-supplied [settings] when given
 * (a harness whose Stage/bridge/store already own one, mirroring production's single settings
 * instance), otherwise a fresh one over fake prefs.
 */
@Suppress("LongParameterList") // builder: ports bundle plus settings/card/write wiring are all load-bearing
fun realTools(
    ports: FakePorts,
    settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()),
    factory: EntityCardFactory = EntityCardFactory(routes = ports.routeStatus),
    upgrader: EntityDetailUpgrader = EntityDetailUpgrader.None,
    cardAvailability: CardAvailability = CardAvailability.AlwaysOn,
    isHybrid: () -> Boolean = { false },
    stage: Stage = mockk(relaxed = true),
    engineLazy: Lazy<AssistantEngine> = Lazy { mockk(relaxed = true) },
    bridgeLazy: Lazy<AssistantVoiceBridge> = Lazy { mockk(relaxed = true) },
    writeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    writeIo: CoroutineDispatcher = Dispatchers.Unconfined,
    onWriteRunner: (WriteRunner) -> Unit = {},
): List<Tool> {
    return fakeCoreTools(
        ports = FakeToolPorts(
            places = ports.places,
            chargers = ports.chargers,
            contacts = ports.contacts,
            dialer = ports.dialer,
            routeLauncher = ports.routeLauncher,
            memory = ports.memory,
            savedPlaces = ports.savedPlaces,
            location = ports.location,
            routeStatus = ports.routeStatus,
            travelTime = ports.travelTime,
            weather = ports.weather,
            vehicle = ports.vehicle,
            carData = ports.carData,
            media = ports.media,
            system = ports.system,
            webSearch = ports.webSearch,
            automations = ports.automations,
            appHelp = ports.appHelp,
        ),
        settings = settings,
        factory = factory,
        upgrader = upgrader,
        cardAvailability = cardAvailability,
        isHybrid = isHybrid,
    ) + fakeV3ToolSet(
        state = ports.v3State,
        calendarPort = ports.calendarPort,
        settings = settings,
        savedPlaces = ports.savedPlaces,
        memory = ports.memory,
        travelTime = ports.travelTime,
        stage = stage,
        engineLazy = engineLazy,
        bridgeLazy = bridgeLazy,
        writeScope = writeScope,
        writeIo = writeIo,
        onWriteRunner = onWriteRunner,
    )
}

/** Validates [argumentsJson] against [tool]'s schema, failing the test on invalid input. */
fun validatedArgs(tool: Tool, argumentsJson: String): ValidatedArgs {
    val result = ToolValidator.validate(tool.schema, argumentsJson)
    check(result is ValidationResult.Valid) {
        "Expected valid args for ${tool.name}, got ${(result as? ValidationResult.Invalid)?.hint}"
    }
    return (result as ValidationResult.Valid).args
}

/**
 * Shared v3 fakes and wiring (P14-U3B, moved out of `assistant/eval` so the shared fakes layer
 * does not depend on the eval kit): the seven v3 production tools over working in-memory
 * backends, mirroring the production DI (`di/AssistantV3*Module`) with the presentation Stage
 * replaced by a relaxed sink (the harness Stage stand-in owns surfaces in a live turn).
 *
 * The phone clock is fixed to Fri 2026-12-18 08:00 Europe/Amsterdam (plan Section 5) through a
 * synced [LinkClockSync]. All fixture names, numbers and contents are invented. Mutable knobs
 * live on [EvalV3State] and [EvalCalendarPort] so a case preset can flip link connectivity,
 * routes, threads and call-log entries before (or between) turns without rebuilding tools.
 */
object EvalV3Clock {
    const val ZONE = "Europe/Amsterdam"

    /** Fri 2026-12-18 08:00 Europe/Amsterdam, the Section 5 fixed clock. */
    val T0: Long = at(18, 8, 0)

    fun at(day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 12, day, hour, minute).atZone(ZoneId.of(ZONE)).toInstant().toEpochMilli()
}

/** The chat app a seeded thread presents on (`app` wire value plus its display label). */
data class EvalThreadRoute(
    val app: String = "whatsapp",
    val appLabel: String = "WhatsApp",
)

/** Who a seeded thread is for: a one-to-one chat, or a named group the driver can reply to. */
data class EvalThreadAudience(
    val group: Boolean = false,
    val groupTitle: String? = null,
    val canReply: Boolean = true,
)

/**
 * One seeded inbox thread of the messages fake, in wire terms. The flat accessors below
 * (`threadId`, `app`, `group`, ...) derive from the grouped holders so existing readers
 * (`toEntity`, the reply-target stub) keep their shape.
 */
@Suppress("LongParameterList") // test factory: one field per scenario knob
class EvalThreadSeed(
    val ref: EntityRef,
    val route: EvalThreadRoute,
    val sender: String,
    val audience: EvalThreadAudience,
    var state: String = "not played",
    val messages: List<Pair<String, String>> = emptyList(),
    val lastAtMs: Long = EvalV3Clock.T0,
) {
    val threadId: String get() = "thread-${ref.value}"
    val app: String get() = route.app
    val appLabel: String get() = route.appLabel
    val group: Boolean get() = audience.group
    val groupTitle: String? get() = audience.groupTitle
    val canReply: Boolean get() = audience.canReply
}

/** Mutable state behind every v3 link fake of one eval session (or one `FakePorts` bundle). */
@Suppress("TooManyFunctions") // fixture knobs: one helper per fake surface
class EvalV3State {
    /** False simulates the phone link being down (S44/S71): reads fail `phone_unavailable`. */
    var linkConnected: Boolean = true

    /**
     * The car's current GPS fix for reminder arming (S41b seeds one ~700 m from home so
     * `ReminderService.initialArmed` arms at once); null (the default) means no fix, so an
     * arrive reminder saves unarmed exactly as production does without a location.
     */
    var carLocation: CarLocation? = null

    val threads = ArrayList<EvalThreadSeed>()
    private var nextThreadOrdinal = 1

    /** Recorded successful `messages.reply` writes as (opKey, threadId, text). */
    val replies = ArrayList<Triple<String, String, String>>()

    /** Every `messages.reply` attempt's opKey, including the failed first try of S74. */
    val replyAttempts = ArrayList<String>()

    /** When set, `messages.reply` answers only after this completes: a slow phone. */
    var replyGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** Queued reply outcomes for S74: consumed in order; an exhausted queue succeeds fresh. */
    val replyOutcomes = ArrayDeque<LinkResult<PhoneSendStatus>>()

    /** Recorded successful `sms.send` writes as (opKey, number, text). */
    val smsSends = ArrayList<Triple<String, String, String>>()

    /** Contacts answered by `contacts.lookup`; presets replace this per case (S50/S51/S72). */
    var linkContacts: List<PhoneContact> = listOf(
        evalPhoneContact("p-anna", "Anna de Vries", "+31612344821"),
        evalPhoneContact("p-jan-bakker", "Jan Bakker", "+31612342222"),
    )

    /** Threads answered by `messages.routes`; presets replace this per case (S50/S51). */
    var linkRoutes: List<PhoneRoute> = emptyList()

    /** Call-log entries answered by `call_log.query` (S55; this morning, before the 08:00 clock). */
    var callLog: List<PhoneCallLogEntry> = listOf(
        PhoneCallLogEntry(
            callId = "call-a2", type = PhoneCallType.MISSED, tsMs = EvalV3Clock.at(18, 7, 10),
            durationS = 0, isNew = true, number = "+31 6 1111 4821", name = "Anna de Vries", contactId = "c-anna",
        ),
        PhoneCallLogEntry(
            callId = "call-a1", type = PhoneCallType.MISSED, tsMs = EvalV3Clock.at(18, 7, 5),
            durationS = 0, isNew = true, number = "+31 6 1111 4821", name = "Anna de Vries", contactId = "c-anna",
        ),
    )

    /** When false, `messages{read}` fails like a Stage that cannot speak. */
    var readAloudOk: Boolean = true

    /** Refs the fake spoke aloud, in order. */
    val readAloudRefs = ArrayList<String>()

    /** Reminder rows behind the real [ReminderService] (S39-S45 assertions read this). */
    val reminderDao = FakeReminderDao()

    /** Phone-calendar drafts recorded by the reminder gateway fake, as (opKey, draft). */
    val reminderCreates = ArrayList<Pair<String, PhoneEventDraft>>()

    /** Seeds one inbox thread and returns its ref (`t1`, `t2`, ... in seed order). */
    fun seedThread(
        sender: String,
        route: EvalThreadRoute = EvalThreadRoute(),
        audience: EvalThreadAudience = EvalThreadAudience(),
        messages: List<Pair<String, String>> = emptyList(),
    ): EntityRef {
        // The messages fake concretizes refs 1..32 (MockK value-class matching); fail loudly
        // past that cap instead of silently falling through every stub (L7).
        check(nextThreadOrdinal <= MAX_THREAD_ORDINAL) {
            "EvalV3State seeds at most $MAX_THREAD_ORDINAL threads, got ordinal $nextThreadOrdinal"
        }
        val ref = EntityRef.of(EntityKind.THREAD, nextThreadOrdinal++)
        threads += EvalThreadSeed(
            ref = ref,
            route = route,
            sender = sender,
            audience = audience,
            messages = messages,
        )
        return ref
    }

    fun thread(ref: EntityRef): EvalThreadSeed? = threads.firstOrNull { it.ref == ref }

    fun unreadRef(): EntityRef? = threads.firstOrNull { it.state == "not played" }?.ref

    companion object {
        /** Concrete thread refs stubbed by the messages fake (`evalMessagesService`, 1..32). */
        const val MAX_THREAD_ORDINAL = 32
    }
}

/** Invented phone contact with one mobile number (fake link data, never a real person). */
fun evalPhoneContact(contactId: String, name: String, number: String): PhoneContact = PhoneContact(
    contactId = contactId,
    name = name,
    numbers = listOf(
        PhoneContactNumber(number = number, kind = PhoneNumberKind.MOBILE, primary = true, e164 = "+31${number.takeLast(9)}"),
    ),
)

/** A saved-link WhatsApp route fixture for S50 (`messages.routes`, one-to-one, exact name). */
fun evalWhatsAppSavedRoute(threadId: String = "route-th1"): PhoneRoute = PhoneRoute(
    threadId = threadId,
    app = "whatsapp",
    appLabel = "WhatsApp",
    kind = PhoneRouteKind.SAVED,
    match = PhoneRouteMatch.NUMBER,
    ageMin = 95,
)

/** In-memory [CalendarPort]: seeded Section 5 agenda over Personal/Work calendars. */
@Suppress("TooManyFunctions") // one override per CalendarPort method plus recordings
class EvalCalendarPort(private val state: EvalV3State) : CalendarPort {
    val calendarsList: List<PhoneCalendar> = listOf(
        PhoneCalendar(
            calendarId = "cal-personal", name = "Personal", accountName = "invented@example.invalid",
            accountType = "invented", writable = true, visible = true, primary = true,
        ),
        PhoneCalendar(
            calendarId = "cal-work", name = "Work", accountName = "invented@example.invalid",
            accountType = "invented", writable = true, visible = true, primary = false,
        ),
    )

    /** Seeded events: e1 dentist 09:30, e2 team meeting 14:00 (Petra organizes), e3 gym 18:00. */
    val events = ArrayList<PhoneEvent>().apply {
        add(
            evalPhoneEvent(
                eventId = "evt-dentist", title = "Dentist in Haarlem",
                beginMs = EvalV3Clock.at(18, 9, 30), endMs = EvalV3Clock.at(18, 10, 30),
                location = "Dentist Haarlem",
            ),
        )
        add(
            evalPhoneEvent(
                eventId = "evt-team", title = "Team meeting", calendarId = "cal-work",
                beginMs = EvalV3Clock.at(18, 14, 0), endMs = EvalV3Clock.at(18, 15, 0),
                selfStatus = com.bydmate.app.phonelink.PhoneSelfStatus.ACCEPTED,
                organizer = PhoneOrganizer(name = "Petra Jansen", self = false),
                attendees = listOf(
                    PhoneAttendee(
                        name = "Jan Bakker", self = false, status = PhoneAttendeeStatus.ACCEPTED,
                        contact = evalPhoneContact("p-jan-bakker", "Jan Bakker", "+31612342222"),
                    ),
                ),
                attendeeCount = 1,
            ),
        )
        add(
            evalPhoneEvent(
                eventId = "evt-gym", title = "Gym",
                beginMs = EvalV3Clock.at(18, 18, 0), endMs = EvalV3Clock.at(18, 19, 0),
            ),
        )
        // S36 overlap fixtures: a midday dentist on both coming Tuesdays (22 and 29 Dec 2026),
        // so the conflict is found whichever Tuesday the live model resolves from its clock.
        add(
            evalPhoneEvent(
                eventId = "evt-dentist-22", title = "Dentist",
                beginMs = EvalV3Clock.at(22, 12, 30), endMs = EvalV3Clock.at(22, 13, 30),
            ),
        )
        add(
            evalPhoneEvent(
                eventId = "evt-dentist-29", title = "Dentist",
                beginMs = EvalV3Clock.at(29, 12, 30), endMs = EvalV3Clock.at(29, 13, 30),
            ),
        )
    }

    val createdDrafts = ArrayList<Pair<String, PhoneEventDraft>>()
    val updatedRequests = ArrayList<Pair<String, PhoneEventUpdateRequest>>()
    val deletedOps = ArrayList<Triple<String, String, PhoneWriteScope>>()

    private fun unavailable(): LinkResult.Err =
        LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))

    override suspend fun calendars(): LinkResult<List<PhoneCalendar>> =
        if (state.linkConnected) LinkResult.Ok(calendarsList) else unavailable()

    override suspend fun events(query: CalendarEventsQuery): LinkResult<PhoneEventsPage> {
        if (!state.linkConnected) return unavailable()
        // Production port semantics (L4): occurrences OVERLAPPING [fromMs, toMs), honoring the
        // calendar/kind/query filters and the limit — not just events starting inside the window.
        val queryText = query.query?.trim()?.lowercase()
        val matched = events
            .filter { it.beginMs < query.toMs && it.endMs > query.fromMs }
            .filter { query.calendarIds == null || it.calendarId in query.calendarIds }
            .filter { query.kind == null || it.kind == query.kind }
            .filter {
                queryText.isNullOrEmpty() ||
                    queryText in it.title.lowercase() ||
                    (it.location?.lowercase()?.contains(queryText) == true)
            }
            .sortedBy { it.beginMs }
        val inWindow = matched.take(if (query.limit > 0) query.limit else Int.MAX_VALUE)
        return LinkResult.Ok(PhoneEventsPage(inWindow, truncated = inWindow.size < matched.size))
    }

    override suspend fun event(
        eventId: String,
        instanceBeginMs: Long?,
        notes: Boolean,
    ): LinkResult<PhoneEvent> {
        if (!state.linkConnected) return unavailable()
        val found = events.firstOrNull { it.eventId == eventId }
        return if (found != null) {
            LinkResult.Ok(found)
        } else {
            LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
        }
    }

    override suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef> {
        if (!state.linkConnected) return unavailable()
        createdDrafts += opKey to draft
        return LinkResult.Ok(PhoneEventRef("evt-created-${createdDrafts.size}"))
    }

    override suspend fun update(opKey: String, request: PhoneEventUpdateRequest): LinkResult<PhoneEventRef> {
        if (!state.linkConnected) return unavailable()
        updatedRequests += opKey to request
        return LinkResult.Ok(PhoneEventRef("evt-updated-${updatedRequests.size}"))
    }

    override suspend fun delete(
        opKey: String,
        eventId: String,
        scope: PhoneWriteScope,
        instanceBeginMs: Long?,
    ): LinkResult<Unit> {
        if (!state.linkConnected) return unavailable()
        deletedOps += Triple(opKey, eventId, scope)
        return LinkResult.Ok(Unit)
    }
}

/** A phone event fixture with invented data; only the given fields differ. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun evalPhoneEvent(
    eventId: String,
    title: String,
    beginMs: Long,
    endMs: Long = beginMs + 3_600_000L,
    calendarId: String = "cal-personal",
    location: String? = null,
    selfStatus: com.bydmate.app.phonelink.PhoneSelfStatus = com.bydmate.app.phonelink.PhoneSelfStatus.ORGANIZER,
    organizer: PhoneOrganizer? = PhoneOrganizer(name = "The Driver", self = true),
    attendees: List<PhoneAttendee> = emptyList(),
    attendeeCount: Int = 0,
): PhoneEvent = PhoneEvent(
    eventId = eventId,
    calendarId = calendarId,
    title = title,
    beginMs = beginMs,
    endMs = endMs,
    allDay = false,
    location = location,
    online = false,
    status = PhoneEventStatus.CONFIRMED,
    selfStatus = selfStatus,
    organizer = organizer,
    attendees = attendees,
    attendeeCount = attendeeCount,
    recurring = false,
    rrule = null,
    availability = PhoneAvailability.BUSY,
    kind = PhoneItemKind.EVENT,
    hasNotes = false,
    notes = null,
)

/**
 * The seven v3 tools over [state] and [calendarPort], mirroring production DI: a real
 * [CalendarService] and [ReminderService] over in-memory backends, a stateful stubbed
 * [MessagesService] (the production class needs the full Stage/engine graph), stubbed link
 * sources backed by [state], and the three proposal handlers behind `confirm`.
 */
@Suppress("LongParameterList", "LongMethod") // wiring: every input is a distinct port of the v3 capabilities
fun fakeV3ToolSet(
    state: EvalV3State,
    calendarPort: EvalCalendarPort,
    settings: AssistantSettings,
    savedPlaces: SavedPlacesPort,
    memory: MemoryPort,
    travelTime: TravelTimePort,
    stage: Stage = mockk(relaxed = true),
    engineLazy: Lazy<AssistantEngine> = Lazy { mockk(relaxed = true) },
    bridgeLazy: Lazy<AssistantVoiceBridge> = Lazy { mockk(relaxed = true) },
    writeScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    writeIo: CoroutineDispatcher = Dispatchers.Unconfined,
    onWriteRunner: (WriteRunner) -> Unit = {},
): List<Tool> {
    val clockSync = LinkClockSync(wallClock = { EvalV3Clock.T0 }, logWarn = {}).apply {
        onPhoneTime(EvalV3Clock.T0, EvalV3Clock.ZONE)
    }
    val cacheEvents = MutableStateFlow<List<PhoneEvent>>(emptyList())
    val cacheCalendars = MutableStateFlow<List<PhoneCalendar>>(emptyList())
    val cacheUpdatedAt = MutableStateFlow(0L)
    val cache = mockk<LinkCalendarCache>(relaxed = true) {
        every { events } returns cacheEvents
        every { calendars } returns cacheCalendars
        every { updatedAtMs } returns cacheUpdatedAt
        every { requestRefresh() } returns Unit
        coEvery { refresh() } returns true
    }
    val leaveBySettings = mockk<AssistantSettings>(relaxed = true) {
        coEvery { googleMapsApiKey() } returns "invented-key"
        every { calendarLeaveBufferMin() } returns 5
    }
    val leaveBy = CalendarLeaveByResolver(
        settings = leaveBySettings,
        savedPlaces = savedPlaces,
        memory = memory,
        travelTime = travelTime,
        resolveAddress = { query -> AddressCandidate(query, 52.3810, 4.6340) },
        wallClock = { EvalV3Clock.T0 },
    )
    val calendarService = CalendarService(
        port = calendarPort,
        cache = cache,
        settings = settings,
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(clockSync),
        contentGate = mockk<LinkContentGate>(relaxed = true),
        leaveBy = leaveBy,
    )
    val calendarWriteStore = CalendarWriteStore { EvalV3Clock.T0 }

    val reminderGateway = evalReminderGateway(state)
    val reminderService = ReminderService(
        repository = ReminderRepository(state.reminderDao),
        refs = ReminderRefs(),
        gateway = reminderGateway,
        settings = settings,
        feed = mockk<CarSignalsFeed> { every { latestLocation() } answers { state.carLocation } },
        signals = FakeCarSignals(CarSignals()),
        engine = Provider<AssistantEngine> { mockk(relaxed = true) },
        clock = { EvalV3Clock.T0 },
    )
    val placeResolver = mockk<ReminderPlaceResolver> {
        coEvery { resolve(any<String>(), any()) } answers {
            evalPlaceFor(firstArg<String>())
        }
    }

    val messagesService = evalMessagesService(state)
    val linkMessages = evalLinkMessages(state)
    val linkContacts = evalLinkContacts(state)
    val linkSms = evalLinkSms(state)

    val handlers = ProposalHandlers(
        setOf(
            CalendarWriteHandler(
                port = calendarPort,
                store = calendarWriteStore,
                settings = settings,
                cache = cache,
                stage = stage,
            ),
            MessageProposalHandler(
                messages = messagesService,
                linkMessages = linkMessages,
                linkSms = linkSms,
                settings = settings,
                stage = stage,
                engine = Provider<AssistantEngine> { mockk(relaxed = true) },
            ),
            ReminderProposalHandler(service = reminderService, settings = settings, stage = stage),
        ),
    )

    val callHistoryService = CallHistoryService(
        settings,
        { if (state.linkConnected) evalReadyCallCaps() else LinkCapabilities() },
        evalCallLogGateway(state),
        object : PbapCallHistorySource {
            override suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead =
                PbapCallHistoryRead.Unavailable
        },
    )

    return listOf(
        CalendarTool(
            service = calendarService,
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(clockSync),
        ),
        CalendarChangeTool(
            port = calendarPort,
            settings = settings,
            clockSync = clockSync,
            service = calendarService,
            store = calendarWriteStore,
        ),
        ReminderTool(
            service = reminderService,
            placeResolver = placeResolver,
            gateway = reminderGateway,
            settings = settings,
        ),
        MessagesTool(messages = messagesService, settings = settings),
        SendMessageTool(
            messages = messagesService,
            linkMessages = linkMessages,
            linkContacts = linkContacts,
            settings = settings,
        ),
        CallHistoryTool(service = callHistoryService),
        ConfirmTool(
            fakeWriteRunner(
                handlers,
                settings = settings,
                stage = stage,
                engine = engineLazy,
                bridge = bridgeLazy,
                scope = writeScope,
                io = writeIo,
            ).also(onWriteRunner),
        ),
    )
}

/** Home/Work geofence centres for the reminder place resolver stub (S41/S42 fixtures). */
private fun evalPlaceFor(query: String): PlaceResolution = when (query.trim().lowercase()) {
    "home" -> PlaceResolution.Found(ResolvedPlace(lat = 52.3810, lon = 4.6340, label = "Home"))
    "work" -> PlaceResolution.Found(ResolvedPlace(lat = 52.3700, lon = 4.8920, label = "Work"))
    else -> PlaceResolution.NotFound
}

private fun evalReadyCallCaps(): LinkCapabilities = LinkCapabilities(
    capabilities = mapOf(
        LinkCallsSource.CAPABILITY to LinkCapability(version = 1, state = LinkCapabilityStatus.READY),
    ),
)

private fun evalCallLogGateway(state: EvalV3State): LinkCallLogGateway = object : LinkCallLogGateway {
    override suspend fun query(query: PhoneCallLogQuery): LinkResult<List<PhoneCallLogEntry>> =
        if (state.linkConnected) {
            LinkResult.Ok(state.callLog)
        } else {
            LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        }
}

/** The reminder phone-calendar gateway stub: records drafts, honours the link knob (S44). */
private fun evalReminderGateway(state: EvalV3State): ReminderCalendarGateway = mockk {
    every { phoneZone() } returns ZoneId.of(EvalV3Clock.ZONE)
    every { nowMs() } returns EvalV3Clock.T0
    every { isConnected() } answers { state.linkConnected }
    coEvery { resolveCalendarId() } returns CalendarChoice.Selected("cal-personal")
    every { draft(any<String>(), any<Long>(), any(), any<String>()) } answers {
        PhoneEventDraft(
            calendarId = arg(3),
            title = firstArg(),
            beginMs = secondArg(),
            endMs = secondArg(),
            tz = EvalV3Clock.ZONE,
            rrule = thirdArg(),
            alertMin = 0,
            availability = PhoneAvailability.FREE,
            kind = PhoneItemKind.REMINDER,
        )
    }
    every { draft(any<ReminderEntity>(), any<String>()) } answers {
        PhoneEventDraft(
            calendarId = secondArg(),
            title = firstArg<ReminderEntity>().text,
            beginMs = EvalV3Clock.T0,
            endMs = EvalV3Clock.T0,
            tz = EvalV3Clock.ZONE,
            rrule = null,
            alertMin = 0,
            availability = PhoneAvailability.FREE,
            kind = PhoneItemKind.REMINDER,
        )
    }
    coEvery { create(any(), any()) } answers {
        state.reminderCreates += firstArg<String>() to secondArg<PhoneEventDraft>()
        LinkResult.Ok(PhoneEventRef("evt-reminder-${state.reminderCreates.size}"))
    }
    coEvery { delete(any(), any()) } returns LinkResult.Ok(Unit)
    coEvery { event(any<String>()) } returns LinkResult.Err(LinkFailure(LinkStatus.NOT_FOUND))
}

/** A thread entity snapshot for the messages fake; the body stays on the entity, never in `list`. */
private fun EvalThreadSeed.toEntity(): Entity.Thread = Entity.Thread(
    ref = ref,
    level = EntityLevel.DETAIL,
    provenance = Provenance("messages", "messages_inbox", 1L),
    sender = if (group) groupTitle.orEmpty() else sender,
    app = appLabel,
    isGroup = group,
    // Faithful unread count (N2): played/dismissed threads report none, whatever they carry.
    unreadCount = if (state == "not played") messages.size else 0,
    state = state,
    messages = messages.map { (from, text) -> Entity.Message(sender = from, text = text, atMs = lastAtMs) },
)

/** Code masking of the messages fake: digit runs of 4+ become words (S76), like production. */
private fun evalMaskCodes(text: String): String = text.replace(Regex("\\d{4,}"), "a code")

/**
 * A stateful stubbed [MessagesService]: the production class needs the Stage, notifier and
 * engine graph, so the eval fakes its inbox surface (list/resolve/read/dismiss/text/reply
 * target) over [EvalV3State], following the MessagesToolTest precedent. Valid refs only:
 * mockk's `any()`/`match{}` dummy fails EntityRef's validating constructor at recording
 * time, so each seeded ordinal gets a concrete-ref stub (seedThread ordinals start at 1;
 * scenarios seed a handful, 32 is generous headroom). Answers use the captured ref rather
 * than `firstArg<EntityRef>()` (EntityRef is a String value class; see MessageProposalHandlerTest).
 */
private fun evalMessagesService(state: EvalV3State): MessagesService = mockk {
    every { list(any(), any()) } answers { evalListThreads(state, firstArg<EntityStore>()) }
    for (ordinal in 1..EvalV3State.MAX_THREAD_ORDINAL) {
        val ref = EntityRef.of(EntityKind.THREAD, ordinal)
        every { resolve(ref, any(), any()) } answers { evalResolveThread(state, ref, secondArg<EntityStore>()) }
        every { readAloud(ref) } answers { evalReadAloud(state, ref) }
        every { dismiss(ref) } answers { evalMarkThread(state, ref, "dismissed") }
        every { textMessages(ref, any(), any()) } answers { evalTextMessages(state, ref, thirdArg<Boolean>()) }
        every { replyTarget(ref) } answers { evalReplyTarget(state, ref) }
        every { markReplied(ref) } answers { evalMarkThread(state, ref, "replied") }
    }
}

/** `messages{list}` answer: every seeded thread newest first, each snapshot put into [entities]. */
private fun evalListThreads(state: EvalV3State, entities: EntityStore): List<Entity.Thread> =
    state.threads
        .sortedByDescending { it.lastAtMs }
        .map { seed -> seed.toEntity().also { entities.put(it) } }

/** `messages` resolve answer: the thread snapshot for [ref] put into [entities], or null. */
private fun evalResolveThread(state: EvalV3State, ref: EntityRef, entities: EntityStore): Entity.Thread? =
    state.thread(ref)?.toEntity()?.also { entities.put(it) }

/** `messages{read}` answer: speaks the thread (marks it played) unless the knob forbids it. */
private fun evalReadAloud(state: EvalV3State, ref: EntityRef): Boolean {
    val seed = state.thread(ref) ?: return false
    if (!state.readAloudOk) return false
    seed.state = "played"
    state.readAloudRefs += seed.ref.value
    return true
}

/** State-transition answer shared by `dismiss` and `markReplied`: false when the ref is unknown. */
private fun evalMarkThread(state: EvalV3State, ref: EntityRef, newState: String): Boolean {
    val seed = state.thread(ref) ?: return false
    seed.state = newState
    return true
}

/** `messages{text}` answer: the thread's lines, code-masked when [masked] (tool forwards the setting). */
private fun evalTextMessages(state: EvalV3State, ref: EntityRef, masked: Boolean): List<ThreadMessageLine>? {
    val seed = state.thread(ref) ?: return null
    return seed.messages.map { (from, text) ->
        ThreadMessageLine(
            from = from,
            atMs = seed.lastAtMs,
            text = if (masked) evalMaskCodes(text) else text,
        )
    }
}

/** `send_message{reply_to}` answer: the reply facts of the seeded thread, or null when unknown. */
private fun evalReplyTarget(state: EvalV3State, ref: EntityRef): ReplyTarget? {
    val seed = state.thread(ref) ?: return null
    return ReplyTarget(
        ref = seed.ref,
        threadId = seed.threadId,
        sender = seed.sender,
        app = seed.app,
        appLabel = seed.appLabel,
        group = seed.group,
        groupTitle = seed.groupTitle,
        canReply = seed.canReply,
    )
}

/** `messages.reply`/`routes` over [EvalV3State]; the outcome queue drives S74's timeout+replay. */
private fun evalLinkMessages(state: EvalV3State): LinkMessagesSource = mockk {
    every { posted } returns MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 1)
    every { removed } returns MutableSharedFlow<PhoneMessagesRemoved>(extraBufferCapacity = 1)
    every { activeThreads } returns MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 1)
    every { sessionReady } returns MutableSharedFlow<Unit>()
    coEvery { routes(any(), any()) } answers {
        if (state.linkConnected) {
            LinkResult.Ok(state.linkRoutes)
        } else {
            LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        }
    }
    coEvery { reply(any(), any(), any()) } coAnswers {
        val opKey = firstArg<String>()
        state.replyAttempts += opKey
        state.replyGate?.await()
        if (!state.linkConnected) {
            LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        } else if (state.replyOutcomes.isNotEmpty()) {
            val outcome = state.replyOutcomes.removeFirst()
            if (outcome is LinkResult.Ok) {
                state.replies += Triple(opKey, secondArg<String>(), thirdArg<String>())
            }
            outcome
        } else {
            state.replies += Triple(opKey, secondArg<String>(), thirdArg<String>())
            LinkResult.Ok(PhoneSendStatus.SENT)
        }
    }
}

/** `contacts.lookup` by name over [EvalV3State] (first-token match, like the invented phone). */
private fun evalLinkContacts(state: EvalV3State): LinkContactsSource = mockk {
    coEvery { lookupByName(any(), any()) } answers {
        if (!state.linkConnected) {
            LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        } else {
            // Every query word must start a name word, so "Jan Bakker" is not also "Jan de Vries".
            val tokens = firstArg<String>().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            LinkResult.Ok(
                state.linkContacts.filter { contact ->
                    val words = contact.name.lowercase().split(Regex("\\s+"))
                    tokens.all { token -> words.any { it.startsWith(token) } }
                },
            )
        }
    }
    every { rememberedContact(any()) } returns null
}

/** `sms.send` over [EvalV3State]: records successful sends only. */
private fun evalLinkSms(state: EvalV3State): LinkSmsSource = mockk {
    coEvery { send(any(), any(), any()) } answers {
        if (state.linkConnected) {
            state.smsSends += Triple(firstArg<String>(), secondArg<String>(), thirdArg<String>())
            LinkResult.Ok(PhoneSendStatus.SENT)
        } else {
            LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        }
    }
}
