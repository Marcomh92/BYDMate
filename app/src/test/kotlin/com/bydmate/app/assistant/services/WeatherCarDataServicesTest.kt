package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeLocationPort
import com.bydmate.app.assistant.fakes.FakeMemoryPort
import com.bydmate.app.assistant.fakes.FakeRouteStatusPort
import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.CarDataOutcome
import com.bydmate.app.assistant.ports.CarDataRequest
import com.bydmate.app.assistant.ports.ChargeLogOutcome
import com.bydmate.app.assistant.ports.ChargeLogRequest
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.VehicleCommandOutcome
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.InterruptedIOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real P3 services over leaf fakes/mocks: [WeatherService] day filtering and failure mapping,
 * [ChargeLogService] when/cost handling, [CarDataService] periods and English-only stats, and
 * [VehicleService.execute] dispatcher error-code mapping (Sections 4.7, Appendix A).
 */
class WeatherCarDataServicesTest {

    // ---------- WeatherService ----------

    private class WeatherFixture {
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

        /** Fixed "now": local noon of 2026-12-16 (a Wednesday) in the test JVM's time zone. */
        val nowMs: Long = localNoon(2026, 12, 16)

        var forecastLat: Double? = null
        var forecastLon: Double? = null

        init {
            every { settings.voiceLanguage() } returns VoiceLanguage.EN
            coEvery { places.getAllSnapshot() } returns emptyList()
            service.nowMs = { nowMs }
            coEvery { client.forecast(any(), any(), any()) } coAnswers {
                forecastLat = firstArg()
                forecastLon = secondArg()
                Result.success(forecastJson())
            }
            coEvery { savedPlaces.findSavedPlace(any()) } returns SavedPlaceOutcome.NotFound
        }

