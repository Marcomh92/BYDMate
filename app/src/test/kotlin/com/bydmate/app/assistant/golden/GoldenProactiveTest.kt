package com.bydmate.app.assistant.golden

import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeWeatherPort
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.initiative.DropReason
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDecision
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.WeatherHour
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.SensitiveActionKind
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
import com.bydmate.app.assistant.services.RunningLateMonitor
import com.bydmate.app.assistant.services.TripCompanion
import com.bydmate.app.assistant.services.eventKey
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.CarSignals
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.signals.ParkCause
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13LinkContactsHandle
import com.bydmate.app.assistant.testkit.P13LinkMessagesHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Contact
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Place
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden proactive scenarios S59–S68 (plan Section 5) under virtual time: every proactive
 * feature off by default, the drive-start briefing carrier (composed in BriefingComposerTest),
 * leave-at-start navigation on yes, the running-late message proposal, the break rest-stop
 * search, holds with stale P2 expiry, the per-drive rate limit, and the trip-companion
 * closing/weather/arrival notices through the travel-time ETA path.
 */
class GoldenProactiveTest {

    @Test
    fun `S59 all proactive features off by default produce nothing`() = runTest {
        val engine = driveWithEveryMonitor(p13Settings().apply { setVoiceLanguage(VoiceLanguage.EN) })
        engine.pump()

        assertTrue("S59: everything off means silence", engine.deliverer.delivered.isEmpty())
        assertTrue(engine.engine.pendingSnapshot().isEmpty())
    }

    @Test
    fun `S59 control the same drive with the features on does produce alerts`() = runTest {
        val settings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveLeave(true)
            setProactiveBreak(true)
        }
        val engine = driveWithEveryMonitor(settings)
        engine.pump()

