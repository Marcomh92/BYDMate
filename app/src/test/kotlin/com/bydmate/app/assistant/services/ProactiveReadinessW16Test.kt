package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.fakes.FakePlaceSearchPort
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeRouteStatusPort
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.ReadEvent
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.signals.CarLocation
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.signals.ParkCause
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13LinkContactsHandle
import com.bydmate.app.assistant.testkit.P13LinkMessagesHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Contact
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Place
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-16 named readiness cases (plan `plans/assistant-v3-production-readiness-plan.md`):
 * PRO-01 (briefing waits for the phone; briefing off leaves one standalone leave alert;
 * a never-connecting phone still gets a short briefing after 60 s), PRO-03 (closing-in
 * and at-event suppression), PRO-04 (production-shaped nav facts with an empty
 * destination still run late), PRO-05 (production park causes only, at most one arrival
 * summary per drive), PRO-06 (coordinates, never a bare country; the real
 * [WeatherService]), PRO-10 (silent with no facts, factual with facts), PRO-13 (real
 * minutes left), PRO-15 (leave card with Navigate; running-late confirmation card with
 * recipient/app/text), PRO-18 (closed today), PRO-19 (no "enough charge" without
 * distance), the alert ledger surviving a mid-drive restart as hashes only, and a new
 * route not being judged by the previous route's arrival time.
 *
 * Logic verified: real [BriefingComposer]/[LeaveTimeMonitor]/[RunningLateMonitor]/
 * [TripCompanion]/[ProactiveAlertLedger]/[WeatherService] over the P13 testkit harnesses
 * and shared fakes on virtual time.
 * Bugs documented: none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProactiveReadinessW16Test {

    // ---------- Harnesses (copied in compact form from the per-monitor suites) ----------

    private class LeaveHarness {
        var now: Long = P13_T0
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLeave(true)
            setProactiveLeaveLeadMin(10)
        }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val store = EntityStore()
        var events: List<Entity.Event> = emptyList()
        val calendar = p13CalendarService(events = { events })
        val navStore = NavigationStateStore()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        var hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot()

        val monitor = LeaveTimeMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            calendarService = calendar,
            navStore = navStore,
            conversationStore = conversations,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { hubSnapshot },
        )

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        suspend fun startDrive(atMs: Long) {
            moveClockTo(atMs)
            engine.startDrive(atMs)
            monitor.onSignalEvent(CarSignalEvent.Start(atMs, firstDriveOfDay = false))
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }

        suspend fun tickMonitor(tick: com.bydmate.app.assistant.signals.CarSignalsTick) {
            monitor.onTick(tick)
            engine.pump()
        }

        suspend fun settled(atMs: Long, accepted: Boolean) {
            monitor.onBriefingSettled(atMs, accepted = accepted)
            engine.pump()
        }

        @Suppress("LongParameterList") // test factory: one knob per p13Event field the cases vary
        fun event(
            startMs: Long = p13At(9, 30),
            endMs: Long? = startMs + 1_800_000L,
            leaveByMs: Long? = p13At(9, 5),
            travelMin: Int? = 24,
            title: String = "Dentist",
            location: String? = "Dentist Practice 1",
            lat: Double? = 52.10,
            lon: Double? = 5.13,
        ): Entity.Event = p13Event(
            store = store,
            startMs = startMs,
            endMs = endMs,
            leaveByMs = leaveByMs,
            travelMin = travelMin,
            title = title,
            location = location,
            lat = lat,
            lon = lon,
        ).also { events = listOf(it) }

        fun atLocation(lat: Double, lon: Double) {
            val fix = CarLocation(latitude = lat, longitude = lon)
            feed.location = fix
            signals.update { it.copy(location = fix) }
        }
    }

    private class LateHarness(
        placeSearch: PlaceSearchPort? = null,
    ) {
        var now: Long = P13_T0
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLate(true)
            setProactiveLateMin(5)
        }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val store = EntityStore()
        var events: List<Entity.Event> = emptyList()
        val calendar = p13CalendarService(events = { events })
        val navStore = NavigationStateStore()
        val travelTime = P13TravelTimePort()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        val linkMessages = P13LinkMessagesHandle()
        val linkContacts = P13LinkContactsHandle()

        val monitor = RunningLateMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            calendarService = calendar,
            navStore = navStore,
            travelTime = travelTime,
            conversationStore = conversations,
            linkMessages = linkMessages.source,
            linkContacts = linkContacts.source,
            contactsPort = null,
            placeSearch = placeSearch,
            calendarCache = null,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
        )

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        suspend fun startDrive(atMs: Long = P13_T0) {
            moveClockTo(atMs)
            engine.startDrive(atMs)
            monitor.onSignalEvent(CarSignalEvent.Start(atMs, firstDriveOfDay = false))
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }

        suspend fun tickMonitor(tick: com.bydmate.app.assistant.signals.CarSignalsTick) {
            monitor.onTick(tick)
            engine.pump()
        }

        fun event(
            title: String = "Dentist",
            startMs: Long = p13At(9, 30),
            organizerName: String? = null,
            organizerIsDriver: Boolean = true,
            attendees: List<Entity.Attendee> = emptyList(),
        ): Entity.Event = p13Event(
            store = store,
            title = title,
            startMs = startMs,
            endMs = startMs + 3_600_000L,
            organizerName = organizerName,
            organizerIsDriver = organizerIsDriver,
            attendees = attendees,
        )

        fun seedContact(name: String, number: String): Entity.Contact {
            val conversation = conversations.acquire(markActivity = false)
            return p13Contact(conversation.entityStore, name, listOf(number))
        }

        fun assistantRouteTo(event: Entity.Event) {
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = event.location.orEmpty(),
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    destinationLat = event.lat,
                    destinationLon = event.lon,
                    sourceRef = eventKey(event),
                ),
            )
        }

        fun tick(etaSeconds: Int, destination: String = "Dentist Practice 1") = p13Tick(
            nav = NavSignals(
                guidanceActive = true,
                destination = destination,
                etaSeconds = etaSeconds,
            ),
        )
    }

    private class TripHarness {
        var now: Long = P13_T0
        var ema: Double = 20.0
        var live: TripCompanion.LiveTripValues? = null

        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
        }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val navStore = NavigationStateStore()
        val weather = FakeWeatherPort()
        val travelTime = P13TravelTimePort()
        val tripRepository: TripRepository = mockk<TripRepository> {
            coEvery { getEmaConsumption(any(), any()) } answers { ema }
        }
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store

        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            navStore = navStore,
            weather = weather,
            travelTime = travelTime,
            tripRepository = tripRepository,
            conversationStore = conversations,
            clock = { now },
            phrases = PhraseCatalog(),
            liveTrip = { live },
            zone = { P13_ZONE },
        )

        init {
            engine.startDrive(P13_T0)
        }

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }

        suspend fun tickRoute(tick: com.bydmate.app.assistant.signals.CarSignalsTick) {
            companion.onTick(tick)
            engine.pump()
        }

        suspend fun signalEvent(event: CarSignalEvent) {
            companion.onSignalEvent(event)
            engine.pump()
        }

        @Suppress("LongParameterList") // test factory: every field is a place scenario knob
        fun seedPlace(
            name: String = "Museum",
            lat: Double? = 52.10,
            lon: Double? = 5.13,
            hours: String? = null,
            openNow: Boolean? = null,
            closesAt: String? = null,
        ): Entity.Place {
            val conversation = conversations.acquire(markActivity = false)
            return p13Place(
                store = conversation.entityStore,
                name = name,
                lat = lat,
                lon = lon,
                hours = hours,
                openNow = openNow,
                closesAt = closesAt,
            )
        }

        fun routeTo(
            label: String = "Museum",
            lat: Double? = 52.10,
            lon: Double? = 5.13,
            startedAtMs: Long = P13_T0,
        ) {
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "google-maps",
                    destination = label,
                    waypoints = emptyList(),
                    startedAtMs = startedAtMs,
                    destinationLat = lat,
                    destinationLon = lon,
                ),
            )
        }

        fun tick(etaSeconds: Int = 3300, guiding: Boolean = true) =
            p13Tick(nav = NavSignals(guidanceActive = guiding, etaSeconds = etaSeconds))

        fun weatherReport(hourly: List<WeatherHour>) {
            weather.report = WeatherReport(
                location = "Amsterdam",
                now = Entity.WeatherNow(tempC = 10.0, text = "cloudy"),
                backend = "fake",
                hourly = hourly,
            )
        }

        fun hourAt(epochMs: Long, precipMm: Double? = null) = WeatherHour(
            time = "2026-12-21T10:00",
            epochMs = epochMs,
            tempC = 10.0,
            precipitationMm = precipMm,
        )

        suspend fun park(cause: ParkCause, driveMillis: Long = 600_000L, atMs: Long = now) {
            signals.update { it.copy(driveMillis = driveMillis) }
            signalEvent(CarSignalEvent.Park(atMs, cause))
        }
    }

    private class FakeReadiness(var paired: Boolean = true) : PhoneDataReadiness {
        val flow = MutableStateFlow(0L)
        override val calendarUpdatedAtMs: MutableStateFlow<Long> = flow
        override fun isPaired(): Boolean = paired
        override fun requestRefresh() = Unit
    }

    private class BriefingHarness(
        items: Set<BriefingItem> = BriefingItem.entries.toSet(),
        readiness: PhoneDataReadiness? = null,
    ) {
        val settings: AssistantSettings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveBriefing(ProactiveBriefing.FIRST_DRIVE)
            setProactiveBriefingItems(items)
        }
        var now: Long = p13At(9, 0)
        var ttsReady = true
        val signals = FakeCarSignals(
            CarSignals(
                atWallMs = now,
                powered = true,
                driveReady = true,
                socPercent = 78,
                location = CarLocation(latitude = 52.0, longitude = 5.0),
            ),
        )
        val weather = FakeWeatherPort(
            WeatherReport(
                location = "here",
                now = Entity.WeatherNow(tempC = 4.4, text = "cloudy"),
                forecast = listOf(
                    Entity.WeatherDay(date = "2026-12-21", text = "rain", minC = 1.0, maxC = 7.4),
                ),
                backend = "fake",
                hourly = listOf(
                    WeatherHour(
                        time = "2026-12-21T11:00",
                        epochMs = p13At(11, 0),
                        precipitationMm = 1.0,
                        weatherCode = 61,
                        text = "slight rain",
                    ),
                ),
            ),
        )
        val agendaStore = EntityStore()
        var agendaEvents: List<Entity.Event> = emptyList()
        var reminders: List<BriefingReminder> = emptyList()
        var unread: List<Entity.Thread> = emptyList()
        val submitted = mutableListOf<com.bydmate.app.assistant.initiative.Initiative>()
        var submitResult = true
        val withdrawn = mutableListOf<String>()
        var leaveSource: BriefingLeaveStartSource = BriefingLeaveStartSource.NONE
        val settled = mutableListOf<Pair<Long, Boolean>>()

        val sources = BriefingSources(
            weather = weather,
            agenda = BriefingAgendaSource { _, _, _ ->
                AgendaOutcome.Events(
                    events = agendaEvents.map { ReadEvent(it, trafficNow = false) },
                    total = agendaEvents.size,
                    notices = emptySet(),
                )
            },
            reminders = BriefingRemindersSource { _, _, _ -> reminders },
            unread = UnreadThreadsSource { unread },
            route = BriefingRoute(
                distance = BriefingRouteDistance { _, _ -> 10_000.0 },
                range = BriefingRangeCheck { km ->
                    RangeAssessor.RangeVerdict(
                        distanceKm = km.toInt(),
                        rangeKm = 312,
                        enough = true,
                        reserveKm = 300,
                        lowReserve = false,
                    )
                },
            ),
        )

        private val fixture = RunnerFixture(tools = realTools(FakePorts()))

        val composer = BriefingComposer(
            settings = settings,
            signals = signals,
            conversations = fixture.store,
            sources = sources,
            submit = { initiative -> submitted += initiative; submitResult },
            options = BriefingOptions(
                catalog = PhraseCatalog(),
                ttsReady = { ttsReady },
                clock = { now },
                zone = { P13_ZONE },
            ),
            withdraw = { withdrawn += it },
            phoneData = readiness,
        ).apply {
            setLeaveStartSource(
                object : BriefingLeaveStartSource {
                    override suspend fun contribution(
                        nowMs: Long,
                        entities: EntityStore,
                    ): BriefingLeaveStart? = leaveSource.contribution(nowMs, entities)

                    override fun onBriefingPending(startAtMs: Long) {
                        leaveSource.onBriefingPending(startAtMs)
                    }

                    override fun onBriefingSettled(startAtMs: Long, accepted: Boolean) {
                        settled += startAtMs to accepted
                        leaveSource.onBriefingSettled(startAtMs, accepted)
                    }
                },
            )
        }

        fun ownEvent(lat: Double? = 52.10, lon: Double? = 5.13): Entity.Event = p13Event(
            store = agendaStore,
            eventId = "evt-own",
            title = "Dentist",
            startMs = p13At(9, 30),
            endMs = p13At(10, 0),
            leaveByMs = p13At(9, 5),
            travelMin = 24,
            lat = lat,
            lon = lon,
        )
    }

    // ---------- PRO-01: the briefing waits for the phone (D-14) ----------

    @Test
    fun `PRO-01 briefing waits for the first phone refresh so the event is in it`() = runTest {
        val readiness = FakeReadiness()
        val h = BriefingHarness(readiness = readiness)
        h.agendaEvents = listOf(h.ownEvent())
        h.composer.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(p13At(9, 0), firstDriveOfDay = true))
        runCurrent()
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue("20 s in, the briefing must still wait for the phone", h.submitted.isEmpty())

        // The phone connects and delivers its first calendar refresh.
        readiness.flow.value = p13At(9, 0) + 20_000
        runCurrent()

        val initiative = h.submitted.single()
        assertTrue(
            "the event that arrived with the phone belongs in the briefing",
            initiative.triggerText.contains("Dentist"),
        )
    }

    @Test
    fun `PRO-01 phone never connects gives a short briefing after 60 seconds`() = runTest {
        val readiness = FakeReadiness()
        val h = BriefingHarness(readiness = readiness)
        h.composer.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(p13At(9, 0), firstDriveOfDay = true))
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertTrue("before the 60 s cap the briefing still waits", h.submitted.isEmpty())

        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(1, h.submitted.size)
        assertTrue(
            "the timed-out briefing uses the facts it has (weather)",
            h.submitted.single().text.contains("cloudy"),
        )
    }

    @Test
    fun `PRO-01 briefing off leaves the standalone leave alert spoken exactly once`() = runTest {
        val h = LeaveHarness()
        h.event()
        h.startDrive(P13_T0)

        h.settled(P13_T0, accepted = false)
        h.settled(P13_T0, accepted = false)

        val delivered = h.delivered()
        assertEquals(1, delivered.size)
        assertEquals(InitiativeKind.LEAVE_TIME, delivered.single().kind)
    }

    // ---------- PRO-10: no facts, silent; facts, used ----------

    @Test
    fun `PRO-10 without network or facts the briefing stays silent and does not count`() = runTest {
        val h = BriefingHarness(items = setOf(BriefingItem.WEATHER, BriefingItem.AGENDA))
        h.weather.failure = PortFailure.FAILED
        h.composer.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(p13At(9, 0), firstDriveOfDay = true))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue("an empty facts briefing must not be spoken", h.submitted.isEmpty())
        assertEquals(listOf(p13At(9, 0) to false), h.settled)
    }

    @Test
    fun `PRO-10 with facts the template text carries the facts it has`() = runTest {
        val h = BriefingHarness()
        h.composer.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(p13At(9, 0), firstDriveOfDay = true))
        runCurrent()

        val text = h.submitted.single().text
        assertTrue(text.startsWith("Here is your briefing."))
        assertTrue("the weather fact is in the fallback text", text.contains("cloudy"))
    }

    // ---------- PRO-19: no charge verdict without a distance ----------

    @Test
    fun `PRO-19 no enough-charge verdict when the appointment distance is unknown`() = runTest {
        val h = BriefingHarness()
        h.agendaEvents = listOf(h.ownEvent(lat = null, lon = null))
        h.composer.start(backgroundScope)
        runCurrent()

        h.signals.publish(CarSignalEvent.Start(p13At(9, 0), firstDriveOfDay = true))
        runCurrent()

        val initiative = h.submitted.single()
        val batteryLines = initiative.triggerText.lineSequence()
            .filter { it.startsWith("battery:") }
            .toList()
        assertTrue("the battery line exists", batteryLines.isNotEmpty())
        assertTrue(
            "no verdict without a located distance: $batteryLines",
            batteryLines.none { it.contains("enough", ignoreCase = true) },
        )
        assertFalse(initiative.text.contains("enough", ignoreCase = true))
    }

    // ---------- PRO-03: closing-in and at-event suppression ----------

    @Test
    fun `PRO-03 leave alert is suppressed while the car is closing in on the event`() = runTest {
        val h = LeaveHarness()
        h.event(
            startMs = p13At(10, 0),
            endMs = p13At(11, 0),
            leaveByMs = p13At(9, 20),
            travelMin = 30,
        )
        h.startDrive(P13_T0)

        // 09:09, ~2.2 km away: before the lead window, only the distance is recorded.
        h.moveClockTo(p13At(9, 9))
        h.atLocation(52.120, 5.13)
        h.tickMonitor(p13Tick().copy(measuredAtElapsedMs = 0L))

        // 90 s later, inside the lead window and ~330 m closer.
        h.moveClockTo(p13At(9, 10) + 30_000L)
        h.atLocation(52.117, 5.13)
        h.tickMonitor(p13Tick().copy(measuredAtElapsedMs = 90_000L))

        assertTrue("closing in on the event: no leave alert", h.delivered().isEmpty())
    }

    @Test
    fun `PRO-03 leave alert is suppressed when the car is already at the event`() = runTest {
        val h = LeaveHarness()
        h.event(
            startMs = p13At(10, 0),
            endMs = p13At(11, 0),
            leaveByMs = p13At(9, 20),
            travelMin = 30,
        )
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 21))
        h.atLocation(52.10, 5.13)
        h.tickMonitor(p13Tick(location = CarLocation(latitude = 52.10, longitude = 5.13)))

        assertTrue(h.delivered().isEmpty())
    }

    // ---------- PRO-13: real minutes left ----------

    @Test
    fun `PRO-13 the lead alert says the real minutes left not the setting`() = runTest {
        val h = LeaveHarness()
        // Supported lead values are [5, 10, 15, 20]; 20 puts the trigger at 09:00 for the 09:20
        // leave-by, so the 09:05 tick is due with 15 real minutes left.
        h.settings.setProactiveLeaveLeadMin(20)
        h.event(startMs = p13At(9, 30), leaveByMs = p13At(9, 20), travelMin = 24)
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 5))
        h.tickMonitor(p13Tick())

        val text = h.delivered().single().text
        assertTrue("15 real minutes left, got: $text", text.contains("Leave in 15 minutes"))
        assertFalse("the 20-minute setting must not be spoken", text.contains("20 minutes"))
    }

    // ---------- PRO-15: cards ----------

    @Test
    fun `PRO-15 the leave alert carries a card with a Navigate button`() = runTest {
        val h = LeaveHarness()
        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick())

        val initiative = h.delivered().single()
        val card = initiative.card as? InfoCard
        assertNotNull("leave alerts get a card", card)
        assertTrue(
            "the card button navigates to this event",
            card!!.buttons.any { it.say.startsWith("Navigate") && it.say.contains(event.ref.value) },
        )
    }

    @Test
    fun `PRO-15 the running-late card names recipient app and text`() = runTest {
        val h = LateHarness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(
            listOf(
                PhoneRoute(
                    threadId = "thread-9",
                    app = "whatsapp",
                    appLabel = "WhatsApp",
                    kind = PhoneRouteKind.SAVED,
                    match = PhoneRouteMatch.NAME,
                    ageMin = 12,
                ),
            ),
        )
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        val card = initiative.card as? ConfirmationCard
        assertNotNull("the late message gets a confirmation card", card)
        val targetLine = card!!.targetLine.orEmpty()
        assertTrue("recipient on the card: $targetLine", targetLine.contains("Jan"))
        assertTrue("app on the card: $targetLine", targetLine.contains("WhatsApp"))
        assertTrue(
            "message text on the card: $targetLine",
            targetLine.contains("I'll be about 10 minutes late."),
        )
    }

    // ---------- IOP-02: running-late reminder numbers are cleaned ----------

    @Test
    fun `IOP-02 running late routes and texts the recipient by the cleaned number`() = runTest {
        val h = LateHarness()
        // A pasted contact number: non-breaking space (U+00A0) and a direction mark (U+200E).
        val pasted = "+31" + 0xA0.toChar() + "6-1234" + 0x200E.toChar() + "5678"
        h.seedContact("Jan", pasted)
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(emptyList())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        assertEquals(
            "the route lookup sees only the cleaned request number",
            listOf("Jan" to listOf("+31612345678")),
            h.linkMessages.routesCalls,
        )
        val initiative = h.delivered().single()
        assertEquals("the SMS fallback plan is registered for the cleaned number", "x1", initiative.offer?.proposalRef)
        assertTrue(initiative.triggerText.contains("as a text message"))
    }

    @Test
    fun `IOP-02 running late drops an unusable recipient number instead of texting it`() = runTest {
        val h = LateHarness()
        h.seedContact("Jan", "not-a-number")
        val event = h.event(organizerName = "Jan", organizerIsDriver = false)
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(emptyList())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        assertEquals(
            "no valid request number reaches the route lookup",
            listOf("Jan" to null),
            h.linkMessages.routesCalls,
        )
        val initiative = h.delivered().single()
        assertNull("no SMS plan for an invalid number", initiative.offer)
        assertTrue(
            "the call offer is the fallback instead: ${initiative.text}",
            initiative.text.contains("Want me to call them?"),
        )
    }

    // ---------- PRO-14: who gets the late message / call offer ----------

    @Test
    fun `PRO-14 two attendees get no message offer and no card`() = runTest {
        val h = LateHarness()
        h.seedContact("Jan", "+31612345678")
        h.seedContact("Piet", "+31687654321")
        val event = h.event(
            organizerIsDriver = true,
            attendees = listOf(Entity.Attendee("Jan"), Entity.Attendee("Piet")),
        )
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(
            listOf(
                PhoneRoute(
                    threadId = "thread-9",
                    app = "whatsapp",
                    appLabel = "WhatsApp",
                    kind = PhoneRouteKind.SAVED,
                    match = PhoneRouteMatch.NAME,
                    ageMin = 12,
                ),
            ),
        )
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.RUNNING_LATE, initiative.kind)
        assertNull("never a random attendee from a larger list (PRO-14)", initiative.offer)
        assertNull("no message confirmation card without a chosen recipient", initiative.card)
        assertFalse(initiative.text.contains("Want me to call them?"))
        assertTrue("no recipient was ever routed to", h.linkMessages.routesCalls.isEmpty())
    }

    @Test
    fun `PRO-14 an ambiguous place match gets no call offer`() = runTest {
        val h = LateHarness(
            placeSearch = FakePlaceSearchPort(
                records = listOf(
                    PlaceRecord(name = "Dentist Practice 1 Noord", phone = "+31201"),
                    PlaceRecord(name = "Dentist Practice 1 Zuid", phone = "+31202"),
                ),
            ),
        )
        h.events = listOf(h.event())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertFalse("two candidate places: no call is offered", initiative.text.contains("Want me to call them?"))
        assertFalse(initiative.triggerText.contains("Offer to call"))
    }

    @Test
    fun `PRO-14 one unambiguous place offers a call with the exact name and phone`() = runTest {
        val h = LateHarness(
            placeSearch = FakePlaceSearchPort(
                records = listOf(PlaceRecord(name = "Dentist Practice 1", phone = "+31201234567")),
            ),
        )
        h.events = listOf(h.event())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        assertTrue(
            "the call is offered: ${initiative.text}",
            initiative.text.contains("Want me to call them?"),
        )
        assertTrue(
            "trigger names the exact place and phone: ${initiative.triggerText}",
            initiative.triggerText.contains("Offer to call Dentist Practice 1 at +31201234567"),
        )
    }

    @Test
    fun `PRO-14 the only other attendee gets the late message when the driver organizes`() = runTest {
        val h = LateHarness()
        h.seedContact("Jan", "+31612345678")
        val event = h.event(
            organizerIsDriver = true,
            attendees = listOf(Entity.Attendee("Jan")),
        )
        h.events = listOf(event)
        h.assistantRouteTo(event)
        h.linkMessages.routesResult = LinkResult.Ok(
            listOf(
                PhoneRoute(
                    threadId = "thread-9",
                    app = "whatsapp",
                    appLabel = "WhatsApp",
                    kind = PhoneRouteKind.SAVED,
                    match = PhoneRouteMatch.NAME,
                    ageMin = 12,
                ),
            ),
        )
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        val initiative = h.delivered().single()
        val card = initiative.card as? ConfirmationCard
        assertNotNull("the sole attendee is the one chosen recipient (PRO-14)", card)
        val targetLine = card!!.targetLine.orEmpty()
        assertTrue("recipient on the card: $targetLine", targetLine.contains("Jan"))
        assertTrue("app on the card: $targetLine", targetLine.contains("WhatsApp"))
    }

    @Test
    fun `PRO-14 an unrelated business from the place search gets no call offer`() = runTest {
        // A backend that answers with an unrelated business anyway: the monitor's own
        // confident-match rule (not the backend's filtering) must reject it.
        val queries = mutableListOf<String>()
        val unrelatedOnly = object : PlaceSearchPort {
            override suspend fun search(request: PlaceSearchRequest): PlaceSearchOutcome {
                queries += request.query
                return PlaceSearchOutcome.Matches(
                    places = listOf(
                        PlaceRecord(name = "Bakery Central", address = "Other Street 9", phone = "+31209998877"),
                    ),
                    totalFound = 1,
                    backend = "fake-places",
                )
            }

            override suspend fun details(request: PlaceDetailsRequest): PlaceDetailsOutcome =
                PlaceDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        }
        val h = LateHarness(placeSearch = unrelatedOnly)
        h.events = listOf(h.event())
        h.startDrive()

        h.tickMonitor(h.tick(etaSeconds = 2400))

        assertEquals(listOf("Dentist Practice 1"), queries)
        val initiative = h.delivered().single()
        assertFalse(
            "an unrelated business is never offered as the call target (PRO-14)",
            initiative.text.contains("Want me to call them?"),
        )
        assertFalse(initiative.triggerText.contains("Offer to call"))
        assertFalse(initiative.triggerText.contains("Bakery Central"))
    }

    // ---------- PRO-03: pre-speech re-check ----------

    @Test
    fun `PRO-03 a held leave alert is re-checked before speech and drops at the destination`() = runTest {
        val h = LeaveHarness()
        val event = h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.startDrive(P13_T0)

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick())
        assertTrue("the voice session holds the alert, nothing spoken yet", h.delivered().isEmpty())

        val pending = h.engine.engine.pendingSnapshot().single()
        assertEquals(event.ref.value, pending.triggerAttributes["event"])
        assertTrue("still valid while away from the event", pending.isStillValid?.invoke() == true)

        h.atLocation(52.10, 5.13)
        assertFalse(
            "arriving at the destination suppresses the pending alert before speech (PRO-03)",
            pending.isStillValid?.invoke() == true,
        )
    }

    @Test
    fun `PRO-03 a held leave alert re-checked before speech drops while closing in`() = runTest {
        val h = LeaveHarness()
        h.event(startMs = p13At(10, 0), leaveByMs = p13At(9, 20), travelMin = 30)
        h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        h.startDrive(P13_T0)

        // First sighting ~2.2 km away only records the distance; the due tick at the
        // same spot creates the (held) alert while still valid.
        h.atLocation(52.120, 5.13)
        h.tickMonitor(p13Tick().copy(measuredAtElapsedMs = 0L))
        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(p13Tick().copy(measuredAtElapsedMs = 600_000L))
        assertTrue("the voice session holds the alert, nothing spoken yet", h.delivered().isEmpty())

        val pending = h.engine.engine.pendingSnapshot().single()
        assertTrue("still valid while stationary away from the event", pending.isStillValid?.invoke() == true)

        // Driving closer while the alert is held: the pre-speech re-check must drop it
        // on the closing-in branch, not only once the car arrives.
        h.atLocation(52.117, 5.13)
        h.moveClockTo(p13At(9, 11))
        h.tickMonitor(p13Tick().copy(measuredAtElapsedMs = 660_000L))

        assertFalse(
            "closing in on the destination suppresses the held alert before speech (PRO-03)",
            pending.isStillValid?.invoke() == true,
        )
        assertTrue(h.delivered().isEmpty())
    }

    // ---------- PRO-04: production-shaped nav facts ----------

    @Test
    fun `PRO-04 running late works with production nav facts and an empty destination`() = runTest {
        val h = LateHarness()
        h.events = listOf(h.event())
        h.startDrive()

        // Exactly what an external navigator delivers: guidance active, an ETA and the remaining
        // distance, but no destination string at all (no assistant route in the store either).
        // The car closes in on the appointment from ~6.7 km to ~4.4 km over two minutes.
        suspend fun drive(elapsedMs: Long, carLat: Double, routeMeters: Int) {
            val fix = CarLocation(latitude = carLat, longitude = 5.13)
            h.feed.location = fix
            h.signals.update { it.copy(location = fix) }
            h.moveClockTo(P13_T0 + elapsedMs)
            val nav = NavSignals(guidanceActive = true, etaSeconds = 2400, totalDistanceMeters = routeMeters)
            h.tickMonitor(p13Tick(nav = nav).copy(measuredAtElapsedMs = elapsedMs))
        }
        drive(elapsedMs = 0L, carLat = 52.16, routeMeters = 7_500)
        drive(elapsedMs = 120_000L, carLat = 52.14, routeMeters = 5_000)

        val delivered = h.delivered()
        assertEquals(1, delivered.size)
        assertEquals(InitiativeKind.RUNNING_LATE, delivered.single().kind)
    }

    /** A Maps route by destination text without an ETA, so the monitor has to ask for one. */
    private fun etaLessTick(totalDistanceMeters: Int) = p13Tick(
        nav = NavSignals(
            guidanceActive = true,
            destination = "Dentist Practice 1",
            etaSeconds = 0,
            totalDistanceMeters = totalDistanceMeters,
        ),
    )

    @Test
    fun `new route is not judged by the previous routes arrival time`() = runTest {
        for (isNewRoute in listOf(false, true)) {
            val h = LateHarness()
            h.travelTime.minutes = 38
            h.events = listOf(h.event())
            h.settings.setProactiveLateMin(10)
            h.startDrive()
            h.tickMonitor(etaLessTick(totalDistanceMeters = 10_000))
            assertTrue("8 minutes late is under the threshold", h.delivered().isEmpty())

            // The threshold drops; only the estimate of the same route may now raise the alert.
            h.settings.setProactiveLateMin(5)
            h.moveClockTo(p13At(9, 2))
            h.tickMonitor(etaLessTick(totalDistanceMeters = if (isNewRoute) 60_000 else 10_000))

            assertEquals("new route = $isNewRoute", if (isNewRoute) 0 else 1, h.delivered().size)
        }
    }

    @Test
    fun `L3 reroutes do not bypass the one traffic request per ten minutes`() = runTest {
        val h = LateHarness()
        h.travelTime.minutes = 20
        h.events = listOf(h.event())
        h.startDrive()
        h.tickMonitor(etaLessTick(totalDistanceMeters = 10_000))
        assertEquals(1, h.travelTime.requests.size)

        h.moveClockTo(p13At(9, 2))
        h.tickMonitor(etaLessTick(totalDistanceMeters = 60_000))
        assertEquals("a reroute inside ten minutes asks nothing", 1, h.travelTime.requests.size)

        h.moveClockTo(p13At(9, 10))
        h.tickMonitor(etaLessTick(totalDistanceMeters = 60_000))
        assertEquals(2, h.travelTime.requests.size)
    }

    @Test
    fun `L10 a late second clear of the same drive keeps the marks made since`() {
        val ledger = ProactiveAlertLedger(FakeSharedPreferences())
        ledger.markAlerted("leave:START:previous-drive")

        ledger.clearDrive(100L)
        assertFalse(ledger.wasAlerted("leave:START:previous-drive"))
        ledger.markAlerted("leave:START:this-drive")

        ledger.clearDrive(100L)
        assertTrue("a second service starting the same drive", ledger.wasAlerted("leave:START:this-drive"))

        ledger.clearDrive(200L)
        assertFalse(ledger.wasAlerted("leave:START:this-drive"))
    }

    // ---------- Ledger: restart mid-drive does not repeat alerts ----------

    @Test
    fun `alerts given this drive are not repeated after a restart and only hashes are stored`() {
        val prefs = FakeSharedPreferences()
        val key = "leave:lead:evt-1 Dentist"

        ProactiveAlertLedger(prefs).markAlerted(key)

        // A fresh ledger over the same prefs (app restart mid-drive) remembers.
        assertTrue(ProactiveAlertLedger(prefs).wasAlerted(key))
        assertFalse(ProactiveAlertLedger(prefs).wasAlerted("leave:lead:evt-2 Other"))

        val stored = prefs.values.values.joinToString(" ") { it.toString() }
        assertFalse("only a hash is kept, never the key: $stored", stored.contains("Dentist"))
        assertFalse(stored.contains("leave:lead"))

        val ledger = ProactiveAlertLedger(prefs)
        ledger.clearDrive()
        assertFalse(ledger.wasAlerted(key))
    }

    // ---------- PRO-05: park causes and once-per-drive arrival ----------

    @Test
    fun `PRO-05 arrival announcement reacts to a park cause only and at most once per drive`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveArrivalSummary(true)
        // 4.0 kWh over 25 km is 16 kWh/100km against the harness EMA of 20: a 20% deviation, so
        // the production percent > 0 rule admits the summary (5.0 kWh would be exactly the EMA).
        h.live = TripCompanion.LiveTripValues(distanceKm = 25.0, kwhConsumed = 4.0, sessionStartedAtMs = P13_T0, wholeSession = true)

        // A plain arrival signal is not a park the driver can hear about.
        h.signalEvent(
            CarSignalEvent.Arrival(atMs = P13_T0 + 60_000, afterRoute = true, destination = "Museum"),
        )
        assertTrue(h.delivered().isEmpty())

        // Production park moment (D-15): gear P / ignition off while the drive qualifies.
        h.park(ParkCause.IGNITION_OFF, atMs = P13_T0 + 120_000)
        assertEquals(1, h.delivered().count { it.kind == InitiativeKind.ARRIVAL_SUMMARY })

        // A second park cause in the same drive does not repeat it.
        h.park(ParkCause.PARK_HELD, atMs = P13_T0 + 180_000)
        assertEquals(1, h.delivered().count { it.kind == InitiativeKind.ARRIVAL_SUMMARY })
    }

    // ---------- PRO-18: closed today ----------

    @Test
    fun `PRO-18 a place closed today warns in words`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(name = "Museum", openNow = false, closesAt = null, hours = null)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 3300))

        val initiative = h.delivered().single { it.kind == InitiativeKind.CLOSING_TIME }
        assertEquals(
            PhraseCatalog().closedToday(VoiceLanguage.EN, "Museum"),
            initiative.text,
        )
    }

    // ---------- PRO-06: coordinates, never a bare country ----------

    @Test
    fun `PRO-06 destination weather asks by coordinates with the place label`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveWeather(true)
        h.weatherReport(listOf(h.hourAt(epochMs = P13_T0 + 55 * 60_000L, precipMm = 3.0)))
        h.routeTo(label = "Museum · Damrak 1, Amsterdam, Netherlands", lat = 52.10, lon = 5.13)

        h.tickRoute(h.tick(etaSeconds = 3300))

        val request = h.weather.requests.single()
        assertEquals(52.10, request.latitude)
        assertEquals(5.13, request.longitude)
        assertEquals("Museum · Damrak 1, Amsterdam, Netherlands", request.locationName)
    }

    private class WeatherReadinessFixture {
        val client = mockk<WeatherClient>()
        val location = FakeLocationPort()
        val routeStatus = FakeRouteStatusPort()
        val memory = FakeMemoryPort()
        val savedPlaces = mockk<SavedPlacesPort>()
        val places = mockk<PlaceRepository>()
        val settings = mockk<AssistantSettings>()
        val service = WeatherService(
            WeatherSources(client, location, routeStatus, memory, savedPlaces, places, settings),
        )

        var forecastLat: Double? = null
        var forecastLon: Double? = null
        val geocodeQueries = mutableListOf<String>()

        init {
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
            coEvery { places.getAllSnapshot() } returns emptyList()
            service.nowMs = { P13_T0 }
            coEvery { client.forecast(any(), any(), any()) } coAnswers {
                forecastLat = firstArg()
                forecastLon = secondArg()
                Result.success(forecastJson())
            }
            coEvery { client.geocode(any(), any()) } coAnswers {
                geocodeQueries += firstArg<String>()
                Result.failure(IOException("geocoder down"))
            }
            coEvery { savedPlaces.findSavedPlace(any()) } returns SavedPlaceOutcome.NotFound
        }

        fun forecastJson(): String = """
            {"now":{"temp_c":7.5,"text":"overcast","feels_c":6.0,"wind_ms":4.2,"humidity":81,"precip_prob":20},
             "days":[{"date":"2026-12-21","text":"today weather","min_c":5.0,"max_c":9.0,"precip_prob":20}]}
        """.trimIndent()
    }

    @Test
    fun `PRO-06 real WeatherService uses explicit coordinates and strips a bare country name`() = runTest {
        val f = WeatherReadinessFixture()

        val outcome = f.service.report(
            WeatherRequest(where = "destination", latitude = 52.10, longitude = 5.13, locationName = "Netherlands"),
        )

        val found = outcome as WeatherOutcome.Found
        assertEquals(52.10, f.forecastLat)
        assertEquals(5.13, f.forecastLon)
        assertFalse(
            "the report place must never be the bare country",
            found.report.location.equals("Netherlands", ignoreCase = true),
        )
        assertTrue("coordinates skip the geocoder entirely", f.geocodeQueries.isEmpty())
    }

    @Test
    fun `PRO-06 real WeatherService never geocodes the bare country tail of a route label`() = runTest {
        val f = WeatherReadinessFixture()
        f.routeStatus.showRoute(
            ActiveRoute(destination = "Museum · Damrak 1, Amsterdam, Netherlands", currentTarget = null),
        )

        val outcome = f.service.report(WeatherRequest(where = "destination"))

        assertTrue(outcome is WeatherOutcome.Failure)
        assertTrue("the full label is tried first", f.geocodeQueries.isNotEmpty())
        assertFalse(
            "no geocode query may be the bare country: ${f.geocodeQueries}",
            f.geocodeQueries.any { it.trim().equals("Netherlands", ignoreCase = true) },
        )
    }
}