        fun isoDay(offsetDays: Long): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs + offsetDays * DAY_MS))

        fun forecastJson(): String = """
            {"now":{"temp_c":7.5,"text":"overcast","feels_c":6.0,"wind_ms":4.2,"humidity":81,"precip_prob":20},
             "days":[
              {"date":"${isoDay(0)}","text":"today weather","min_c":5.0,"max_c":9.0,"precip_prob":20},
              {"date":"${isoDay(1)}","text":"tomorrow weather","min_c":4.0,"max_c":8.0,"precip_prob":40},
              {"date":"${isoDay(2)}","text":"day after weather","min_c":3.0,"max_c":7.0,"precip_prob":60}]}
        """.trimIndent()

        companion object {
            const val DAY_MS = 24L * 3600_000L
        }
    }

    @Test
    fun `weather here returns now and every forecast day`() = runTest {
        val f = WeatherFixture()

        val outcome = f.service.report(WeatherRequest(where = "here"))

        val found = outcome as WeatherOutcome.Found
        assertEquals(7.5, found.report.now.tempC, 1e-9)
        assertEquals(3, found.report.forecast.size)
        assertEquals("here", found.report.location)
        assertEquals(52.374, f.forecastLat!!, 1e-9)
    }

    @Test
    fun `weather tomorrow narrows to tomorrow onward and unknown when text is not_found`() = runTest {
        val f = WeatherFixture()

        val tomorrow = f.service.report(WeatherRequest(whenText = "tomorrow")) as WeatherOutcome.Found
        assertEquals(
            listOf(f.isoDay(1), f.isoDay(2)),
            tomorrow.report.forecast.map { it.date },
        )

        val iso = f.service.report(WeatherRequest(whenText = f.isoDay(2))) as WeatherOutcome.Found
        assertEquals(listOf(f.isoDay(2)), iso.report.forecast.map { it.date })

        assertEquals(
            WeatherOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.report(WeatherRequest(whenText = "gibberish")),
        )
        assertEquals(
            WeatherOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.report(WeatherRequest(whenText = f.isoDay(30))),
        )
    }

    @Test
    fun `weather home uses the memory slot coordinates and no slot without a saved place is not_found`() = runTest {
        val f = WeatherFixture()
        f.memory.seedSlot(
            PlaceSlot(label = "home", address = "Home street 1", lat = 52.1, lon = 5.1),
        )

        val home = f.service.report(WeatherRequest(where = "home")) as WeatherOutcome.Found
        assertEquals(52.1, f.forecastLat!!, 1e-9)
        assertEquals("Home street 1", home.report.location)

        val g = WeatherFixture()
        assertEquals(
            WeatherOutcome.Failure(PortFailure.NOT_FOUND),
            g.service.report(WeatherRequest(where = "work")),
        )
    }

    @Test
    fun `weather a named place geocodes and names the report after it`() = runTest {
        val f = WeatherFixture()
        coEvery { f.client.geocode("Utrecht", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.09, 5.12, "Utrecht"))

        val outcome = f.service.report(WeatherRequest(where = "Utrecht")) as WeatherOutcome.Found

        assertEquals(52.09, f.forecastLat!!, 1e-9)
        assertEquals("Utrecht", outcome.report.location)
    }

    @Test
    fun `weather client failures map by kind and unparseable forecasts fail`() = runTest {
        val f = WeatherFixture()
        coEvery { f.client.forecast(any(), any(), any()) } returns
            Result.failure(WeatherClient.UserError("unknown city"))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.report(WeatherRequest()),
        )

        coEvery { f.client.forecast(any(), any(), any()) } returns
            Result.failure(WeatherClient.HttpError(500))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.FAILED),
            f.service.report(WeatherRequest()),
        )

        coEvery { f.client.forecast(any(), any(), any()) } returns
            Result.failure(InterruptedIOException("timeout"))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.TIMEOUT),
            f.service.report(WeatherRequest()),
        )

        coEvery { f.client.forecast(any(), any(), any()) } returns Result.success("not json")
        assertEquals(
            WeatherOutcome.Failure(PortFailure.FAILED),
            f.service.report(WeatherRequest()),
        )
    }

    @Test
    fun `weather destination with a hidden destination geocodes the trimmed current target`() = runTest {
        val f = WeatherFixture()
        f.routeStatus.showRoute(
            ActiveRoute(destination = "   ", currentTarget = "  Utrecht Centraal  "),
        )
        coEvery { f.client.geocode("Utrecht Centraal", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.09, 5.12, "Utrecht Centraal"))

        val outcome = f.service.report(WeatherRequest(where = "destination")) as WeatherOutcome.Found

        assertEquals(52.09, f.forecastLat!!, 1e-9)
        assertEquals(5.12, f.forecastLon!!, 1e-9)
        // The report honestly names the current target it resolved, never a fabricated destination.
        assertEquals("Utrecht Centraal", outcome.report.location)
    }

    @Test
    fun `weather at an appointment uses the place of the route and never the word itself`() = runTest {
        val f = WeatherFixture()
        f.routeStatus.showRoute(
            ActiveRoute(destination = "Appointment", destinationLat = 52.09, destinationLon = 5.12),
        )
        assertTrue(f.service.report(WeatherRequest(where = "destination")) is WeatherOutcome.Found)
        assertEquals(52.09, f.forecastLat!!, 1e-9)

        val byText = WeatherFixture()
        byText.routeStatus.showRoute(
            ActiveRoute(destination = "Appointment", destinationQuery = "Kerkstraat 12, Utrecht"),
        )
        coEvery { byText.client.geocode("Kerkstraat 12, Utrecht", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.10, 5.13, "Utrecht"))
        assertTrue(byText.service.report(WeatherRequest(where = "destination")) is WeatherOutcome.Found)
        assertEquals(52.10, byText.forecastLat!!, 1e-9)
    }

    @Test
    fun `weather destination falls back to the address tail of an ungeocodable current target`() = runTest {
        val f = WeatherFixture()
        val label = "Stop \u00B7 Kerkstraat 12, Utrecht"
        f.routeStatus.showRoute(ActiveRoute(destination = null, currentTarget = label))
        coEvery { f.client.geocode(label, any()) } returns
            Result.failure(WeatherClient.UserError("unknown label"))
        coEvery { f.client.geocode("Utrecht", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.09, 5.12, "Utrecht"))

        val outcome = f.service.report(WeatherRequest(where = "destination")) as WeatherOutcome.Found

        assertEquals(52.09, f.forecastLat!!, 1e-9)
        assertEquals("Utrecht", outcome.report.location)
    }

    @Test
    fun `PRO-06 weather for a named stop uses that stop and not the route destination`() = runTest {
        val f = WeatherFixture()
        f.routeStatus.showRoute(ActiveRoute(destination = "Amsterdam", currentTarget = "Amsterdam"))
        coEvery { f.client.geocode("Utrecht Centraal", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.09, 5.12, "Utrecht Centraal"))
        coEvery { f.client.geocode("Amsterdam", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.37, 4.89, "Amsterdam"))

        val outcome = f.service.report(
            WeatherRequest(where = "destination", locationName = "Utrecht Centraal"),
        ) as WeatherOutcome.Found

        assertEquals("Utrecht Centraal", outcome.report.location)
        assertEquals(52.09, f.forecastLat!!, 1e-9)
    }

    @Test
    fun `weather destination known destination wins over the current target`() = runTest {
        val f = WeatherFixture()
        f.routeStatus.showRoute(
            ActiveRoute(destination = "Amsterdam", currentTarget = "Utrecht Centraal"),
        )
        coEvery { f.client.geocode("Amsterdam", any()) } returns
            Result.success(WeatherClient.GeoPoint(52.374, 4.899, "Amsterdam"))

        val outcome = f.service.report(WeatherRequest(where = "destination")) as WeatherOutcome.Found

        assertEquals(52.374, f.forecastLat!!, 1e-9)
        assertEquals("Amsterdam", outcome.report.location)
    }

    @Test
    fun `weather destination on an active route without destination or target is destination_unknown`() = runTest {
        val f = WeatherFixture()
        f.routeStatus.showRoute(ActiveRoute(destination = null, currentTarget = null))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.DESTINATION_UNKNOWN),
            f.service.report(WeatherRequest(where = "destination")),
        )

        f.routeStatus.showRoute(ActiveRoute(destination = "  ", currentTarget = "\t"))
        assertEquals(
            WeatherOutcome.Failure(PortFailure.DESTINATION_UNKNOWN),
            f.service.report(WeatherRequest(where = "destination")),
        )
    }

    @Test
    fun `weather destination without an active route stays no_route`() = runTest {
        val f = WeatherFixture()

        assertEquals(
            WeatherOutcome.Failure(PortFailure.NO_ROUTE),
            f.service.report(WeatherRequest(where = "destination")),
        )
    }

    @Test
    fun `weather destination passes a route status failure through unchanged`() = runTest {
        val f = WeatherFixture()

        f.routeStatus.outcome = RouteStatusOutcome.Failure(PortFailure.FAILED)
        assertEquals(
            WeatherOutcome.Failure(PortFailure.FAILED),
            f.service.report(WeatherRequest(where = "destination")),
        )

        f.routeStatus.outcome = RouteStatusOutcome.Failure(PortFailure.TIMEOUT)
        assertEquals(
            WeatherOutcome.Failure(PortFailure.TIMEOUT),
            f.service.report(WeatherRequest(where = "destination")),
        )
    }

    @Test
    fun `weather destination tail retry failure returns the tail failure`() = runTest {
        val f = WeatherFixture()
        val label = "Stop \u00B7 Kerkstraat 12, Utrecht"
        f.routeStatus.showRoute(ActiveRoute(destination = null, currentTarget = label))
        coEvery { f.client.geocode(label, any()) } returns
            Result.failure(WeatherClient.UserError("unknown label"))
        coEvery { f.client.geocode("Utrecht", any()) } returns
            Result.failure(WeatherClient.UserError("unknown tail"))

        assertEquals(
            WeatherOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.report(WeatherRequest(where = "destination")),
        )
    }

    // ---------- ChargeLogService ----------

    private class ChargeLogFixture {
        val chargeDao = mockk<ChargeDao>()
        val calculator = mockk<CostCalculator>()
        val settings = mockk<SettingsRepository>()
        val service = ChargeLogService(chargeDao, calculator, settings)
        val inserted = mutableListOf<ChargeEntity>()

        init {
            service.nowMs = { localNoon(2026, 12, 16) }
            coEvery { chargeDao.insert(any()) } coAnswers {
                inserted += firstArg<ChargeEntity>()
                1L
            }
            coEvery { calculator.costForNewCharge(any(), any(), any()) } returns 4.2
            coEvery { calculator.recalculate(any(), any()) } returns mockk(relaxed = true)
            coEvery { settings.getCurrencySymbol() } returns "\u20AC"
        }
    }

    @Test
    fun `log_charge with an explicit cost stores it as manual`() = runTest {
        val f = ChargeLogFixture()

        val outcome = f.service.log(ChargeLogRequest(kwh = 10.0, cost = 3.5))

        assertEquals(ChargeLogOutcome.Logged("3.50 \u20AC"), outcome)
        val entity = f.inserted.single()
        assertEquals(3.5, entity.cost!!, 1e-9)
        assertTrue(entity.costManual)
        assertEquals("manual", entity.detectionSource)
    }

    @Test
    fun `log_charge without a cost prices from the calculator`() = runTest {
        val f = ChargeLogFixture()

        val outcome = f.service.log(ChargeLogRequest(kwh = 12.0))

        assertEquals(ChargeLogOutcome.Logged("4.20 \u20AC"), outcome)
        assertFalse(f.inserted.single().costManual)
    }

    @Test
    fun `log_charge yesterday and an ISO day land at local noon of that day`() = runTest {
        val f = ChargeLogFixture()

        f.service.log(ChargeLogRequest(kwh = 10.0, whenText = "yesterday"))
        assertEquals(localNoon(2026, 12, 15), f.inserted[0].startTs)

        f.service.log(ChargeLogRequest(kwh = 10.0, whenText = "2026-12-01"))
        assertEquals(localNoon(2026, 12, 1), f.inserted[1].startTs)
    }

    @Test
    fun `log_charge rejects unparseable when and non-positive energy without storing`() = runTest {
        val f = ChargeLogFixture()

        assertEquals(
            ChargeLogOutcome.Failure(PortFailure.UNSUPPORTED),
            f.service.log(ChargeLogRequest(kwh = 10.0, whenText = "last friday-ish")),
        )
        assertEquals(
            ChargeLogOutcome.Failure(PortFailure.UNSUPPORTED),
            f.service.log(ChargeLogRequest(kwh = 10.0, whenText = "2026-13-40")),
        )
        assertEquals(
            ChargeLogOutcome.Failure(PortFailure.FAILED),
            f.service.log(ChargeLogRequest(kwh = 0.0)),
        )
        assertEquals(
            ChargeLogOutcome.Failure(PortFailure.FAILED),
            f.service.log(ChargeLogRequest(kwh = Double.NaN)),
        )
        assertTrue(f.inserted.isEmpty())
    }

    @Test
    fun `log_charge a failing insert fails instead of claiming success`() = runTest {
        val f = ChargeLogFixture()
        coEvery { f.chargeDao.insert(any()) } throws RuntimeException("db locked")

        assertEquals(
            ChargeLogOutcome.Failure(PortFailure.FAILED),
            f.service.log(ChargeLogRequest(kwh = 10.0)),
        )
    }

    // ---------- CarDataService ----------

    private class CarDataFixture {
        val tripDao = mockk<TripDao>()
        val chargeDao = mockk<ChargeDao>()
        val idleDrainDao = mockk<IdleDrainDao>()
        val settings = mockk<SettingsRepository>()
        val chargeLog = mockk<ChargeLogService>(relaxed = true)
        val kindMonitor = mockk<VehicleKindMonitor>()
        val service = CarDataService(tripDao, chargeDao, idleDrainDao, settings, chargeLog, kindMonitor)

        var summaryFrom: Long? = null
        var summaryTo: Long? = null

        init {
            service.nowMs = { localNoon(2026, 12, 16) }
            every { kindMonitor.kind } returns kotlinx.coroutines.flow.MutableStateFlow(VehicleKind.EV)
            coEvery { settings.getCurrencySymbol() } returns ""
            every { tripDao.getRecent(any()) } returns flowOf(emptyList())
            coEvery { tripDao.getAllSnapshot() } returns emptyList()
            coEvery { idleDrainDao.getKwhSince(any()) } returns 0.0
            coEvery { idleDrainDao.getHoursSince(any()) } returns 0.0
            coEvery { tripDao.getPeriodSummary(any(), any()) } coAnswers {
                summaryFrom = firstArg()
                summaryTo = secondArg()
                TripSummary(totalKm = 100.0, totalKwh = 18.0, tripCount = 3, totalCost = 6.0)
            }
        }
    }

    @Test
    fun `car_data recent_trips without data is not_found and with data rows are English`() = runTest {
        val f = CarDataFixture()
        assertEquals(
            CarDataOutcome.Failure(PortFailure.NOT_FOUND),
            f.service.query(CarDataRequest("recent_trips")),
        )

        val trip = TripEntity(
            startTs = localNoon(2026, 12, 16),
            distanceKm = 25.0,
            kwhConsumed = 4.5,
            cost = 1.8,
        )
        every { f.tripDao.getRecent(5) } returns flowOf(listOf(trip))

        val outcome = f.service.query(CarDataRequest("recent_trips")) as CarDataOutcome.Result
        val row = outcome.rows.single()
        assertEquals(listOf("Started", "Distance", "Energy", "Consumption", "Cost"), row.map { it.label })
        assertFalse("no Cyrillic leaks into model-facing stats", outcome.toString().any { it in '\u0400'..'\u04FF' })
    }

    @Test
    fun `car_data unknown query and malformed period are unsupported`() = runTest {
        val f = CarDataFixture()

        assertEquals(
            CarDataOutcome.Failure(PortFailure.UNSUPPORTED),
            f.service.query(CarDataRequest("top_speed")),
        )
        assertEquals(
            CarDataOutcome.Failure(PortFailure.UNSUPPORTED),
            f.service.query(CarDataRequest("trips_summary", period = "next fortnight")),
        )
        assertEquals(
            CarDataOutcome.Failure(PortFailure.UNSUPPORTED),
            f.service.query(CarDataRequest("trips_summary", period = "2026-12-10..2026-12-01")),
        )
    }

    @Test
    fun `car_data an explicit range includes both days`() = runTest {
        val f = CarDataFixture()

        val outcome = f.service.query(
            CarDataRequest("trips_summary", period = "2026-12-01..2026-12-07"),
        ) as CarDataOutcome.Result

        assertEquals(localNoon(2026, 12, 1) - 12L * 3600_000L, f.summaryFrom!!)
        assertEquals(localNoon(2026, 12, 8) - 12L * 3600_000L - 1, f.summaryTo!!)
        val labels = outcome.fields.map { it.label }
        assertTrue(labels.containsAll(listOf("Trips", "Distance", "Energy", "Consumption", "Cost")))
    }

    @Test
    fun `car_data stats over a week are present and English-only`() = runTest {
        val f = CarDataFixture()
        val trip = TripEntity(
            startTs = localNoon(2026, 12, 15),
            distanceKm = 40.0,
            kwhConsumed = 7.2,
        )
        coEvery { f.tripDao.getAllSnapshot() } returns listOf(trip)

        val outcome = f.service.query(CarDataRequest("stats_week")) as CarDataOutcome.Result

        // One 40 km / 7.2 kWh trip in the current week, none in the previous one:
        // period, consumption (7.2 / 40 km = 18.0), trip counts and averages, in order.
        assertEquals(
            listOf("Period" to "7 days", "Consumption" to "18.0", "Trips" to "1"),
            outcome.fields.take(3).map { it.label to it.value },
        )
        val byLabel = outcome.fields.associateBy { it.label }
        assertEquals("40.0", byLabel.getValue("Distance").value)
        assertEquals("km", byLabel.getValue("Distance").unit)
        assertEquals("7.2", byLabel.getValue("Energy").value)
        assertEquals("40.0", byLabel.getValue("Average trip").value)
        assertEquals(6, outcome.fields.size)
        val allText = outcome.fields.joinToString(" ") { "${it.label} ${it.value}" }
        assertFalse("stats never carry Cyrillic", allText.any { it in '\u0400'..'\u04FF' })
    }

    @Test
    fun `car_data a throwing DAO fails rather than fabricating numbers`() = runTest {
        val f = CarDataFixture()
        coEvery { f.tripDao.getPeriodSummary(any(), any()) } throws RuntimeException("db gone")

        assertEquals(
            CarDataOutcome.Failure(PortFailure.FAILED),
            f.service.query(CarDataRequest("consumption", period = "today")),
        )
    }

    // ---------- VehicleService.execute ----------

    private class VehicleFixture {
        val gate = mockk<VoiceGate>(relaxed = true)
        val dispatcher = mockk<ActionDispatcher>()
        val service: VehicleService

        init {
            every { gate.vehicleSnapshot() } returns mockk(relaxed = true)
            service = VehicleService(
                voiceGate = gate,
                batteryStateRepository = mockk(relaxed = true),
                rangeCalculator = mockk(relaxed = true),
                chargeDao = mockk(relaxed = true),
                carStatusReader = mockk(relaxed = true),
                dtcScanRepository = mockk(relaxed = true),
                tpmsRepository = mockk(relaxed = true),
                pm25Reader = mockk(relaxed = true),
                settingsRepository = mockk(relaxed = true),
                vehicleKindMonitor = mockk(relaxed = true),
                helperClient = mockk(relaxed = true),
                motorPresence = mockk(relaxed = true),
                actionDispatcher = dispatcher,
                blindSpotPreferences = mockk(relaxed = true),
            )
        }
    }

    @Test
    fun `vehicle execute resolves the catalog command and applies on dispatcher success`() = runTest {
        val f = VehicleFixture()
        coEvery { f.dispatcher.dispatch(any(), any()) } returns DispatchResult(success = true)

        val outcome = f.service.execute("ac_set_temp", "21")

        assertEquals(VehicleCommandOutcome.Applied(), outcome)
    }

    @Test
    fun `vehicle execute unknown command is unsupported and never dispatches`() = runTest {
        val f = VehicleFixture()

        val outcome = f.service.execute("rocket_boosters", null)

        assertEquals(VehicleCommandOutcome.Failure(PortFailure.UNSUPPORTED), outcome)
    }

    @Test
    fun `vehicle execute maps dispatcher error codes to port failures`() = runTest {
        val f = VehicleFixture()
        val cases = listOf(
            "forbidden" to PortFailure.UNSUPPORTED,
            "not_supported" to PortFailure.UNSUPPORTED,
            "speed_limit" to PortFailure.PERMISSION_DENIED,
            "park_required" to PortFailure.PERMISSION_DENIED,
            "helper_unreachable" to PortFailure.UNAVAILABLE,
            "something_else" to PortFailure.FAILED,
        )
        for ((code, expected) in cases) {
            coEvery { f.dispatcher.dispatch(any(), any()) } returns
                DispatchResult(success = false, errorCode = code)
            assertEquals(
                "errorCode $code",
                VehicleCommandOutcome.Failure(expected),
                f.service.execute("windows_open_all", null),
            )
        }
    }
}

private fun localNoon(year: Int, month: Int, day: Int): Long {
    val calendar = Calendar.getInstance()
    calendar.set(year, month - 1, day, 12, 0, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}
