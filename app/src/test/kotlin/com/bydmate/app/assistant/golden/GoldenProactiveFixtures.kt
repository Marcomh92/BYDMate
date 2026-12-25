package com.bydmate.app.assistant.golden

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.ports.AgendaOutcome
import com.bydmate.app.assistant.ports.ReadEvent
import com.bydmate.app.assistant.services.BriefingAgendaSource
import com.bydmate.app.assistant.services.BriefingComposer
import com.bydmate.app.assistant.services.BriefingOptions
import com.bydmate.app.assistant.services.BriefingRangeCheck
import com.bydmate.app.assistant.services.BriefingRemindersSource
import com.bydmate.app.assistant.services.BriefingRoute
import com.bydmate.app.assistant.services.BriefingRouteDistance
import com.bydmate.app.assistant.services.BriefingSources
import com.bydmate.app.assistant.services.LeaveTimeMonitor
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.TripCompanion
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.CarSignalsTick
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope

/**
 * Shared wiring for the proactive golden scenarios: engine pumping, the question-window wait,
 * the voice initiative engine on the P13_T0-aligned clock, the real briefing↔leave seam, and
 * the trip-companion harness. Kept out of [GoldenProactiveTest] so the scenario class stays
 * within the detekt size budget.
 */

suspend fun pumpEngine(engine: InitiativeEngine) {
    repeat(100) {
        if (engine.tick() == null) return
    }
}

fun awaitQuestionWindow(harness: P2Harness) {
    harness.speech.lastHandle().fireEnd(0)
    harness.speech.lastHandle().fireDrained()
    // The answer window opens as QUESTION on the cards-off path, but as CARD while a
    // confirmation card is visible (ListeningPolicy/Stage): accept either mode here.
    P2Harness.awaitTrue {
        harness.port.listeningOutputs.any {
            it is ListeningOutput.Listen &&
                (it.mode == ListeningMode.QUESTION || it.mode == ListeningMode.CARD)
        }
    }
}

/** The real initiative engine over the harness's SYSTEM turn path, on the monitors' clock. */
fun voiceInitiativeEngine(harness: P2Harness, signals: FakeCarSignals): InitiativeEngine =
    InitiativeEngine(
        deliverer = SystemTurnDeliverer(
            engine = harness.engine,
            stage = harness.stage,
            voiceBridge = harness.bridge,
        ),
        trace = TurnTrace(ActionOrigin.SYSTEM) { P13_T0 + harness.mono.nowMs() },
        clock = { P13_T0 + harness.mono.nowMs() },
        signals = signals,
    )

fun leaveAtStartWiring(
    harness: P2Harness,
    settings: AssistantSettings,
    signals: FakeCarSignals,
    event: Entity.Event,
): Pair<InitiativeEngine, LeaveTimeMonitor> {
    val initiativeEngine = voiceInitiativeEngine(harness, signals)
    val monitor = LeaveTimeMonitor(
        settings = settings,
        initiativeEngine = initiativeEngine,
        feed = P13FeedHandle().feed,
        signals = signals,
        calendarService = p13CalendarService(events = { listOf(event) }),
        navStore = NavigationStateStore(),
        conversationStore = harness.store,
        clock = { P13_T0 },
        phrases = PhraseCatalog(),
        zone = { P13_ZONE },
        navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
    )
    return initiativeEngine to monitor
}

class BriefingLeaveSeam(
    val event: Entity.Event,
    val signals: FakeCarSignals,
    val submitted: MutableList<Initiative>,
    val engine: P13EngineHarness,
)

@Suppress("LongMethod") // seam wiring: real composer, real monitor, one shared clock/settings
fun briefingLeaveSeam(scope: CoroutineScope, submitAccepted: Boolean): BriefingLeaveSeam {
    val settings = p13Settings().apply {
        setVoiceLanguage(VoiceLanguage.EN)
        setProactiveBriefing(ProactiveBriefing.FIRST_DRIVE)
        setProactiveLeave(true)
    }
    val conversations = RunnerFixture(tools = realTools(FakePorts())).store
    val event = p13Event(
        store = conversations.acquire(markActivity = false).entityStore,
        eventId = "evt-invite",
        title = "Secret Party",
        startMs = p13At(9, 30),
        endMs = p13At(10, 30),
        location = "Hidden Place",
        leaveByMs = p13At(9, 5),
        travelMin = 24,
        organizerName = "Jan",
        organizerIsDriver = false,
        attendees = listOf(Entity.Attendee("Jan")),
    )
    val engine = P13EngineHarness()
    val signals = FakeCarSignals().apply { powered(P13_T0) }
    val monitor = LeaveTimeMonitor(
        settings = settings,
        initiativeEngine = engine.engine,
        feed = P13FeedHandle().feed,
        signals = signals,
        calendarService = p13CalendarService(events = { listOf(event) }),
        navStore = NavigationStateStore(),
        conversationStore = conversations,
        clock = { P13_T0 },
        phrases = PhraseCatalog(),
        zone = { P13_ZONE },
        navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
    )
    val submitted = mutableListOf<Initiative>()
    val composer = BriefingComposer(
        settings = settings,
        signals = signals,
        conversations = conversations,
        sources = BriefingSources(
            weather = FakeWeatherPort(),
            agenda = BriefingAgendaSource { _, _, _ ->
                AgendaOutcome.Events(
                    events = listOf(ReadEvent(event, trafficNow = false)),
                    total = 1,
                    notices = emptySet(),
                )
            },
            reminders = BriefingRemindersSource { _, _, _ -> emptyList() },
            unread = UnreadThreadsSource { emptyList() },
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
        ),
        submit = { initiative -> submitted += initiative; submitAccepted },
        options = BriefingOptions(clock = { P13_T0 }, zone = { P13_ZONE }),
    ).apply { setLeaveStartSource(monitor) }
    composer.start(scope)
    return BriefingLeaveSeam(event, signals, submitted, engine)
}

class TripHarness {
    var now: Long = P13_T0
    val settings = p13Settings().apply { setVoiceLanguage(VoiceLanguage.EN) }
    val engine = P13EngineHarness()
    val feed = P13FeedHandle()
    val navStore = NavigationStateStore()
    val weather = FakeWeatherPort()
    val travelTime = P13TravelTimePort()
    var ema: Double = 20.0
    var live: TripCompanion.LiveTripValues? = null
    val tripRepository: TripRepository = mockk<TripRepository> {
        coEvery { getEmaConsumption(any(), any()) } answers { ema }
    }
    val conversations = RunnerFixture(tools = realTools(FakePorts())).store
    val companion = TripCompanion(
        settings = settings,
        initiativeEngine = engine.engine,
        feed = feed.feed,
        signals = engine.signals,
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

    fun delivered() = engine.deliverer.delivered.map { it.first }

    suspend fun tickRoute(tick: CarSignalsTick) {
        companion.onTick(tick)
        engine.pump()
    }

    suspend fun carSignals(sig: CarSignals) {
        companion.onCarSignals(sig)
        engine.pump()
    }

    suspend fun signalEvent(event: CarSignalEvent) {
        companion.onSignalEvent(event)
        engine.pump()
    }

    fun routeTo(startedAtMs: Long = P13_T0) {
        navStore.set(
            NavigationStateStore.Route(
                providerId = "google-maps",
                destination = "Museum",
                waypoints = emptyList(),
                startedAtMs = startedAtMs,
                destinationLat = 52.10,
                destinationLon = 5.13,
            ),
        )
    }
}
