package com.bydmate.app.assistant.services

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.ParkCause
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.service.TrackingService
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W-03 / TST-5: [TripCompanion]'s live-trip reader — the production default that reads
 * [TrackingService]'s session flows — exercised with no injected substitute: the companion is
 * built WITHOUT the `liveTrip` parameter, so the real `readTrackingLiveTrip()` runs at park.
 * The session flows are seeded through their public `StateFlow` faces cast back to
 * `MutableStateFlow` (the flows are read-only `StateFlow` to production) and restored afterwards.
 *
 * Adversary angles: flows ready (summary speaks the trip), distance flow null (reader returns
 * null, nothing is invented), and the retained-snapshot path not masking a cleared live read.
 */
class TripCompanionLiveTripReaderTest {

    @After fun restoreSessionFlows() {
        setTripDistanceKm(null)
        setTripKwhConsumed(null)
        setSessionStartedAt(null)
        setLiveWholeSession(true)
    }

    private inner class Harness {
        var now: Long = P13_T0

        val settings: AssistantSettings = p13Settings().apply { setVoiceLanguage(VoiceLanguage.EN) }
        val engine = P13EngineHarness()
        val signals = engine.signals
        val feed = P13FeedHandle()
        val tripRepository: TripRepository = mockk<TripRepository> {
            coEvery { getEmaConsumption(any(), any()) } returns 20.0
        }
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store

        // Deliberately NO liveTrip argument: the production TrackingService reader is under test.
        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = signals,
            navStore = NavigationStateStore(),
            weather = FakeWeatherPort(),
            travelTime = P13TravelTimePort(),
            tripRepository = tripRepository,
            conversationStore = conversations,
            clock = { now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
        )

        init {
            engine.startDrive(P13_T0)
            settings.setProactiveArrivalSummary(true)
        }

        suspend fun park() {
            signals.update { it.copy(driveMillis = 600_000L) }
            companion.onSignalEvent(CarSignalEvent.Park(now, ParkCause.DRIVER_SEATBELT_UNBUCKLED))
            engine.pump()
        }

        fun delivered() = engine.deliverer.delivered.map { it.first }
    }

    @Test fun `arrival summary is computed from the TrackingService session flows`() = runTest {
        setTripDistanceKm(25.0)
        setTripKwhConsumed(4.0)
        setSessionStartedAt(P13_T0)
        setLiveWholeSession(true)
        val h = Harness()

        h.park()

        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.ARRIVAL_SUMMARY, initiative.kind)
        assertEquals(
            "25 kilometres at 16 kilowatt-hours per hundred, 20 percent better than your average.",
            initiative.text,
        )
        assertEquals("arrival:$P13_T0:$P13_T0", initiative.dedupeKey)
    }

    @Test fun `a null distance flow makes the reader return null and nothing is spoken`() = runTest {
        setTripDistanceKm(null)
        setTripKwhConsumed(4.0)
        setSessionStartedAt(P13_T0)
        setLiveWholeSession(true)
        val h = Harness()

        h.park()

        assertTrue("no live trip, no invented summary", h.delivered().isEmpty())
    }

    @Test fun `partial session coverage from the flows suppresses the summary`() = runTest {
        setTripDistanceKm(25.0)
        setTripKwhConsumed(4.0)
        setSessionStartedAt(P13_T0)
        setLiveWholeSession(false)
        val h = Harness()

        h.park()

        assertTrue(h.delivered().isEmpty())
    }

    companion object {
        // Seed through the public StateFlow faces (TrackingService companion, lines 414ff):
        // production reads them read-only, tests cast back to the backing MutableStateFlow.
        private fun setTripDistanceKm(value: Double?) {
            (TrackingService.tripDistanceKm as MutableStateFlow<Double?>).value = value
        }

        private fun setTripKwhConsumed(value: Double?) {
            (TrackingService.tripKwhConsumed as MutableStateFlow<Double?>).value = value
        }

        private fun setSessionStartedAt(value: Long?) {
            (TrackingService.sessionStartedAt as MutableStateFlow<Long?>).value = value
        }

        private fun setLiveWholeSession(value: Boolean) {
            (TrackingService.liveWholeSession as MutableStateFlow<Boolean>).value = value
        }
    }
}
