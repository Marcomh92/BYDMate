package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeDeliveryResult
import com.bydmate.app.assistant.initiative.InitiativeDeliverer
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalsFeed
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneRoute
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Shared doubles for the P13 proactive suites: a recording initiative deliverer and a real
 * [InitiativeEngine] on a virtual clock, entity factories over a caller-owned [EntityStore], a
 * mockk [CalendarService] serving fabricated events, a mockk [CarSignalsFeed], and recording
 * link-source mocks for the running-late message routing. Production monitors are driven
 * through their public `onTick`/`onSignalEvent` methods; the engine's own rules stay in
 * `InitiativeEngineTest` and are only exercised here where a monitor crosses them.
 *
 * Logic verified: none directly; the suites built on these doubles verify briefing, leave-time,
 * running-late and trip-companion behavior.
 */

/** The zone of [P13_T0]; clock-text assertions are computed in this zone. */
val P13_ZONE: ZoneId = ZoneId.of("Europe/Amsterdam")

/** Monday 2026-12-21 09:00 Europe/Amsterdam, the shared scenario epoch for the P13 suites. */
val P13_T0: Long = p13At(9, 0)

/** Epoch ms of 2026-12-21 [hour]:[minute] in [P13_ZONE]. */
fun p13At(hour: Int, minute: Int): Long =
    LocalDateTime.of(2026, 12, 21, hour, minute).atZone(P13_ZONE).toInstant().toEpochMilli()

/** [InitiativeDeliverer] recording every delivered initiative; delivery always succeeds. */
class RecordingInitiativeDeliverer : InitiativeDeliverer {
    val delivered = mutableListOf<Pair<Initiative, InitiativeDeliveryOptions>>()

    override suspend fun deliver(
        initiative: Initiative,
        trace: TurnTrace,
        options: InitiativeDeliveryOptions,
    ): InitiativeDeliveryResult {
        delivered += initiative to options
        return InitiativeDeliveryResult(delivered = true)
    }

    override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) = Unit

    fun deliveredIds(): List<String> = delivered.map { it.first.id }
}

/**
 * A real [InitiativeEngine] on a controllable clock: [now] is the injected engine clock,
 * [holds] the hold inputs, and limits/gap/feature switches are constructor knobs. The
 * default gap is the production gap: [AssistantSettings.DEFAULT_PROACTIVE_GAP_MIN] minutes
 * (the settings default the production module wires as `proactiveGapMin() * 60_000L`, and
 * the `InitiativeEngine` constructor default), so tests exercise the real D-3
 * defer-instead-of-drop semantics unless a test passes an explicit `gapMs` (tests that
 * deliberately need no-gap behavior pass `gapMs = 0L`). The default per-drive limit (10)
 * still intentionally diverges from production (3) so monitor tests are not throttled; the
 * rate-limit golden passes 3 explicitly.
 * [featureEnabled] defaults to always-on for the same reason; S59 wires the production
 * settings-derived mapping. Drive state starts powered; call [startDrive] for a fresh drive.
 */
class P13EngineHarness(
    maxPerDrive: Int = 10,
    gapMs: Long = AssistantSettings.DEFAULT_PROACTIVE_GAP_MIN * 60_000L,
    featureEnabled: (InitiativeKind) -> Boolean = { true },
) {
    var now: Long = P13_T0
    var holds = InitiativeHoldInputs()
    val signals = FakeCarSignals().apply { powered(now) }
    val deliverer = RecordingInitiativeDeliverer()
    val trace = TurnTrace(ActionOrigin.SYSTEM) { now }
    val engine = InitiativeEngine(
        deliverer = deliverer,
        trace = trace,
        clock = { now },
        maxPerDrive = { maxPerDrive },
        gapMs = { gapMs },
        featureEnabled = featureEnabled,
        holdInputs = { holds },
        signals = signals,
    )

    /** Engine-side drive reset at [atMs] (the head-unit wall stamp of the start edge). */
    fun startDrive(atMs: Long = now) {
        engine.onSignalEvent(com.bydmate.app.assistant.signals.CarSignalEvent.Start(atMs, firstDriveOfDay = false))
    }

    fun traceText(): String = trace.lines().joinToString("\n")

    /** Drains the pending queue through real engine ticks (submit only queues; tick delivers). */
    suspend fun pump() {
        repeat(100) {
            if (engine.tick() == null) return
        }
    }
}

