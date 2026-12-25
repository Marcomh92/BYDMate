package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.CalendarEventsQuery
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.assistant.services.CalendarService
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkClockSync
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneAttendee
import com.bydmate.app.phonelink.PhoneAvailability
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.PhoneEvent
import com.bydmate.app.phonelink.PhoneEventDraft
import com.bydmate.app.phonelink.PhoneEventRef
import com.bydmate.app.phonelink.PhoneEventStatus
import com.bydmate.app.phonelink.PhoneEventUpdateRequest
import com.bydmate.app.phonelink.PhoneEventsPage
import com.bydmate.app.phonelink.PhoneItemKind
import com.bydmate.app.phonelink.PhoneOrganizer
import com.bydmate.app.phonelink.PhoneSelfStatus
import com.bydmate.app.phonelink.PhoneWriteScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Local doubles for the P10 calendar suites: a recording [CalendarPort] fake, fixture factories
 * for phone events and calendars, fake saved-place and travel-time ports, and a harness wiring a
 * real [CalendarService] and [CalendarLeaveByResolver] over them. The `LinkCalendarCache` seam
 * is a mockk whose flows the test drives directly.
 *
 * Logic verified: none directly; the suites built on these doubles verify the calendar reads,
 * leave-by resolution, the tool contracts and the write planning.
 */
class FakeCalendarPort : CalendarPort {

    var calendarsResult: LinkResult<List<PhoneCalendar>> = LinkResult.Ok(emptyList())
    var eventsPage: PhoneEventsPage = PhoneEventsPage(emptyList(), truncated = false)
    var eventsResult: LinkResult<PhoneEventsPage>? = null
    var eventResult: LinkResult<PhoneEvent>? = null
    var createResult: LinkResult<PhoneEventRef> = LinkResult.Ok(PhoneEventRef("evt-created"))
    var updateResult: LinkResult<PhoneEventRef> = LinkResult.Ok(PhoneEventRef("evt-updated"))
    var deleteResult: LinkResult<Unit> = LinkResult.Ok(Unit)

    var calendarsCalls = 0
    var eventsCalls = 0
    val eventQueries = mutableListOf<CalendarEventsQuery>()

    /** When set, the phone answers `not_found` for a query naming any other calendar id. */
    var knownCalendarIds: Set<String>? = null
    val eventCalls = mutableListOf<Pair<String, Long?>>()
    val createdDrafts = mutableListOf<Pair<String, PhoneEventDraft>>()
    val updatedRequests = mutableListOf<Pair<String, PhoneEventUpdateRequest>>()
    val deleted = mutableListOf<Triple<String, String, PhoneWriteScope>>()

    override suspend fun calendars(): LinkResult<List<PhoneCalendar>> {
        calendarsCalls += 1
        return calendarsResult
    }

    override suspend fun events(query: CalendarEventsQuery): LinkResult<PhoneEventsPage> {
        eventsCalls += 1
        eventQueries += query
        val known = knownCalendarIds
        if (known != null && query.calendarIds.orEmpty().any { it !in known }) {
            return LinkResult.Err(com.bydmate.app.phonelink.LinkFailure(com.bydmate.app.phonelink.LinkStatus.NOT_FOUND))
        }
        return eventsResult ?: LinkResult.Ok(eventsPage)
    }

    override suspend fun event(
        eventId: String,
        instanceBeginMs: Long?,
        notes: Boolean,
    ): LinkResult<PhoneEvent> {
        eventCalls += instanceBeginMs?.let { eventId to it } ?: (eventId to -1L)
        return eventResult ?: eventsPage.events.firstOrNull { it.eventId == eventId }
            ?.let { LinkResult.Ok(it) }
            ?: LinkResult.Err(com.bydmate.app.phonelink.LinkFailure(com.bydmate.app.phonelink.LinkStatus.NOT_FOUND))
    }

    override suspend fun create(opKey: String, draft: PhoneEventDraft): LinkResult<PhoneEventRef> {
        createdDrafts += opKey to draft
        return createResult
    }

    override suspend fun update(opKey: String, request: PhoneEventUpdateRequest): LinkResult<PhoneEventRef> {
        updatedRequests += opKey to request
        return updateResult
    }

