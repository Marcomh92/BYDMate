package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.signals.ParkCause
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13Place
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P13-U3 trip companion (plan Section 4.9.4, S63/S66/S67/S68): the break-reminder latch and
 * re-arm, closing-time cases (open-now, closed-now, pre-opening, overnight, 24:00), destination
 * weather thresholds around the arrival hour, and the arrival summary against the EMA average.
 */
class TripCompanionTest {

    private class Harness {
        var now: Long = P13_T0
        var ema: Double = 20.0
        var emaThrows: Boolean = false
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
            coEvery { getEmaConsumption(any(), any()) } answers {
                if (emaThrows) throw IOException("db gone") else ema
            }
        }
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        var hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot()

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
            navSnapshot = { hubSnapshot },
        )

        /** Runs the route start with a voice session holding the notice, and returns that notice. */
        suspend fun heldRouteNotice(): Initiative {
            engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
            tickRoute(tick())
            return engine.engine.pendingSnapshot().single()
        }

        init {
            engine.startDrive(P13_T0)
        }

        fun moveClockTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }

        suspend fun carSignals(sig: CarSignals) {
            companion.onCarSignals(sig)
            engine.pump()
        }

        suspend fun tickRoute(tick: com.bydmate.app.assistant.signals.CarSignalsTick) {
            companion.onTick(tick)
            engine.pump()
        }

        suspend fun signalEvent(event: CarSignalEvent) {
            companion.onSignalEvent(event)
            engine.pump()
        }

        @Suppress("LongParameterList") // test factory: every field is a scenario knob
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

        fun hourAt(
            epochMs: Long,
            code: Int? = null,
            tempC: Double? = 10.0,
            precipMm: Double? = null,
            gustMs: Double? = null,
        ) = WeatherHour(
            time = "2026-12-21T10:00",
            epochMs = epochMs,
            tempC = tempC,
            precipitationMm = precipMm,
            weatherCode = code,
            gustMs = gustMs,
        )

        suspend fun park(driveMillis: Long, atMs: Long = now) {
            signals.update { it.copy(driveMillis = driveMillis) }
            signalEvent(CarSignalEvent.Park(atMs, ParkCause.DRIVER_SEATBELT_UNBUCKLED))
        }
    }

    // --- D9: a held route notice dies with its route ---

    @Test
    fun `D9 closing time closed today and weather notices are invalid once the route is replaced or ended`() = runTest {
        suspend fun case(name: String, arrange: Harness.() -> Unit) {
            val h = Harness()
            h.arrange()
            h.routeTo()
            val notice = h.heldRouteNotice()
            assertEquals("$name while on the route", true, notice.isStillValid?.invoke())

            h.routeTo(label = "Station", startedAtMs = P13_T0 + 1_000L)
            assertEquals("$name after a new route", false, notice.isStillValid?.invoke())

            h.navStore.clear()
            assertEquals("$name after the route ended", false, notice.isStillValid?.invoke())
        }

        case("closing time") {
            settings.setProactiveClosing(true)
            seedPlace(openNow = true, closesAt = "09:30")
        }
        case("closed today") {
            settings.setProactiveClosing(true)
            seedPlace(openNow = false)
        }
        case("destination weather") {
            settings.setProactiveWeather(true)
            weatherReport(listOf(hourAt(epochMs = P13_T0 + 55 * 60_000L, code = 65, precipMm = 8.0)))
        }
    }

    // --- M5: the previous route's arrival time is not this route's ---

    @Test
    fun `M5 an eta reported before the route started is replaced by a traffic estimate`() = runTest {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.weatherReport(listOf(h.hourAt(epochMs = P13_T0 + 55 * 60_000L, code = 65, precipMm = 8.0)))
        h.routeTo()
        h.hubSnapshot = com.bydmate.app.navdata.NavGuidanceHub.Snapshot(active = true, lastUpdateMs = P13_T0 - 1)
        h.travelTime.minutes = 55

        // One minute left on the old route would be too short a trip for a weather notice.
        h.tickRoute(h.tick(etaSeconds = 60))

        assertEquals(1, h.travelTime.requests.size)
        assertEquals(InitiativeKind.DESTINATION_WEATHER, h.delivered().single().kind)
    }

    // --- L1: a stop without coordinates keeps its own name ---

    @Test
    fun `L1 weather for a stop without coordinates asks for that stop by name`() = runTest {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.navStore.set(
            NavigationStateStore.Route(
                providerId = "google-maps",
                destination = "Museum",
                waypoints = emptyList(),
                startedAtMs = P13_T0,
                destinationLat = 52.10,
                destinationLon = 5.13,
                currentTarget = NavigationStateStore.RouteTarget(label = "Utrecht", routingText = "Utrecht"),
            ),
        )

        h.tickRoute(h.tick())

        val request = h.weather.requests.single()
        assertEquals("Utrecht", request.locationName)
        assertNull("never the final destination's coordinates", request.latitude)
        assertNull(request.longitude)
    }

    // --- Break reminder ---

    @Test
    fun `break fires once at the threshold with a question offer`() = runTest {
        val h = Harness()
        h.settings.setProactiveBreak(true)
        h.settings.setProactiveBreakHours(2f)

        h.carSignals(CarSignals(driveMillis = 7_200_000L - 1))
        assertTrue(h.delivered().isEmpty())

        h.carSignals(CarSignals(driveMillis = 7_200_000L))
        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.BREAK, initiative.kind)
        assertEquals("break:0", initiative.dedupeKey)
        assertEquals("You've been driving for 2 hours. Time for a break? I can find a stop.", initiative.text)
        assertEquals(initiative.text, initiative.offer?.question)
        assertTrue("break offer opens the question window", initiative.asksQuestion)

        h.carSignals(CarSignals(driveMillis = 10_800_000L))
        assertEquals("latched: no second reminder in the same crossing", 1, h.delivered().size)
    }

    @Test
    fun `break re-arms after the drive clock drops below the threshold`() = runTest {
        val h = Harness()
        h.settings.setProactiveBreak(true)
        h.settings.setProactiveBreakHours(2f)

        h.carSignals(CarSignals(driveMillis = 7_200_000L))
        h.engine.engine.onQuestionWindowClosed()
        h.carSignals(CarSignals(driveMillis = 0L))
        // Production gap (the harness default): the re-armed break is a different P2 alert,
        // so D-3 holds it until the gap after the first break ends. Advance past the gap
        // (both clocks) so the re-armed reminder can deliver.
        h.moveClockTo(h.now + AssistantSettings.DEFAULT_PROACTIVE_GAP_MIN * 60_000L)
        h.carSignals(CarSignals(driveMillis = 7_200_000L))

        assertEquals(2, h.delivered().size)
        assertEquals("break:1", h.delivered()[1].dedupeKey)
    }

    @Test
    fun `fractional break hours fill the template with the decimal`() = runTest {
        val h = Harness()
        h.settings.setProactiveBreak(true)
        h.settings.setProactiveBreakHours(2.5f)

        h.carSignals(CarSignals(driveMillis = 9_000_000L))

        assertTrue(h.delivered().single().text.contains("2.5 hours"))
    }

    @Test
    fun `disabled break never fires`() = runTest {
        val h = Harness()
        h.carSignals(CarSignals(driveMillis = 18_000_000L))
        assertTrue(h.delivered().isEmpty())
    }

    // --- Closing time ---

    @Test
    fun `closing warning fires within ten minutes of arrival`() = runTest {
        val h = Harness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(closesAt = "10:00", openNow = true)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 3300))

        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.CLOSING_TIME, initiative.kind)
        assertEquals(
            "Heads-up: Museum closes at 10:00; you'll get there at 09:55.",
            initiative.text,
        )
    }

    @Test
    fun `closing warning is silent eleven minutes before closing`() = runTest {
        val h = Harness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(closesAt = "10:00", openNow = true)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 2940))

        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `closing warning fires exactly ten minutes before closing`() = runTest {
        val h = Harness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(closesAt = "10:00", openNow = true)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 3000))

        assertEquals(1, h.delivered().size)
        assertTrue(h.delivered().single().text.contains("closes at 10:00"))
    }

    @Test
    fun `place closed for the rest of the day counts as after closing`() = runTest {
        val h = Harness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(closesAt = "08:00", openNow = false)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 3300))

        val initiative = h.delivered().single()
        assertTrue(initiative.text.contains("closes at 08:00"))
    }

    @Test
    fun `pre-opening place is checked against the next closing`() = runTest {
        val silent = Harness()
        silent.settings.setProactiveClosing(true)
        silent.seedPlace(hours = "08:00-09:00, 11:00-12:00")
        silent.routeTo()
        silent.tickRoute(silent.tick(etaSeconds = 3300))
        assertTrue("arrival before the next closing stays silent", silent.delivered().isEmpty())

        val due = Harness()
        due.settings.setProactiveClosing(true)
        due.seedPlace(hours = "08:00-09:00, 11:00-12:00")
        due.routeTo()
        due.tickRoute(due.tick(etaSeconds = 10_500))
        val initiative = due.delivered().single()
        assertTrue(initiative.text.contains("closes at 12:00"))
        assertTrue(initiative.text.contains("11:55"))
    }

    @Test
    fun `overnight closing resolves to the next day`() = runTest {
        val silent = Harness()
        silent.settings.setProactiveClosing(true)
        silent.seedPlace(closesAt = "01:00", openNow = true)
        silent.routeTo()
        silent.tickRoute(silent.tick(etaSeconds = 3300))
        assertTrue("01:00 closing is tomorrow, not today", silent.delivered().isEmpty())

        val due = Harness()
        due.settings.setProactiveClosing(true)
        due.seedPlace(closesAt = "01:00", openNow = true)
        due.routeTo()
        due.tickRoute(due.tick(etaSeconds = 57_300))
        val initiative = due.delivered().single()
        assertTrue(initiative.text.contains("closes at 01:00"))
        assertTrue(initiative.text.contains("00:55"))
    }

    @Test
    fun `midnight closing resolves to the following midnight`() = runTest {
        val silent = Harness()
        silent.settings.setProactiveClosing(true)
        silent.seedPlace(closesAt = "24:00", openNow = true)
        silent.routeTo()
        silent.tickRoute(silent.tick(etaSeconds = 3300))
        assertTrue(silent.delivered().isEmpty())

        val due = Harness()
        due.settings.setProactiveClosing(true)
        due.seedPlace(closesAt = "24:00", openNow = true)
        due.routeTo()
        due.tickRoute(due.tick(etaSeconds = 53_700))
        val initiative = due.delivered().single()
        assertTrue(initiative.text.contains("closes at 00:00"))
        assertTrue(initiative.text.contains("23:55"))
    }

    @Test
    fun `closing is silent without a matching place`() = runTest {
        val noPlace = Harness()
        noPlace.settings.setProactiveClosing(true)
        noPlace.routeTo()
        noPlace.tickRoute(noPlace.tick())
        assertTrue(noPlace.delivered().isEmpty())

        val farOther = Harness()
        farOther.settings.setProactiveClosing(true)
        farOther.seedPlace(name = "Other", lat = 53.0, closesAt = "10:00", openNow = true)
        farOther.routeTo()
        farOther.tickRoute(farOther.tick())
        assertTrue("far place with a different name must not match", farOther.delivered().isEmpty())
    }

    @Test
    fun `closing matches a far place by name`() = runTest {
        val h = Harness()
        h.settings.setProactiveClosing(true)
        h.seedPlace(name = "museum", lat = 53.0, closesAt = "10:00", openNow = true)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 3300))

        assertEquals(1, h.delivered().size)
        assertTrue(h.delivered().single().text.contains("museum"))
    }

    @Test
    fun `closing disabled skips the travel-time estimate entirely`() = runTest {
        val h = Harness()
        h.seedPlace(closesAt = "10:00", openNow = true)
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 0, guiding = false))

        assertTrue(h.delivered().isEmpty())
        assertTrue("no feature enabled: no estimate asked", h.travelTime.requests.isEmpty())
    }

    // --- Destination weather ---

    private suspend fun weatherHarness(
        hourly: List<WeatherHour>,
        etaSeconds: Int = 3600,
        guiding: Boolean = true,
    ): Harness {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.weatherReport(hourly)
        h.routeTo()
        h.tickRoute(h.tick(etaSeconds = etaSeconds, guiding = guiding))
        return h
    }

    @Test
    fun `thunderstorm at arrival is notable`() = runTest {
        val h = weatherHarness(listOf(hHour(code = 95, at = p13At(10, 0))))
        val initiative = h.delivered().single()
        assertEquals("destination", h.weather.requests.single().where)
        assertEquals(InitiativeKind.DESTINATION_WEATHER, initiative.kind)
        assertTrue(initiative.text.lowercase().contains("thunderstorm"))
        assertTrue(initiative.text.contains("around your arrival"))
    }

    @Test
    fun `heavy rain and snow at arrival are notable`() = runTest {
        val rain = weatherHarness(listOf(hHour(code = 65, at = p13At(10, 0))))
        assertEquals(1, rain.delivered().size)

        val snow = weatherHarness(listOf(hHour(code = 73, at = p13At(10, 0))))
        assertEquals(1, snow.delivered().size)
        assertTrue(snow.delivered().single().text.lowercase().contains("snow"))
    }

    @Test
    fun `light and moderate rain alone are not notable`() = runTest {
        for (code in listOf(61, 63, 80, 81)) {
            val h = weatherHarness(listOf(hHour(code = code, at = p13At(10, 0))))
            assertTrue("code $code must stay silent", h.delivered().isEmpty())
        }
    }

    @Test
    fun `freezing precipitation needs at most zero degrees with precipitation`() = runTest {
        val atZero = weatherHarness(
            listOf(hHour(code = 61, at = p13At(10, 0), tempC = 0.0, precipMm = 0.1)),
        )
        assertEquals("exactly 0 C with rain is freezing precipitation", 1, atZero.delivered().size)

        val aboveZero = weatherHarness(
            listOf(hHour(code = 61, at = p13At(10, 0), tempC = 0.5, precipMm = 1.0)),
        )
        assertTrue("0.5 C is not freezing", aboveZero.delivered().isEmpty())

        val dryFreeze = weatherHarness(
            listOf(hHour(code = null, at = p13At(10, 0), tempC = -2.0, precipMm = null)),
        )
        assertTrue("cold alone without precipitation is not notable", dryFreeze.delivered().isEmpty())

        val codePrecip = weatherHarness(
            listOf(hHour(code = 61, at = p13At(10, 0), tempC = -1.0, precipMm = null)),
        )
        assertEquals("a precipitation code counts without a mm value", 1, codePrecip.delivered().size)
    }

    @Test
    fun `gusts at sixty kmh are notable and just below are not`() = runTest {
        val gusty = weatherHarness(listOf(hHour(code = 0, at = p13At(10, 0), gustMs = 16.7)))
        assertEquals(1, gusty.delivered().size)
        assertTrue(gusty.delivered().single().text.lowercase().contains("gust"))

        val calm = weatherHarness(listOf(hHour(code = 0, at = p13At(10, 0), gustMs = 16.6)))
        assertTrue("16.6 m/s is below 60 km/h", calm.delivered().isEmpty())
    }

    @Test
    fun `the most severe condition in the arrival window wins`() = runTest {
        val h = weatherHarness(
            listOf(
                hHour(code = 0, at = p13At(9, 30), gustMs = 25.0),
                hHour(code = 95, at = p13At(10, 0)),
            ),
        )
        val text = h.delivered().single().text
        assertTrue(text.lowercase().contains("thunderstorm"))
    }

    @Test
    fun `destination weather needs at least twenty minutes of eta`() = runTest {
        val short = weatherHarness(listOf(hHour(code = 95, at = p13At(9, 19))), etaSeconds = 1140)
        assertTrue(short.delivered().isEmpty())
        assertTrue("port not called below twenty minutes", short.weather.requests.isEmpty())

        val exact = weatherHarness(listOf(hHour(code = 95, at = p13At(9, 20))), etaSeconds = 1200)
        assertEquals("exactly twenty minutes evaluates", 1, exact.delivered().size)
    }

    @Test
    fun `hourly data outside the arrival window stays silent`() = runTest {
        val h = weatherHarness(listOf(hHour(code = 95, at = p13At(12, 0))))
        assertTrue(h.delivered().isEmpty())
    }

    @Test
    fun `travel-time eta evaluates once per route`() = runTest {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.weatherReport(listOf(hHour(code = 95, at = p13At(10, 0))))
        h.travelTime.minutes = 60
        h.routeTo()

        h.tickRoute(h.tick(etaSeconds = 0, guiding = false))
        assertEquals(1, h.delivered().size)
        assertEquals(1, h.travelTime.requests.size)
        assertEquals(
            RouteDestination.Coordinates(52.10, 5.13, "Museum"),
            h.travelTime.lastDestination(),
        )

        h.tickRoute(h.tick(etaSeconds = 0, guiding = false))
        assertEquals("route already evaluated", 1, h.travelTime.requests.size)
    }

    @Test
    fun `weather without a known destination is not evaluated`() = runTest {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.weatherReport(listOf(hHour(code = 95, at = p13At(10, 0))))
        h.routeTo(label = "", lat = null, lon = null)

        h.tickRoute(h.tick(etaSeconds = 0, guiding = false))

        assertTrue(h.delivered().isEmpty())
        assertTrue(h.travelTime.requests.isEmpty())
        assertTrue(h.weather.requests.isEmpty())
    }

    // --- Arrival summary ---

    private fun arrivalHarness(
        distanceKm: Double = 25.0,
        kwh: Double = 4.0,
        ema: Double = 20.0,
        emaThrows: Boolean = false,
        wholeSession: Boolean = true,
    ): Harness {
        val h = Harness()
        h.settings.setProactiveArrivalSummary(true)
        h.ema = ema
        h.emaThrows = emaThrows
        h.live = TripCompanion.LiveTripValues(
            distanceKm = distanceKm,
            kwhConsumed = kwh,
            sessionStartedAtMs = P13_T0,
            wholeSession = wholeSession,
        )
        return h
    }

    @Test
    fun `arrival summary compares against the ema average`() = runTest {
        val better = arrivalHarness(distanceKm = 25.0, kwh = 4.0, ema = 20.0)
        better.park(driveMillis = 600_000L)
        val initiative = better.delivered().single()
        assertEquals(InitiativeKind.ARRIVAL_SUMMARY, initiative.kind)
        assertEquals(
            "25 kilometres at 16 kilowatt-hours per hundred, 20 percent better than your average.",
            initiative.text,
        )
        assertEquals("arrival:${P13_T0}:${P13_T0}", initiative.dedupeKey)
        assertTrue("may speak while the power goes off", initiative.belongsToParking)

        val worse = arrivalHarness(distanceKm = 25.0, kwh = 6.0, ema = 20.0)
        worse.park(driveMillis = 600_000L)
        assertEquals(
            "25 kilometres at 24 kilowatt-hours per hundred, 20 percent worse than your average.",
            worse.delivered().single().text,
        )
    }

    @Test
    fun `arrival summary needs a drive of at least ten minutes`() = runTest {
        val short = arrivalHarness()
        short.park(driveMillis = 599_999L)
        assertTrue(short.delivered().isEmpty())

        val exact = arrivalHarness()
        exact.park(driveMillis = 600_000L)
        assertEquals(1, exact.delivered().size)
    }

    @Test
    fun `arrival summary skips unusable live values`() = runTest {
        val partial = arrivalHarness(wholeSession = false)
        partial.park(driveMillis = 600_000L)
        assertTrue("partial session must not summarize", partial.delivered().isEmpty())

        val roundsToZero = arrivalHarness(distanceKm = 100.0, kwh = 20.05, ema = 20.0)
        roundsToZero.park(driveMillis = 600_000L)
        assertTrue("a deviation rounding to zero percent stays silent", roundsToZero.delivered().isEmpty())

        val tinyDistance = arrivalHarness(distanceKm = 0.4, kwh = 0.08, ema = 25.0)
        tinyDistance.park(driveMillis = 600_000L)
        assertTrue("distance rounding to zero stays silent", tinyDistance.delivered().isEmpty())
    }

    @Test
    fun `arrival summary skips when the average is unusable`() = runTest {
        val throwing = arrivalHarness(emaThrows = true)
        throwing.park(driveMillis = 600_000L)
        assertTrue(throwing.delivered().isEmpty())

        val zero = arrivalHarness(ema = 0.0)
        zero.park(driveMillis = 600_000L)
        assertTrue(zero.delivered().isEmpty())
    }

    @Test
    fun `arrival summary falls back to the retained snapshot`() = runTest {
        val h = arrivalHarness()
        h.carSignals(CarSignals(driveMillis = 600_000L))
        h.live = null

        h.park(driveMillis = 600_000L)

        assertEquals(1, h.delivered().size)
    }

    @Test
    fun `retained snapshot is consumed by a short park`() = runTest {
        val h = arrivalHarness()
        h.carSignals(CarSignals(driveMillis = 600_000L))
        h.live = null

        h.park(driveMillis = 599_999L)
        assertTrue(h.delivered().isEmpty())

        h.park(driveMillis = 600_000L, atMs = P13_T0 + 60_000L)
        assertTrue("the short park consumed the snapshot", h.delivered().isEmpty())
    }

    private fun hHour(
        code: Int?,
        at: Long,
        tempC: Double? = 10.0,
        precipMm: Double? = null,
        gustMs: Double? = null,
    ) = WeatherHour(
        time = "2026-12-21T10:00",
        epochMs = at,
        tempC = tempC,
        precipitationMm = precipMm,
        weatherCode = code,
        gustMs = gustMs,
    )
}