        val kinds = engine.deliverer.delivered.map { it.first.kind } +
            engine.engine.pendingSnapshot().map { it.kind }
        assertTrue("leave alert: $kinds", InitiativeKind.LEAVE_TIME in kinds)
        assertTrue("break offer: $kinds", InitiativeKind.BREAK in kinds)
    }

    /** One scripted drive that gives every proactive monitor something to say. */
    @Suppress("LongMethod") // golden scenario wiring: one monitor per feature on one engine
    private suspend fun driveWithEveryMonitor(settings: AssistantSettings): P13EngineHarness {
        // The production settings-derived feature gate (AssistantV3InitiativeModule), so S59
        // exercises both the monitor-side switches and the engine-side setting_off layer.
        val engine = P13EngineHarness(
            featureEnabled = { kind ->
                when (kind) {
                    InitiativeKind.BRIEFING -> settings.proactiveBriefing() != ProactiveBriefing.OFF
                    InitiativeKind.LEAVE_TIME -> settings.proactiveLeave()
                    InitiativeKind.RUNNING_LATE -> settings.proactiveLate()
                    InitiativeKind.BREAK -> settings.proactiveBreak()
                    InitiativeKind.CLOSING_TIME -> settings.proactiveClosing()
                    InitiativeKind.DESTINATION_WEATHER -> settings.proactiveWeather()
                    InitiativeKind.ARRIVAL_SUMMARY -> settings.proactiveArrivalSummary()
                    else -> true
                }
            },
        )
        val feed = P13FeedHandle()
        val store = EntityStore()
        val event = p13Event(
            store = store,
            startMs = p13At(9, 30),
            endMs = p13At(10, 30),
            leaveByMs = p13At(9, 5),
            travelMin = 24,
            organizerName = "Jan",
            organizerIsDriver = false,
        )
        val calendar = p13CalendarService(events = { listOf(event) })
        val navStore = NavigationStateStore()
        val routeToEvent = NavigationStateStore.Route(
            providerId = "assistant",
            destination = event.location.orEmpty(),
            waypoints = emptyList(),
            startedAtMs = P13_T0,
            destinationLat = event.lat,
            destinationLon = event.lon,
            sourceRef = eventKey(event),
        )
        val conversations = RunnerFixture(tools = realTools(FakePorts())).store
        val leave = LeaveTimeMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = engine.signals,
            calendarService = calendar,
            navStore = navStore,
            conversationStore = conversations,
            clock = { P13_T0 },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
        )
        val late = RunningLateMonitor(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = engine.signals,
            calendarService = calendar,
            navStore = navStore,
            travelTime = P13TravelTimePort(minutes = 40),
            conversationStore = conversations,
            linkMessages = P13LinkMessagesHandle().source,
            linkContacts = P13LinkContactsHandle().source,
            clock = { P13_T0 },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
            navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
        )
        val trip = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = feed.feed,
            signals = engine.signals,
            navStore = navStore,
            weather = FakeWeatherPort(),
            travelTime = P13TravelTimePort(minutes = 60),
            tripRepository = mockk<TripRepository> { coEvery { getEmaConsumption(any(), any()) } returns 20.0 },
            conversationStore = conversations,
            clock = { P13_T0 },
            phrases = PhraseCatalog(),
            liveTrip = { TripCompanion.LiveTripValues(distanceKm = 25.0, kwhConsumed = 4.0) },
            zone = { P13_ZONE },
        )

        engine.startDrive(P13_T0)
        leave.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
        late.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
        // The leave alert is for a car not yet heading there: give it before guidance starts.
        leave.onBriefingSettled(P13_T0, accepted = false)
        engine.pump()
        // The driver's answer window for the leave question ran out: it no longer blocks offers.
        engine.engine.onQuestionWindowClosed()
        navStore.set(routeToEvent)
        leave.onTick(p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)))
        late.onTick(p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)))
        trip.onCarSignals(CarSignals(driveMillis = 10_800_000L))
        trip.onTick(p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 3600)))
        engine.signals.update { it.copy(driveMillis = 600_000L) }
        trip.onSignalEvent(CarSignalEvent.Park(P13_T0, ParkCause.DRIVER_SEATBELT_UNBUCKLED))
        return engine
    }

    @Test
    fun `S61 leave at start, yes navigates to the event`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveLeave(true)
            }
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val conversation = harness.conversation()
            val event = p13Event(
                store = conversation.entityStore,
                startMs = p13At(9, 30),
                endMs = p13At(10, 30),
                leaveByMs = p13At(9, 5),
                travelMin = 24,
            )
            assertEquals("e1", event.ref.value)
            val (initiativeEngine, monitor) = leaveAtStartWiring(harness, settings, signals, event)
            initiativeEngine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
            monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))

            monitor.onBriefingSettled(P13_T0, accepted = false)
            pumpEngine(initiativeEngine)

            assertTrue(
                "the leave question is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().any { it.contains("is 24 minutes away. Navigate?") },
            )
            awaitQuestionWindow(harness)

            harness.llm.enqueue { toolCall("navigate", """{"to":"e1"}""") }
            harness.llm.enqueueText("Navigating to the dentist.")
            harness.port.say("yes, navigate")

            P2Harness.awaitTrue(deadlineMs = 10_000) { harness.ports.routeLauncher.launches.isNotEmpty() }
            val launch = harness.ports.routeLauncher.launches.single()
            assertEquals(eventKey(event), launch.sourceRef)
            // O-3/D-9: an event route always carries the neutral label, never the event title.
            assertEquals(
                RouteDestination.Coordinates(event.lat!!, event.lon!!, "Appointment"),
                launch.destination,
            )
            assertTrue(
                "the navigate reply is spoken",
                harness.speech.allTexts().any { it.contains("Navigating to the dentist.") },
            )
        } finally {
            harness.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `S60 real leave monitor merges the invitation into the briefing`() = runTest {
        val seam = briefingLeaveSeam(backgroundScope, submitAccepted = true)
        runCurrent()

        seam.signals.publish(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
        runCurrent()

        val briefing = seam.submitted.single()
        assertTrue(briefing.triggerText.contains("leave: e1 09:30, 24 min away"))
        assertFalse(
            "third-party title stays out of the trusted lines",
            briefing.triggerText.contains("Secret Party"),
        )
        assertTrue(
            "the invitation rides untrusted",
            briefing.untrustedBlocks.any { it.contains("Secret Party") && it.contains("Hidden Place") },
        )
        assertTrue("fallback carries the leave question", briefing.text.endsWith("Navigate?"))
        val card = briefing.card as InfoCard
        assertTrue(card.buttons.any { it.say == "Navigate to e1" })

        seam.engine.pump()
        assertTrue(
            "an accepted briefing leaves no standalone: ${seam.engine.deliverer.deliveredIds()}",
            seam.engine.deliverer.delivered.isEmpty(),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `S60 rejected briefing falls back to the real monitor standalone`() = runTest {
        val seam = briefingLeaveSeam(backgroundScope, submitAccepted = false)
        runCurrent()
        seam.engine.startDrive(P13_T0)

        seam.signals.publish(CarSignalEvent.Start(P13_T0, firstDriveOfDay = true))
        runCurrent()
        seam.engine.pump()

        val standalone = seam.engine.deliverer.delivered.map { it.first }.single()
        assertEquals(InitiativeKind.LEAVE_TIME, standalone.kind)
        assertEquals("start:${eventKey(seam.event)}", standalone.dedupeKey)
        // D-9: the third-party title never enters the trusted spoken sentence; it rides
        // only in the untrusted blocks, so the standalone text uses the neutral label.
        assertEquals("Your appointment at 09:30 is 24 minutes away. Navigate?", standalone.text)
    }

    @Suppress("LongMethod") // golden scenario wiring: monitor, engine, bridge and confirm in one drive
    @Test
    fun `S62 running late, yes sends the registered message proposal`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveLate(true)
                setProactiveLateMin(5)
            }
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val conversation = harness.conversation()
            p13Contact(conversation.entityStore, "Jan", listOf("+31612345678"))
            val event = p13Event(
                store = conversation.entityStore,
                startMs = p13At(9, 30),
                endMs = p13At(10, 30),
                organizerName = "Jan",
                organizerIsDriver = false,
            )
            val navStore = NavigationStateStore()
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = "Dentist Practice 1",
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    destinationLat = event.lat,
                    destinationLon = event.lon,
                    sourceRef = eventKey(event),
                ),
            )
            val linkMessages = P13LinkMessagesHandle().apply {
                routesResult = LinkResult.Ok(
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
            }
            val initiativeEngine = voiceInitiativeEngine(harness, signals)
            val monitor = RunningLateMonitor(
                settings = settings,
                initiativeEngine = initiativeEngine,
                feed = P13FeedHandle().feed,
                signals = signals,
                calendarService = p13CalendarService(events = { listOf(event) }),
                navStore = navStore,
                travelTime = P13TravelTimePort(),
                conversationStore = harness.store,
                linkMessages = linkMessages.source,
                linkContacts = P13LinkContactsHandle().source,
                clock = { P13_T0 },
                phrases = PhraseCatalog(),
                zone = { P13_ZONE },
                navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
            )
            initiativeEngine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
            monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))

            monitor.onTick(
                p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)),
            )
            pumpEngine(initiativeEngine)

            assertTrue(
                "the late offer is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().any { it.contains("Send Jan a message that you're running late?") },
            )
            awaitQuestionWindow(harness)

            val proposal = conversation.gate.proposals().single { it.ref == "x1" }
            val presentedTurnId = proposal.presentedTurnId!!
            val executed = mutableListOf<Proposal>()
            val handler = object : ProposalHandler {
                override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE

                override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
                    executed += proposal
                    return ProposalExecutionResult.done()
                }
            }
            val tool = ConfirmTool(
                com.bydmate.app.assistant.fakes.fakeWriteRunner(
                    ProposalHandlers(setOf(handler)),
                    settings = harness.settings,
                    stage = harness.stage,
                    engine = dagger.Lazy { harness.engine },
                    bridge = dagger.Lazy { harness.bridge },
                    scope = harness.scope,
                ),
            )
            val result = tool.execute(
                validatedArgs(tool, """{"proposal":"x1"}"""),
                ToolContext(
                    origin = ToolOrigin.VOICE,
                    turnId = (presentedTurnId + 1).toString(),
                    attachments = mapOf(
                        CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                            turnId = presentedTurnId + 1,
                            entities = EntityStore(),
                            gate = conversation.gate,
                            memoryGuard = MemoryWriteGuard(),
                        ),
                    ),
                ),
            )
            assertTrue("S62 confirm after yes succeeds: $result", result.ok)
            assertEquals("done", result.status)
            assertEquals(1, executed.size)
            assertTrue(executed.single().normalizedArguments.orEmpty().contains("thread-9"))
            assertTrue(executed.single().normalizedArguments.orEmpty().contains("WhatsApp") ||
                executed.single().normalizedArguments.orEmpty().contains("whatsapp"))
        } finally {
            harness.close()
        }
    }

    @Test
    fun `S63 break, yes searches for a rest stop near the route`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            harness.ports.places.records = listOf(
                PlaceRecord(providerId = "rest-1", name = "Riverside Rest Stop", address = "A2 km 42", lat = 52.2, lon = 5.2),
            )
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveBreak(true)
                setProactiveBreakHours(2f)
            }
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val initiativeEngine = voiceInitiativeEngine(harness, signals)
            val companion = TripCompanion(
                settings = settings,
                initiativeEngine = initiativeEngine,
                feed = P13FeedHandle().feed,
                signals = signals,
                navStore = NavigationStateStore(),
                weather = FakeWeatherPort(),
                travelTime = P13TravelTimePort(),
                tripRepository = mockk<TripRepository> { coEvery { getEmaConsumption(any(), any()) } returns 20.0 },
                conversationStore = harness.store,
                clock = { P13_T0 },
                phrases = PhraseCatalog(),
                zone = { P13_ZONE },
            )
            initiativeEngine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))

            companion.onCarSignals(CarSignals(driveMillis = 7_200_000L))
            pumpEngine(initiativeEngine)

            assertTrue(
                "the break question is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().any { it.contains("Time for a break?") },
            )
            awaitQuestionWindow(harness)

            harness.llm.enqueue { toolCall("place_details", """{"query":"rest stop","near":"route"}""") }
            harness.llm.enqueueText("There is a rest stop ahead.")
            harness.port.say("yes")

            P2Harness.awaitTrue(deadlineMs = 10_000) { harness.ports.places.searchRequests.isNotEmpty() }
            val request = harness.ports.places.searchRequests.last()
            assertEquals("rest stop", request.query)
            assertEquals(PlaceNear.ROUTE, request.near)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `S64 held item expires instead of delivering stale`() = runTest {
        val settings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveBreak(true)
            setProactiveBreakHours(2f)
        }
        val engine = P13EngineHarness()
        engine.holds = InitiativeHoldInputs(voiceSessionActive = true)
        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = P13FeedHandle().feed,
            signals = engine.signals,
            navStore = NavigationStateStore(),
            weather = FakeWeatherPort(),
            travelTime = P13TravelTimePort(),
            tripRepository = mockk<TripRepository> { coEvery { getEmaConsumption(any(), any()) } returns 20.0 },
            conversationStore = RunnerFixture(tools = realTools(FakePorts())).store,
            clock = { engine.now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
        )
        engine.startDrive(P13_T0)

        companion.onCarSignals(CarSignals(driveMillis = 7_200_000L))
        assertTrue("held during the voice session", engine.deliverer.delivered.isEmpty())

        engine.holds = InitiativeHoldInputs()
        engine.now += 24 * 3_600_000L
        engine.engine.tick()
        // HAR-13: drop decisions live in the diagnostics log, not the trace text.
        assertTrue(
            "stale P2 dropped expired: ${engine.engine.diagnostics.snapshot()}",
            engine.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.reason == DropReason.EXPIRED
            },
        )
        assertTrue(engine.deliverer.delivered.isEmpty())

        companion.onCarSignals(CarSignals(driveMillis = 0L))
        companion.onCarSignals(CarSignals(driveMillis = 7_200_000L))
        engine.pump()
        assertEquals(1, engine.deliverer.delivered.size)
    }

    @Test
    fun `S65 fourth P2 in one drive is rate limited`() = runTest {
        val settings = p13Settings().apply {
            setVoiceLanguage(VoiceLanguage.EN)
            setProactiveBreak(true)
            setProactiveBreakHours(2f)
        }
        val engine = P13EngineHarness(maxPerDrive = 3)
        val companion = TripCompanion(
            settings = settings,
            initiativeEngine = engine.engine,
            feed = P13FeedHandle().feed,
            signals = engine.signals,
            navStore = NavigationStateStore(),
            weather = FakeWeatherPort(),
            travelTime = P13TravelTimePort(),
            tripRepository = mockk<TripRepository> { coEvery { getEmaConsumption(any(), any()) } returns 20.0 },
            conversationStore = RunnerFixture(tools = realTools(FakePorts())).store,
            clock = { engine.now },
            phrases = PhraseCatalog(),
            zone = { P13_ZONE },
        )
        engine.startDrive(P13_T0)

        // Production gap (the harness default): each re-armed break is a different P2 alert,
        // so D-3 holds it until the gap after the previous break ends. Advance the clock by
        // the production gap between crossings so each break in turn can deliver, and only
        // the per-drive maximum (3) drops the fourth.
        val productionGapMs = AssistantSettings.DEFAULT_PROACTIVE_GAP_MIN * 60_000L
        repeat(4) { iteration ->
            if (iteration > 0) engine.now += productionGapMs
            companion.onCarSignals(CarSignals(driveMillis = 7_200_000L))
            engine.pump()
            engine.engine.onQuestionWindowClosed()
            companion.onCarSignals(CarSignals(driveMillis = 0L))
        }

        assertEquals(3, engine.deliverer.delivered.size)
        // HAR-13: the per-drive cap drops at submit and records Dropped(max_per_drive)
        // in the diagnostics log (the gap's Held(rate_limited) is a different decision).
        assertTrue(
            "the fourth exceeds the per-drive maximum: ${engine.engine.diagnostics.snapshot()}",
            engine.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped && it.reason == DropReason.MAX_PER_DRIVE
            },
        )
    }

    @Test
    fun `S66 closing warning through the travel-time eta`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveClosing(true)
        p13Place(
            store = h.conversations.acquire(markActivity = false).entityStore,
            name = "Museum",
            closesAt = "10:00",
            openNow = true,
        )
        h.travelTime.minutes = 55
        h.routeTo()
        h.engine.startDrive(P13_T0)

        h.tickRoute(p13Tick(nav = NavSignals(guidanceActive = false, etaSeconds = 0)))

        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.CLOSING_TIME, initiative.kind)
        assertEquals("Heads-up: Museum closes at 10:00; you'll get there at 09:55.", initiative.text)
    }

    @Test
    fun `S67 destination weather through the travel-time eta`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveWeather(true)
        h.weather.report = WeatherReport(
            location = "Amsterdam",
            now = Entity.WeatherNow(tempC = 12.0, text = "rain"),
            backend = "fake",
            hourly = listOf(
                WeatherHour(
                    time = "2026-12-21T10:00",
                    epochMs = p13At(10, 0),
                    tempC = 12.0,
                    precipitationMm = 8.0,
                    weatherCode = 65,
                    text = "heavy rain",
                ),
            ),
        )
        h.travelTime.minutes = 60
        h.routeTo()
        h.engine.startDrive(P13_T0)

        h.tickRoute(p13Tick(nav = NavSignals(guidanceActive = false, etaSeconds = 0)))

        assertTrue("weather was consulted at the arrival hour", h.weather.requests.isNotEmpty())
        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.DESTINATION_WEATHER, initiative.kind)
        assertTrue(initiative.text.lowercase().contains("rain"))
        assertTrue(initiative.text.contains("around your arrival"))
    }

    @Test
    fun `S67 light rain at the arrival hour produces no warning`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveWeather(true)
        h.weather.report = WeatherReport(
            location = "Amsterdam",
            now = Entity.WeatherNow(tempC = 12.0, text = "light rain"),
            backend = "fake",
            hourly = listOf(
                WeatherHour(
                    time = "2026-12-21T10:00",
                    epochMs = p13At(10, 0),
                    tempC = 12.0,
                    precipitationMm = 0.5,
                    weatherCode = 61,
                    text = "light rain",
                ),
            ),
        )
        h.travelTime.minutes = 60
        h.routeTo()
        h.engine.startDrive(P13_T0)

        h.tickRoute(p13Tick(nav = NavSignals(guidanceActive = false, etaSeconds = 0)))

        assertTrue("weather was consulted at the arrival hour", h.weather.requests.isNotEmpty())
        assertTrue("light rain is not notable: ${h.delivered()}", h.delivered().isEmpty())
    }

    @Test
    fun `S68 arrival summary from the retained snapshot`() = runTest {
        val h = TripHarness()
        h.settings.setProactiveArrivalSummary(true)
        h.live = TripCompanion.LiveTripValues(
            distanceKm = 25.0,
            kwhConsumed = 4.0,
            sessionStartedAtMs = P13_T0,
        )
        h.engine.startDrive(P13_T0)
        h.carSignals(CarSignals(driveMillis = 600_000L))
        h.live = null
        h.engine.signals.update { it.copy(driveMillis = 600_000L) }

        h.signalEvent(CarSignalEvent.Park(P13_T0, ParkCause.DRIVER_SEATBELT_UNBUCKLED))

        val initiative = h.delivered().single()
        assertEquals(InitiativeKind.ARRIVAL_SUMMARY, initiative.kind)
        assertEquals(
            "25 kilometres at 16 kilowatt-hours per hundred, 20 percent better than your average.",
            initiative.text,
        )
    }
}