    override suspend fun delete(
        opKey: String,
        eventId: String,
        scope: PhoneWriteScope,
        instanceBeginMs: Long?,
    ): LinkResult<Unit> {
        deleted += Triple(opKey, eventId, scope)
        return deleteResult
    }
}

class FakeSavedPlacesPort : SavedPlacesPort {
    var foundName: String? = null
    var foundPlace: com.bydmate.app.assistant.ports.SavedPlace? = null
    var findCalls = 0

    override suspend fun findSavedPlace(name: String): SavedPlaceOutcome {
        findCalls += 1
        val place = foundPlace
        return if (place != null && (foundName == null || place.name.contains(name, ignoreCase = true))) {
            SavedPlaceOutcome.Found(place)
        } else {
            SavedPlaceOutcome.NotFound
        }
    }

    override suspend fun listSavedPlaces(): com.bydmate.app.assistant.ports.SavedPlacesOutcome =
        com.bydmate.app.assistant.ports.SavedPlacesOutcome.Places(emptyList())

    override suspend fun lookupAddress(query: String): AddressLookupOutcome =
        AddressLookupOutcome.Candidates(emptyList(), "")
}

class FakeTravelTimePort : TravelTimePort {
    var outcome: TravelTimeOutcome = TravelTimeOutcome.Failure(
        com.bydmate.app.assistant.ports.PortFailure.FAILED,
    )
    val requests = mutableListOf<TravelTimeRequest>()

    override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome {
        requests += request
        return outcome
    }
}

/** A phone calendar fixture; only the given fields differ. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun phoneCalendar(
    calendarId: String = "cal-1",
    name: String = "Personal",
    accountName: String = "invented@example.invalid",
    accountType: String = "invented",
    writable: Boolean = true,
    visible: Boolean = true,
    primary: Boolean = true,
): PhoneCalendar = PhoneCalendar(
    calendarId = calendarId,
    name = name,
    accountName = accountName,
    accountType = accountType,
    writable = writable,
    visible = visible,
    primary = primary,
)

/** A phone event fixture with invented data; only the given fields differ. */
@Suppress("LongParameterList") // test factory: every field is a scenario knob
fun phoneEvent(
    eventId: String = "evt-1",
    calendarId: String = "cal-1",
    title: String = "Invented event",
    beginMs: Long,
    endMs: Long = beginMs + 3_600_000L,
    allDay: Boolean = false,
    location: String? = null,
    online: Boolean = false,
    status: PhoneEventStatus = PhoneEventStatus.CONFIRMED,
    selfStatus: PhoneSelfStatus = PhoneSelfStatus.ORGANIZER,
    organizer: PhoneOrganizer? = PhoneOrganizer(name = "The Driver", self = true),
    attendees: List<PhoneAttendee> = emptyList(),
    attendeeCount: Int = 0,
    recurring: Boolean = false,
    rrule: String? = null,
    kind: PhoneItemKind = PhoneItemKind.EVENT,
    notes: String? = null,
): PhoneEvent = PhoneEvent(
    eventId = eventId,
    calendarId = calendarId,
    title = title,
    beginMs = beginMs,
    endMs = endMs,
    allDay = allDay,
    location = location,
    online = online,
    status = status,
    selfStatus = selfStatus,
    organizer = organizer,
    attendees = attendees,
    attendeeCount = attendeeCount,
    recurring = recurring,
    rrule = rrule,
    availability = PhoneAvailability.BUSY,
    kind = kind,
    hasNotes = notes != null,
    notes = notes,
)

/**
 * Wiring for the calendar suites: a real [CalendarService] and [CalendarLeaveByResolver] over a
 * [FakeCalendarPort], a flow-driven cache mock and stubbed memory/places/travel ports. The phone
 * clock starts synced at [wallNow] in Europe/Amsterdam; tests move [wallNow] and re-sync.
 */
