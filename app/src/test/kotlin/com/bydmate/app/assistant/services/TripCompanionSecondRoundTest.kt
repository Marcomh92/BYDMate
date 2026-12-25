package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13Place
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Second take-over round of [TripCompanion]: L-f (a re-issued route raises its dropped notice
 * again), F2 (an expired break offer comes back) and F5 (the stop's routing text is sent).
 */
class TripCompanionSecondRoundTest {

    private class Harness {
        var now: Long = P13_T0
        val settings = p13Settings().apply { setVoiceLanguage(VoiceLanguage.EN) }
        val engine = P13EngineHarness()
        val navStore = NavigationStateStore()
        val weather = FakeWeatherPort()
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = P13FeedHandle().feed,
            signals = engine.signals,
            navStore = navStore,
            weather = weather,
            travelTime = P13TravelTimePort(),
            tripRepository = mockk(),
            conversationStore = conversations,
            clock = { now },
            liveTrip = { null },
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
        )

        init {
            engine.startDrive(P13_T0)
        }

        fun moveTo(ms: Long) {
            now = ms
            engine.now = ms
        }

        fun route(startedAtMs: Long, target: NavigationStateStore.RouteTarget? = null) {
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "google-maps",
                    destination = "Museum",
                    waypoints = emptyList(),
                    startedAtMs = startedAtMs,
                    destinationLat = 52.10,
                    destinationLon = 5.13,
                    currentTarget = target,
                ),
            )
        }

        suspend fun tick() {
            companion.onTick(p13Tick(nav = NavSignals(guidanceActive = true, etaSeconds = 3300)))
            engine.pump()
        }

        fun place(closesAt: String?, openNow: Boolean) {
            p13Place(
                store = conversations.acquire(markActivity = false).entityStore,
                name = "Museum",
                closesAt = closesAt,
                openNow = openNow,
            )
        }

        fun rainAtArrival() {
            weather.report = WeatherReport(
                location = "Museum",
                now = Entity.WeatherNow(tempC = 10.0, text = "cloudy"),
                backend = "fake",
                hourly = listOf(
                    WeatherHour(
                        time = "2026-12-21T10:00",
                        epochMs = P13_T0 + 55 * 60_000L,
                        precipitationMm = 8.0,
                        weatherCode = 65,
                    ),
                ),
            )
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }
    }

    @Test
    fun `L-f a notice dropped by a re-issued route is raised again on the new route`() = runTest {
        suspend fun case(name: String, arrange: Harness.() -> Unit) {
            val h = Harness()
            h.arrange()
            h.engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
            h.route(startedAtMs = P13_T0)
            h.tick()

            h.route(startedAtMs = P13_T0 + 1_000L)
            h.engine.pump()
            h.engine.holds = InitiativeHoldInputs()
            h.tick()
            h.moveTo(P13_T0 + 5_000L)
            h.engine.pump()

            assertEquals(name, 1, h.delivered().size)
            assertEquals(name, "${P13_T0 + 1_000L}", h.delivered().single().id.split('-')[2])
        }

        case("closing time") {
            settings.setProactiveClosing(true)
            place(closesAt = "09:30", openNow = true)
        }
        case("closed today") {
            settings.setProactiveClosing(true)
            place(closesAt = null, openNow = false)
        }
        case("destination weather") {
            settings.setProactiveWeather(true)
            rainAtArrival()
        }
    }

    @Test
    fun `F2 a break offer that expired during a call is made again`() = runTest {
        val h = Harness()
        h.settings.setProactiveBreak(true)
        h.settings.setProactiveBreakHours(2f)
        h.engine.holds = InitiativeHoldInputs(callActive = true)
        h.companion.onCarSignals(CarSignals(driveMillis = 7_200_000L))
        h.engine.pump()

        h.moveTo(P13_T0 + 16 * 60_000L)
        h.engine.pump()
        h.engine.holds = InitiativeHoldInputs()
        h.companion.onCarSignals(CarSignals(driveMillis = 7_200_000L + 16 * 60_000L))
        h.engine.pump()
        h.moveTo(h.now + 4_000L)
        h.engine.pump()

        assertEquals(listOf(InitiativeKind.BREAK), h.delivered().map { it.kind })
    }

    @Test
    fun `F5 the weather request for a stop carries its routing text`() = runTest {
        val h = Harness()
        h.settings.setProactiveWeather(true)
        h.route(
            startedAtMs = P13_T0,
            target = NavigationStateStore.RouteTarget(label = "Appointment", routingText = "Stationsplein 1, Utrecht"),
        )

        h.tick()

        assertEquals("Stationsplein 1, Utrecht", h.weather.requests.single().routingText)
    }
}