/** Settings over in-memory prefs for one P13 scenario. */
fun p13Settings(): AssistantSettings = AssistantSettings(FakeSharedPreferences())

/** Fabricates and stores one calendar event instance in [store]; returns the stored entity. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun p13Event(
    store: EntityStore,
    eventId: String = "evt-1",
    title: String = "Dentist",
    startMs: Long,
    endMs: Long? = startMs + 3_600_000L,
    location: String? = "Dentist Practice 1",
    lat: Double? = 52.10,
    lon: Double? = 5.13,
    online: Boolean = false,
    allDay: Boolean = false,
    status: EventStatus = EventStatus.CONFIRMED,
    kind: EventItemKind = EventItemKind.EVENT,
    leaveByMs: Long? = null,
    travelMin: Int? = null,
    organizerName: String? = null,
    organizerIsDriver: Boolean = true,
    organizerContactRef: com.bydmate.app.assistant.entities.EntityRef? = null,
    attendees: List<Entity.Attendee> = emptyList(),
): Entity.Event {
    val event = Entity.Event(
        ref = store.allocate(EntityKind.EVENT),
        level = EntityLevel.SUMMARY,
        provenance = Provenance(tool = "p13-test", backend = "fake", turnId = 0L),
        instanceBeginMs = startMs,
        eventId = eventId,
        calendarId = "cal-1",
        calendar = "Personal",
        title = title,
        startMs = startMs,
        endMs = endMs,
        allDay = allDay,
        location = location,
        lat = lat,
        lon = lon,
        online = online,
        organizerName = organizerName,
        organizerIsDriver = organizerIsDriver,
        organizerContactRef = organizerContactRef,
        attendees = attendees,
        status = status,
        kind = kind,
        leaveByMs = leaveByMs,
        travelMin = travelMin,
    )
    store.put(event)
    return event
}

/** Fabricates and stores one contact in [store]. */
fun p13Contact(
    store: EntityStore,
    name: String,
    numbers: List<String>,
    lookupKey: String? = null,
): Entity.Contact {
    val contact = Entity.Contact(
        ref = store.allocate(EntityKind.CONTACT),
        level = EntityLevel.DETAIL,
        provenance = Provenance(tool = "p13-test", backend = "fake", turnId = 0L),
        name = name,
        lookupKey = lookupKey,
        numbers = numbers.map { Entity.ContactNumber(label = "mobile", number = it) },
    )
    store.put(contact)
    return contact
}

/** Fabricates and stores one place in [store]. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun p13Place(
    store: EntityStore,
    name: String,
    lat: Double? = 52.10,
    lon: Double? = 5.13,
    hours: String? = null,
    openNow: Boolean? = null,
    closesAt: String? = null,
    opensAt: String? = null,
): Entity.Place {
    val place = Entity.Place(
        ref = store.allocate(EntityKind.PLACE),
        level = EntityLevel.DETAIL,
        provenance = Provenance(tool = "p13-test", backend = "fake", turnId = 0L),
        name = name,
        lat = lat,
        lon = lon,
        hours = hours,
        openNow = openNow,
        closesAt = closesAt,
        opensAt = opensAt,
    )
    store.put(place)
    return place
}

/**
 * A `CalendarService` mock whose `upcoming` serves [events] (re-read at every call, so a test
 * can mutate its list between ticks) and whose zone is [zone]. The monitors only read
 * `upcoming` results and match them across the evaluation and conversation stores by instance
 * key, so returning the same fabricated entities is faithful for monitor-level tests.
 *
 * `rebuiltFromMs` follows [events]: [P13_T0] while there are events, null while there are
 * none. It is re-read each time the property or `upcoming` is accessed; a test that must wake
 * an already waiting collector passes its own [rebuiltFromMs] flow and sets it itself.
 */