class CalendarHarness(
    /**
     * The settings the calendar service reads (detail levels, write calendar). Callers that
     * also drive a surrounding fixture pass their own instance so both sides read one
     * settings object, as production wires a single `AssistantSettings`.
     */
    val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()),
) {

    var wallNow: Long = T0
    val port = FakeCalendarPort()
    val clockSync = LinkClockSync(wallClock = { wallNow }, logWarn = {})

    val cacheEvents = MutableStateFlow<List<PhoneEvent>>(emptyList())
    val cacheCalendars = MutableStateFlow<List<PhoneCalendar>>(emptyList())
    val cacheUpdatedAt = MutableStateFlow(0L)
    var cacheRefreshResult = true

    val cache: LinkCalendarCache = mockk(relaxed = true) {
        every { events } returns cacheEvents
        every { calendars } returns cacheCalendars
        every { updatedAtMs } returns cacheUpdatedAt
        coEvery { refresh() } answers { cacheRefreshResult }
        every { requestRefresh() } returns Unit
    }

    val savedPlaces = FakeSavedPlacesPort()
    var memoryPlaceOutcome: PlaceSlotOutcome = PlaceSlotOutcome.NotSet
    val memory: MemoryPort = mockk(relaxed = true) {
        coEvery { placeSlot(any<String>()) } answers { memoryPlaceOutcome }
    }
    val travel = FakeTravelTimePort()

    var geocodeResult: com.bydmate.app.assistant.ports.AddressCandidate? = null

    /**
     * Multi-candidate geocode knob (W-10 CAL-10 / D-12 golden): when set, it replaces
     * [geocodeResult] and answers like the production `GeocodeChain.resolveConfident`
     * seam the leave-by resolver consumes — the single candidate only when it covers
     * every word of the query (a house-precision match for a house-number query, or a
     * named-venue match at [AddressPrecision.UNKNOWN]); several candidates, a
     * non-covering (other-town) candidate and a coordinate-less candidate answer null.
     * Null (the default) keeps every existing call site on [geocodeResult] unchanged.
     */
    var geocodeCandidates: List<AddressCandidate>? = null
    var geocodeCalls = 0

    /** Settings seam for the leave-by resolver: key and buffer stubbed separately. */
    val leaveBySettings: AssistantSettings = mockk(relaxed = true) {
        coEvery { googleMapsApiKey() } answers { if (mapsKeyPresent) "invented-key" else "" }
        every { calendarLeaveBufferMin() } returns 5
    }

    var mapsKeyPresent = false

    val leaveBy = CalendarLeaveByResolver(
        settings = leaveBySettings,
        savedPlaces = savedPlaces,
        memory = memory,
        travelTime = travel,
        resolveAddress = { text ->
            geocodeCalls += 1
            geocodeCandidates?.let { confidentSingle(text, it) } ?: geocodeResult
        },
        wallClock = { wallNow },
    )

    val service = CalendarService(
        port = port,
        cache = cache,
        settings = settings,
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.overLinkClockSync(clockSync),
        contentGate = mockk<LinkContentGate>(relaxed = true),
        leaveBy = leaveBy,
    )

    init {
        clockSync.onPhoneTime(wallNow, ZONE_ID)
    }

    /** Moves the phone clock to [phoneNowMs] (the wall clock stays at [wallNow]). */
    fun syncPhoneClock(phoneNowMs: Long) {
        clockSync.onPhoneTime(phoneNowMs, ZONE_ID)
    }

    /** The single confident candidate for [text] among [candidates], or null (D-12). */
    private fun confidentSingle(text: String, candidates: List<AddressCandidate>): AddressCandidate? {
        val single = candidates.singleOrNull() ?: return null
        if (single.lat == null || single.lon == null) return null
        if (!coversQuery(text, single.formatted)) return null
        val houseMatch = hasHouseNumber(text) && single.precision == AddressPrecision.HOUSE
        val venueMatch = single.precision == AddressPrecision.UNKNOWN
        return single.takeIf { houseMatch || venueMatch }
    }

    /** True when every word of [query] appears in [text] (lowercased, word by word). */
    private fun coversQuery(query: String, text: String): Boolean {
        val wanted = query.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }
        if (wanted.isEmpty()) return false
        val found = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }.toSet()
        return wanted.all { it in found }
    }

    companion object {
        const val ZONE_ID = "Europe/Amsterdam"

        /** Monday 2026-12-21 09:00 Europe/Amsterdam. */
        val T0: Long = java.time.ZonedDateTime.of(
            2026, 12, 21, 9, 0, 0, 0, java.time.ZoneId.of(ZONE_ID),
        ).toInstant().toEpochMilli()
    }
}