fun p13CalendarService(
    events: () -> List<Entity.Event>,
    zone: ZoneId = P13_ZONE,
    calls: MutableList<Long>? = null,
    rebuiltFromMs: MutableStateFlow<Long?>? = null,
): CalendarService =
    mockk<CalendarService> {
        val followed = MutableStateFlow<Long?>(null)
        fun follow() {
            followed.value = if (events().isEmpty()) null else P13_T0
        }
        every { this@mockk.rebuiltFromMs } answers {
            rebuiltFromMs ?: followed.also { follow() }
        }
        every { leaveTimesReadyFromMs } answers {
            rebuiltFromMs ?: followed.also { follow() }
        }
        every { upcoming(any<Long>(), any()) } answers {
            calls?.add(firstArg<Long>())
            follow()
            events()
        }
        every { phoneZone() } returns zone
        every { calendarName(any<String>()) } returns "Personal"
        // The monitors project events through their calendar's detail level (RunningLateMonitor /
        // LeaveTimeMonitor); the fabricated events all live on the FULL-detail personal calendar.
        every { detailLevel(any()) } returns CalendarDetailLevel.FULL
    }

/** A `CarSignalsFeed` mock: [location] is what `latestLocation()` reports; ticks never emit. */
class P13FeedHandle {
    var location: CarLocation? = null

    private val ticksFlow = MutableSharedFlow<CarSignalsTick>(extraBufferCapacity = 1)
    private val latestFlow = MutableStateFlow<CarSignalsTick?>(null)
    private val locationsFlow = MutableSharedFlow<CarLocation>(extraBufferCapacity = 1)

    val feed: CarSignalsFeed = mockk<CarSignalsFeed> {
        every { latestLocation() } answers { location }
        every { ticks } returns ticksFlow
        every { latest } returns latestFlow
        every { locations } returns locationsFlow
    }
}

/** One fabricated feed tick with navigation facts; the data payload is inert. */
fun p13Tick(
    nav: NavSignals = NavSignals(),
    location: CarLocation? = null,
): CarSignalsTick = CarSignalsTick(
    data = fakeDiPars(),
    measuredAtElapsedMs = 0L,
    receivedAtWallMs = P13_T0,
    location = location,
    nav = nav,
)

/** Controllable [TravelTimePort]: answers [minutes] (failure when null) and records requests. */
class P13TravelTimePort(var minutes: Int? = null) : TravelTimePort {
    val requests = mutableListOf<TravelTimeRequest>()

    override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome {
        requests += request
        val value = minutes ?: return TravelTimeOutcome.Failure(
            com.bydmate.app.assistant.ports.PortFailure.FAILED,
        )
        return TravelTimeOutcome.Estimate(TravelTimeEstimate(minutes = value, km = 12.0))
    }

    fun lastDestination(): RouteDestination? = requests.lastOrNull()?.destination
}

/** Recording `LinkMessagesSource` mock: `routes` answers [routesResult]; `reply` records calls. */
class P13LinkMessagesHandle(
    var routesResult: LinkResult<List<PhoneRoute>> = LinkResult.Ok(emptyList()),
) {
    val routesCalls = mutableListOf<Pair<String?, List<String>?>>()
    val replies = mutableListOf<Triple<String, String, String>>()

    val source: LinkMessagesSource = mockk<LinkMessagesSource> {
        coEvery { routes(any(), any()) } answers {
            routesCalls += firstArg<String?>() to secondArg<List<String>?>()
            routesResult
        }
        coEvery { reply(any(), any(), any()) } answers {
            replies += Triple(
                firstArg<String>(),
                secondArg<String>(),
                thirdArg<String>(),
            )
            LinkResult.Ok(com.bydmate.app.phonelink.PhoneSendStatus.SENT)
        }
    }
}

/** Recording `LinkContactsSource` mock: name lookups answer [lookupResult]. */
class P13LinkContactsHandle(
    var lookupResult: LinkResult<List<PhoneContact>> = LinkResult.Ok(emptyList()),
) {
    val lookupCalls = mutableListOf<String>()

    val source: LinkContactsSource = mockk<LinkContactsSource> {
        coEvery { lookupByName(any(), any()) } answers {
            lookupCalls += firstArg<String>()
            lookupResult
        }
        every { rememberedContact(any()) } returns null
    }
}
