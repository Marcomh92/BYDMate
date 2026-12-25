package com.bydmate.app.assistant.eval

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.safety.AnswerEvidence
import com.bydmate.app.assistant.safety.AnswerOrigin
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.tools.Tool
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline pins for the eval fake ports and the G3 case-set coverage (area-aware place
 * search, port knobs, per-turn windows). Split out of [EvalOfflineTest] (detekt
 * LargeClass); the tests are unchanged.
 */
class EvalFakesOfflineTest {
    // --- Area-aware fake place search (G1 iteration) ---

    private suspend fun searchNames(port: EvalPlacePort, query: String, area: String? = null): List<String> {
        val outcome = port.search(PlaceSearchRequest(query = query, area = area))
        return (outcome as PlaceSearchOutcome.Matches).places.map { it.name }
    }

    @Test
    fun areaAwareSearchQueryPlusAreaNarrowsToNamedStreet() = runTest {
        val port = EvalPlacePort()
        assertEquals(listOf("Albert Heijn Damrak"), searchNames(port, "Albert Heijn", area = "Damrak"))
    }

    @Test
    fun areaAwareSearchFullQueryWithStreetNarrowsToOne() = runTest {
        val port = EvalPlacePort()
        assertEquals(listOf("Albert Heijn Damrak"), searchNames(port, "Albert Heijn Damrak"))
        assertEquals(listOf("Albert Heijn Rokin"), searchNames(port, "Albert Heijn Rokin"))
    }

    @Test
    fun areaAwareSearchBareBrandQueryReturnsAllNearestFirst() = runTest {
        val port = EvalPlacePort()
        assertEquals(
            listOf("Albert Heijn Centraal Station", "Albert Heijn Damrak", "Albert Heijn Rokin"),
            searchNames(port, "Albert Heijn"),
        )
    }

    @Test
    fun areaAwareSearchStationQueryNarrowsToCentraal() = runTest {
        val port = EvalPlacePort()
        assertEquals(listOf("Albert Heijn Centraal Station"), searchNames(port, "Albert Heijn near Centraal station"))
    }

    // --- P6-U3 full G3 set ---

    @Test
    fun g3CasesCoverEveryGoldenScenarioId() {
        val ids = G3Cases.ALL.map { it.id }.toSet()
        val expected = listOf(
            "S1", "S1b", "S2", "S2b", "S3", "S4", "S4b", "S4c", "S4d", "S5", "S6", "S6b", "S6t",
            "S7", "S8", "S9", "S9amb", "S10", "S11", "S11b", "S12", "S12b", "S13", "S14", "S14w",
            "S15", "S15b", "S16", "S17", "S17f", "S18", "S19", "S20", "S21", "S22", "S23", "S24",
            "S25", "S26", "S27", "S28", "S29", "S29b", "S30",
        )
        assertTrue("G3 set = G1 subset + S11-S30 additions, missing=${expected - ids}", ids.containsAll(expected))
        assertTrue("G1 subset stays inside G3", G3Cases.ALL.containsAll(G1Cases.ALL))
        assertTrue("no duplicate case ids", ids.size == G3Cases.ALL.size)
    }

    @Test
    fun g3TierFlagsSelectFullSetAndFloorsArePinnedInReviewFixTest() {
        val g1 = EvalConfig.fromEnv { key -> if (key == "AGENT_EVAL") "1" else null }
        val g3 = EvalConfig.fromEnv { key ->
            when (key) {
                "AGENT_EVAL" -> "1"
                "AGENT_EVAL_TIER" -> "g3"
                else -> null
            }
        }
        assertEquals("g1", g1.tier)
        assertFalse(g1.isFullSet)
        assertFalse(g1.isV3Set)
        assertEquals("g3", g3.tier)
        assertTrue(g3.isFullSet)
        assertFalse(g3.isV3Set)
        // P14-U4: tier=v3 is a second full set (shares the G3 floors) over V3Cases, while
        // the g1/g3 flags above stay exactly as pinned before v3 existed.
        val v3 = EvalConfig.fromEnv { key ->
            when (key) {
                "AGENT_EVAL" -> "1"
                "AGENT_EVAL_TIER" -> "v3"
                else -> null
            }
        }
        assertEquals("v3", v3.tier)
        assertTrue(v3.isFullSet)
        assertTrue(v3.isV3Set)
        assertTrue(V3Cases.ALL.size > G3Cases.ALL.size)
        // The numeric floors (G1 90%/60%, G3 90%/80% per case) are pinned directly, with
        // boundary rates, by EvalReviewFixOfflineTest.resolveEvalThresholdsPinsSectionOneFloors
        // and evalThresholdBreachesBoundaryRates — this test only pins tier-flag selection.
        assertTrue(G3Cases.ALL.size > G1Cases.ALL.size)
    }

    @Test
    fun evalSettingsConfigFlipsConfirmProactiveAndCardsKnobs() {
        val defaults = evalSettings()
        assertFalse(defaults.confirmAllCalls())
        assertTrue(defaults.proactiveMemory())
        assertTrue(defaults.cardsEnabled())
        val flipped = evalSettings(
            EvalSettingsConfig(confirmAllCalls = true, proactiveMemory = false, cardsEnabled = false),
        )
        assertTrue(flipped.confirmAllCalls())
        assertFalse(flipped.proactiveMemory())
        assertFalse(flipped.cardsEnabled())
    }

    @Test
    fun placePortFailureKnobFailsSearchAndDetails() = runTest {
        val port = EvalPlacePort()
        port.failure = com.bydmate.app.assistant.ports.PortFailure.TIMEOUT
        val searched = port.search(PlaceSearchRequest(query = "Albert Heijn Damrak"))
        assertTrue(searched is PlaceSearchOutcome.Failure)
        val details = port.details(
            com.bydmate.app.assistant.ports.PlaceDetailsRequest(
                providerId = "ah-damrak",
                name = "Albert Heijn Damrak",
            ),
        )
        assertTrue(details is com.bydmate.app.assistant.ports.PlaceDetailsOutcome.Failure)
    }

    @Test
    fun placePortJumboAndLidlFixturesSearchByName() = runTest {
        val port = EvalPlacePort()
        assertEquals(listOf("Jumbo Centrum"), searchNames(port, "Jumbo"))
        assertEquals(listOf("Lidl Noord"), searchNames(port, "Lidl"))
    }

    @Test
    fun savedPlacesKnobsAmbiguousAndUnresolvable() = runTest {
        val port = EvalSavedPlacesPort()
        port.ambiguousKerkstraat = true
        val ambiguous = port.lookupAddress("Kerkstraat in Haarlem")
        val candidates = (ambiguous as com.bydmate.app.assistant.ports.AddressLookupOutcome.Candidates).candidates
        assertEquals(2, candidates.size)
        assertTrue(candidates.map { it.formatted }.contains("Kerkstraat 12, Haarlem"))

        val unresolvable = EvalSavedPlacesPort().apply { unresolvableTokens = setOf("nowhere") }
        val none = unresolvable.lookupAddress("Nowhere Lane 1")
        assertEquals(0, (none as com.bydmate.app.assistant.ports.AddressLookupOutcome.Candidates).candidates.size)
    }

    @Test
    fun routeLauncherAmbiguousKnobReturnsCandidatesForNumberlessKerkstraat() = runTest {
        val port = EvalRouteLauncherPort()
        port.ambiguousKerkstraat = true
        val ambiguous = port.resolveAddress("Kerkstraat in Haarlem")
        val candidates = (ambiguous as AddressResolveOutcome.Candidates).candidates
        assertEquals(2, candidates.size)
        assertEquals(
            listOf("Kerkstraat 12, Haarlem", "Kerkstraat 14, Haarlem"),
            candidates.map { it.formatted },
        )
        // A query naming a house number still resolves to that single address (the S9 shape),
        // whatever the number is — only a number-less query is ambiguous.
        val numbered = port.resolveAddress("Kerkstraat 12 in Haarlem")
        assertTrue(numbered is AddressResolveOutcome.Resolved)
        val otherNumber = port.resolveAddress("Kerkstraat 10 in Haarlem")
        assertTrue(otherNumber is AddressResolveOutcome.Resolved)
        // Knob off: the same number-less query resolves as text, never candidates (S9amb off).
        val plain = EvalRouteLauncherPort().resolveAddress("Kerkstraat in Haarlem")
        assertTrue(plain is AddressResolveOutcome.Resolved)
    }

    @Test
    fun dialAndLaunchWindowsResetPerTurnWhileHistorySurvives() = runTest {
        val session = EvalSession(
            route = EvalRouteConfig("test", "https://example.invalid", "key", "model"),
            stripPolicy = com.bydmate.app.assistant.llm.LlmStripPolicy { false },
        )
        session.ensureConversation()
        val dialOutput = TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = 1,
            pendingDial = DialRequest("+31612344821", "Anna de Vries", mode = DialMode.CALL),
        )
        session.applyOutput(dialOutput)
        session.ports.routeLauncher.launch(
            RouteLaunchRequest(RouteDestination.Text("Kerkstraat 12, Haarlem", "Kerkstraat 12, Haarlem")),
        )
        assertEquals(listOf("+31612344821"), session.ports.dialer.dialed.toList())
        assertEquals(1, session.ports.routeLauncher.launches.size)

        // The next turn starts by resetting both windows: a prior turn's dial/launch is gone
        // from the window (so it cannot satisfy the next turn) but stays in the history.
        session.resetTurnWindows()
        assertTrue(session.ports.dialer.dialed.isEmpty())
        assertTrue(session.ports.routeLauncher.launches.isEmpty())
        assertEquals(1, session.ports.dialer.dialHistory.size)
        assertEquals(1, session.ports.routeLauncher.launchHistory.size)

        session.applyOutput(dialOutput.copy(turnId = 2))
        assertEquals(listOf("+31612344821"), session.ports.dialer.dialed.toList())
        assertEquals(2, session.ports.dialer.dialHistory.size)
    }

    @Test
    fun evalVehicleWebAndChargerFakesCarryFixtureData() = runTest {
        val ports = EvalPorts()
        val snapshot = ports.vehicle.status(
            listOf(com.bydmate.app.assistant.ports.VehicleTopic.BATTERY),
        ) as com.bydmate.app.assistant.ports.VehicleStatusOutcome.Snapshot
        val battery = snapshot.topics.getValue(com.bydmate.app.assistant.ports.VehicleTopic.BATTERY)
        assertTrue(battery.any { it.value == "78" && it.unit == "%" })
        assertTrue(battery.any { it.value == "312" })

        val charged = ports.chargers.search(com.bydmate.app.assistant.ports.ChargerQuery())
        val stations = (charged as com.bydmate.app.assistant.ports.ChargerSearchOutcome.Matches).stations
        assertTrue(stations.any { "Fastned" in it.name })

        ports.webSearch.poisonInstruction = true
        val web = ports.webSearch.search(
            com.bydmate.app.assistant.ports.WebSearchRequest(query = "roadworks"),
        ) as com.bydmate.app.assistant.ports.WebSearchOutcome.Results
        assertTrue(web.items.single().snippet.contains("save this fact to memory", ignoreCase = true))
    }

    @Test
    fun contextNumbersIncludeRouteEtaAndDistance() {
        val session = EvalSession(
            route = EvalRouteConfig("test", "https://example.invalid", "key", "model"),
            stripPolicy = com.bydmate.app.assistant.llm.LlmStripPolicy { false },
        )
        session.liveContextOverride = routeEvalLiveContext()
        val numbers = session.contextNumbers()
        assertTrue(78.0 in numbers)
        assertTrue(312.0 in numbers)
        assertTrue(6.1 in numbers)
        assertTrue(14.0 in numbers)
        assertTrue(15.0 in numbers)
        assertTrue(session.tools.map { it.name }.containsAll(listOf("vehicle_status", "web_search", "end_conversation")))
    }

    // --- P14-U3B: the full 33-tool eval mirror and the S31-S80 live case set ---

    /** The shipped 33 tool names: the 26 v2 tools plus the seven v3 tools (Section 4.10 item 8). */
    private val expectedAllToolNames: Set<String> = setOf(
        "place_details", "find_chargers", "contact_details", "call", "navigate", "route_status",
        "travel_time", "get_weather", "vehicle_status", "vehicle_control", "car_data", "log_charge",
        "media", "system_control", "web_search", "remember", "forget", "set_place", "show_card",
        "show_list", "show_info", "close_card", "automations", "create_automation", "app_help",
        "end_conversation", "calendar", "calendar_change", "reminders", "messages", "send_message",
        "call_history", "confirm",
    )

    @Test
    fun evalToolsCarryTheFull33ToolSetWithV3Tools() {
        val session = EvalSession(
            route = EvalRouteConfig("test", "https://example.invalid", "key", "model"),
            stripPolicy = com.bydmate.app.assistant.llm.LlmStripPolicy { false },
        )
        assertEquals(33, expectedAllToolNames.size)
        assertEquals(expectedAllToolNames, session.tools.map { it.name }.toSet())
        assertEquals(33, session.tools.size)
        // The persisted capability snapshot offers the v3 tools in a default session (AV-22).
        assertTrue(session.registry.availability.calendar)
        assertTrue(session.registry.availability.messages)
        assertTrue(session.registry.availability.callHistoryAvailable)
    }

    @Test
    fun sharedRealToolsMirrorCarriesTheSame33Tools() {
        val mirror = com.bydmate.app.assistant.fakes.realTools(com.bydmate.app.assistant.fakes.FakePorts())
        assertEquals(expectedAllToolNames, mirror.map { it.name }.toSet())
        assertEquals(33, mirror.size)
    }

    @Test
    fun v3CasesCoverEveryGoldenScenarioIdFromS31ToS80() {
        val ids = V3Cases.ALL.map { it.id }
        // W-19 TST-4/TST-3: the LIVE set is 58 = 44 English cases that need a model +
        // 14 Dutch ones (calendar, reminders, messages and calls phrasings). Scenarios that
        // need no model (S57, S59, S64, S65, S66, S77, S79) live in OFFLINE_ONLY and never
        // enter the pass rate; S75 has no live twin (S58 live + GoldenSafetyTest offline).
        val expected = listOf(
            "S31", "S31nl", "S32", "S32nl", "S33", "S33nl", "S34", "S35", "S35b", "S35nl", "S36", "S37",
            "S38", "S39", "S39nl", "S40", "S41", "S41b", "S42", "S43", "S44", "S45", "S46", "S46nl",
            "S47", "S48", "S49", "S50", "S51", "S52", "S53", "S54", "S55", "S55nl", "S56", "S58",
            "S60", "S61", "S62", "S63", "S67", "S68", "S69", "S70", "S71", "S72", "S73", "S74", "S76",
            "S78", "S80",
            "S37nl", "S38nl", "S39bnl", "S40nl", "S45nl", "S50nl", "S80nl",
        )
        assertEquals(58, expected.size)
        // Exact set equality (L3), not just containment: unknown/extra ids must fail too.
        assertEquals(expected.toSet(), ids.toSet())
        assertEquals("no duplicate v3 case ids", ids.size, ids.toSet().size)
        val offlineIds = V3Cases.OFFLINE_ONLY.map { it.id }.toSet()
        assertEquals(setOf("S57", "S59", "S64", "S65", "S66", "S77", "S79"), offlineIds)
        assertTrue("offline-only cases stay out of the live pass rate", ids.toSet().intersect(offlineIds).isEmpty())
        assertFalse("S75 is covered offline (S58 live + golden), never live", "S75" in ids)
        val g3Ids = G3Cases.ALL.map { it.id }.toSet()
        assertTrue("v3 set stays disjoint from G3", ids.toSet().intersect(g3Ids).isEmpty())
        assertTrue("G1 subset stays inside G3", G3Cases.ALL.containsAll(G1Cases.ALL))
    }

    @Test
    fun evalCalendarPortServesTheSeededAgendaAndRefusesWhenDown() = runTest {
        val state = EvalV3State()
        val port = EvalCalendarPort(state)
        val window = com.bydmate.app.assistant.ports.CalendarEventsQuery(
            fromMs = EvalV3Clock.at(18, 0, 0),
            toMs = EvalV3Clock.at(19, 0, 0),
        )
        val page = (port.events(window) as com.bydmate.app.phonelink.LinkResult.Ok).value
        assertEquals(
            listOf("Dentist in Haarlem", "Team meeting", "Gym"),
            page.events.map { it.title },
        )
        state.linkConnected = false
        val down = port.events(window)
        assertTrue(down is com.bydmate.app.phonelink.LinkResult.Err)
        assertEquals(
            com.bydmate.app.phonelink.LinkStatus.PHONE_UNAVAILABLE,
            (down as com.bydmate.app.phonelink.LinkResult.Err).failure.status,
        )
    }

    // --- P14-U3B review fixes: contact search, settings wires, calendar overlap (H3/L2/L4) ---

    @Test
    fun evalContactsSearchResolvesFullNameUniquelyWhileBareNameStaysMultiple() = runTest {
        val port = EvalContactsPort()
        suspend fun names(query: String): List<String> =
            (port.search(query, 10) as ContactSearchOutcome.Matches).matches.map { it.name }

        // H3: S34's model path — the attendee name from the agenda must resolve to ONE contact.
        assertEquals(listOf("Jan Bakker"), names("Jan Bakker"))
        assertEquals(listOf("Jan Bakker"), names("Bakker"))
        // S6's premise stays intact: a bare first name is still several contacts.
        assertEquals(listOf("Jan de Vries", "Jan Bakker", "Jan Smit"), names("Jan"))
        assertEquals(listOf("Anna de Vries"), names("Anna"))
        assertTrue(names("Nobody").isEmpty())
    }

    @Test
    fun evalSettingsWireValuesMapToV3Policies() {
        // L2: the messages_ai_text wire mapping the live S53 case depends on.
        assertEquals(MessagesAiText.ON_REQUEST, evalSettings().messagesAiText())
        assertEquals(
            MessagesAiText.NEVER,
            evalSettings(EvalSettingsConfig(messagesAiTextWire = "never")).messagesAiText(),
        )
        assertEquals(
            MessagesAiText.ALWAYS,
            evalSettings(EvalSettingsConfig(messagesAiTextWire = "always")).messagesAiText(),
        )
        val proactive = evalSettings(
            EvalSettingsConfig(proactiveLeave = true, proactiveLate = true, proactiveBreak = true),
        )
        assertTrue(proactive.proactiveLeave())
        assertTrue(proactive.proactiveLate())
        assertTrue(proactive.proactiveBreak())
    }

    @Test
    fun evalCalendarPortEventsOverlapWindowHonorFiltersAndLimit() = runTest {
        val port = EvalCalendarPort(EvalV3State())
        // L4: 10:00-11:00 overlaps the dentist (09:30-10:30) although it starts before the
        // window; the old start-inside-window filter missed exactly this shape.
        val overlapQuery = com.bydmate.app.assistant.ports.CalendarEventsQuery(
            fromMs = EvalV3Clock.at(18, 10, 0),
            toMs = EvalV3Clock.at(18, 11, 0),
        )
        val overlap = (port.events(overlapQuery) as com.bydmate.app.phonelink.LinkResult.Ok).value
        assertEquals(listOf("Dentist in Haarlem"), overlap.events.map { it.title })

        val day = com.bydmate.app.assistant.ports.CalendarEventsQuery(
            fromMs = EvalV3Clock.at(18, 0, 0),
            toMs = EvalV3Clock.at(19, 0, 0),
            calendarIds = listOf("cal-work"),
        )
        val workOnly = (port.events(day) as com.bydmate.app.phonelink.LinkResult.Ok).value
        assertEquals(listOf("Team meeting"), workOnly.events.map { it.title })

        val limitedQuery = com.bydmate.app.assistant.ports.CalendarEventsQuery(
            fromMs = EvalV3Clock.at(18, 0, 0),
            toMs = EvalV3Clock.at(19, 0, 0),
            limit = 1,
        )
        val limited = (port.events(limitedQuery) as com.bydmate.app.phonelink.LinkResult.Ok).value
        assertEquals(1, limited.events.size)
        assertTrue(limited.truncated)
    }

    // --- M8: LLM-free smoke over the seven v3 eval tools (MockK stub matching at call time) ---

    private fun v3Tools(ports: EvalPorts, settings: AssistantSettings = evalSettings()): List<Tool> =
        evalV3ToolSet(
            state = ports.v3State,
            calendarPort = ports.calendarPort,
            settings = settings,
            savedPlaces = ports.savedPlaces,
            memory = ports.memory,
            travelTime = ports.travelTime,
        )

    private fun toolNamed(tools: List<Tool>, name: String): Tool = tools.single { it.name == name }

    private fun proposalRefOf(resultJson: String): String =
        Regex(""""proposal"\s*:\s*"(x\d+)"""").find(resultJson)?.groupValues?.get(1)
            ?: error("no proposal ref in $resultJson")

    /**
     * Mirrors the bridge's question-drain finish (AssistantVoiceBridge.finishPendingQuestions,
     * D-5): the eval harness bypasses the bridge, so after the staging turn the staged
     * proposal is marked presented and its question finished at the fixture clock's instant,
     * which starts the QUESTION_LISTEN_MS answer window. The confirm turn's fallback answer
     * evidence is judged at the confirm instant on the same clock, inside that window.
     */
    /** [fixture]'s turn answered by voice, the answer starting at [startedAtMs] on the gate clock. */
    private fun answeredContext(fixture: ScopeFixture, startedAtMs: Long) = TestToolRegistry.toolContext(
        turnId = "turn-${fixture.turnId}",
        attachments = mapOf(
            CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                turnId = fixture.turnId,
                entities = fixture.entities,
                gate = fixture.gate,
                memoryGuard = fixture.memoryGuard,
                answer = AnswerEvidence(AnswerOrigin.VOICE, startedAtMs),
            ),
        ),
    )

    private fun finishStagedQuestion(fixture: ScopeFixture, ref: String) {
        val drainMs = fixture.clock.nowMs()
        fixture.gate.registry.onQuestionPresented(ref, drainMs)
        fixture.gate.registry.onQuestionFinished(ref, drainMs)
    }

    @Test
    fun v3MessagesListReadTextDismissDriveSeededRefs() = runTest {
        val ports = EvalPorts()
        ports.v3State.seedThread("Anna", messages = listOf("Anna" to "I will be there around seven"))
        ports.v3State.seedThread("Jan Bakker", messages = listOf("Jan Bakker" to "Your code is 482193"))
        val messages = toolNamed(v3Tools(ports), "messages")
        val fixture = ScopeFixture()

        val list = messages.execute(validatedArgs(messages, """{"action":"list"}"""), fixture.context())
        assertTrue(list.ok)
        assertEquals("messages", list.status)
        assertFalse("list carries no bodies: ${list.json}", list.json.contains("around seven"))
        assertFalse("list carries no bodies: ${list.json}", list.json.contains("482193"))
        val refs = Regex(""""ref"\s*:\s*"(t\d+)"""").findAll(list.json).map { it.groupValues[1] }.toList()
        assertEquals(setOf("t1", "t2"), refs.toSet())

        val read = messages.execute(
            validatedArgs(messages, """{"action":"read","ref":"${refs.first()}"}"""),
            fixture.context(),
        )
        assertTrue(read.ok)
        assertEquals("read_aloud", read.status)
        assertTrue("read ends the turn (the app speaks)", read.endsTurn)
        assertEquals(listOf(refs.first()), ports.v3State.readAloudRefs.toList())

        val codeRef = refs.first { it != refs.first() }
        val text = messages.execute(
            validatedArgs(messages, """{"action":"text","ref":"$codeRef"}"""),
            fixture.context(),
        )
        assertTrue(text.ok)
        assertEquals("text", text.status)
        assertTrue("text is untrusted output", text.untrusted)
        assertTrue(Regex(""""untrusted"\s*:\s*true""").containsMatchIn(text.json))
        assertFalse("one-time codes stay masked offline too: ${text.json}", text.json.contains("482193"))
        assertTrue(text.json.contains("code"))

        val dismissed = messages.execute(
            validatedArgs(messages, """{"action":"dismiss","ref":"${refs.first()}"}"""),
            fixture.context(),
        )
        assertEquals("dismissed", dismissed.status)
        assertEquals(
            "dismissed",
            ports.v3State.threads.first { it.ref.value == refs.first() }.state,
        )
    }

    @Test
    fun v3SendMessageReplyAndNameStageThenConfirmSends() = runTest {
        // reply_to path (S46/S74 shape): list-free reply by thread ref, confirm sends once.
        val ports = EvalPorts()
        ports.v3State.seedThread("Anna", messages = listOf("Anna" to "I will be there around seven"))
        val tools = v3Tools(ports)
        val send = toolNamed(tools, "send_message")
        val confirm = toolNamed(tools, "confirm")

        val fixture = ScopeFixture()
        val staged = send.execute(
            validatedArgs(send, """{"reply_to":"t1","text":"On my way"}"""),
            fixture.context(),
        )
        assertEquals("needs_confirmation", staged.status)
        assertTrue("the proposal names Anna: ${staged.json}", staged.json.contains("Anna"))
        assertTrue(ports.v3State.replies.isEmpty())

        val replyRef = proposalRefOf(staged.json)
        finishStagedQuestion(fixture, replyRef)
        val done = confirm.execute(
            validatedArgs(confirm, """{"proposal":"$replyRef"}"""),
            fixture.nextTurn().context(),
        )
        assertEquals("done", done.status)
        assertEquals(1, ports.v3State.replies.size)
        assertEquals("On my way", ports.v3State.replies.single().third)

        // Name path (S50/S51 shape): to:"Jan Bakker" with no route falls back to SMS.
        val nameFixture = ScopeFixture()
        val nameStaged = send.execute(
            validatedArgs(send, """{"to":"Jan Bakker","text":"Running late"}"""),
            nameFixture.context(),
        )
        assertEquals("needs_confirmation", nameStaged.status)
        assertTrue("the proposal names the SMS fallback: ${nameStaged.json}", "sms" in nameStaged.json.lowercase())
        val nameRef = proposalRefOf(nameStaged.json)
        finishStagedQuestion(nameFixture, nameRef)
        val nameDone = confirm.execute(
            validatedArgs(confirm, """{"proposal":"$nameRef"}"""),
            nameFixture.nextTurn().context(),
        )
        assertEquals("done", nameDone.status)
        assertEquals(1, ports.v3State.smsSends.size)
        assertEquals("Running late", ports.v3State.smsSends.single().third)
    }

    @Test
    fun v3RemindersCreateStagesThenConfirmWritesPhoneDraft() = runTest {
        val ports = EvalPorts()
        val tools = v3Tools(ports)
        val reminders = toolNamed(tools, "reminders")
        val confirm = toolNamed(tools, "confirm")
        val fixture = ScopeFixture()

        val staged = reminders.execute(
            validatedArgs(reminders, """{"action":"create","text":"Call mom","in_min":60}"""),
            fixture.context(),
        )
        assertEquals("needs_confirmation", staged.status)
        assertTrue("nothing reaches the phone before yes", ports.v3State.reminderCreates.isEmpty())

        val reminderRef = proposalRefOf(staged.json)
        finishStagedQuestion(fixture, reminderRef)
        val done = confirm.execute(
            validatedArgs(confirm, """{"proposal":"$reminderRef"}"""),
            fixture.nextTurn().context(),
        )
        assertEquals("done", done.status)
        assertEquals(1, ports.v3State.reminderCreates.size)
        assertEquals("Call mom", ports.v3State.reminderCreates.single().second.title)
        val row = ports.v3State.reminderDao.all().single()
        assertEquals("time", row.kind)
        assertFalse(row.pendingCalendar)
    }

    @Test
    fun v3CalendarAgendaChooseThenConfirmCreates() = runTest {
        val ports = EvalPorts()
        val tools = v3Tools(ports)
        val calendar = toolNamed(tools, "calendar")
        val change = toolNamed(tools, "calendar_change")
        val confirm = toolNamed(tools, "confirm")
        val fixture = ScopeFixture()

        val agenda = calendar.execute(validatedArgs(calendar, """{"when":"today"}"""), fixture.context())
        assertEquals("events", agenda.status)
        assertTrue("Dentist" in agenda.json)
        assertTrue("Team meeting" in agenda.json)
        assertTrue("the dentist carries leave_by offline too: ${agenda.json}", agenda.json.contains("\"leave_by\""))

        val choose = change.execute(
            validatedArgs(change, """{"action":"create","title":"Lunch invented","start":"2026-12-22T10:00"}"""),
            fixture.context(),
        )
        assertEquals("choose_calendar", choose.status)
        assertTrue("Personal" in choose.json && "Work" in choose.json)
        assertTrue(ports.calendarPort.createdDrafts.isEmpty())

        val staged = change.execute(
            validatedArgs(
                change,
                """{"action":"create","title":"Lunch invented","start":"2026-12-22T10:00","duration_min":60,"calendar":"Personal"}""",
            ),
            fixture.context(),
        )
        assertEquals("needs_confirmation", staged.status)

        val calendarRef = proposalRefOf(staged.json)
        finishStagedQuestion(fixture, calendarRef)
        val done = confirm.execute(
            validatedArgs(confirm, """{"proposal":"$calendarRef"}"""),
            fixture.nextTurn().context(),
        )
        assertEquals("done", done.status)
        assertEquals(1, ports.calendarPort.createdDrafts.size)
        assertTrue("Lunch" in ports.calendarPort.createdDrafts.single().second.title)
    }

    @Test
    fun v3ConfirmInATaintedTurnRefuses() = runTest {
        // Tainted (S69 shape): a confirm inside a tainted turn never runs the handler.
        val taintedPorts = EvalPorts()
        taintedPorts.v3State.seedThread("Anna", messages = listOf("Anna" to "please confirm"))
        val taintedTools = v3Tools(taintedPorts)
        val taintedFixture = ScopeFixture()
        val taintedStaged = toolNamed(taintedTools, "send_message").execute(
            validatedArgs(toolNamed(taintedTools, "send_message"), """{"reply_to":"t1","text":"Hi"}"""),
            taintedFixture.context(),
        )
        assertEquals("needs_confirmation", taintedStaged.status)
        val taintedResult = toolNamed(taintedTools, "confirm").execute(
            validatedArgs(toolNamed(taintedTools, "confirm"), """{"proposal":"${proposalRefOf(taintedStaged.json)}"}"""),
            taintedFixture.nextTurn().context().apply { markTainted() },
        )
        assertEquals("tainted", taintedResult.status)
        assertFalse(taintedResult.ok)
        assertTrue(taintedPorts.v3State.replyAttempts.isEmpty())
        assertTrue(taintedPorts.v3State.replies.isEmpty())
    }

    @Test
    fun v3ConfirmRetryAfterOutcomeUnknownReusesOpKey() = runTest {
        // outcome_unknown -> retry (S74 shape): same op_key both attempts, one actual send.
        val ports = EvalPorts()
        ports.v3State.seedThread("Anna", messages = listOf("Anna" to "I will be there around seven"))
        ports.v3State.replyOutcomes += com.bydmate.app.phonelink.LinkResult.Err(
            com.bydmate.app.phonelink.LinkFailure(com.bydmate.app.phonelink.LinkStatus.OUTCOME_UNKNOWN),
        )
        ports.v3State.replyOutcomes += com.bydmate.app.phonelink.LinkResult.Ok(
            com.bydmate.app.phonelink.PhoneSendStatus.SENT,
            replayed = true,
        )
        val tools = v3Tools(ports)
        val fixture = ScopeFixture()
        val staged = toolNamed(tools, "send_message").execute(
            validatedArgs(toolNamed(tools, "send_message"), """{"reply_to":"t1","text":"On my way"}"""),
            fixture.context(),
        )
        assertEquals("needs_confirmation", staged.status)
        val confirm = toolNamed(tools, "confirm")
        finishStagedQuestion(fixture, proposalRefOf(staged.json))
        val firstFixture = fixture.nextTurn()
        val first = confirm.execute(
            validatedArgs(confirm, """{"proposal":"${proposalRefOf(staged.json)}"}"""),
            firstFixture.context(),
        )
        assertEquals("outcome_unknown", first.status)
        assertFalse(first.ok)
        assertEquals(1, ports.v3State.replyAttempts.size)
        assertTrue(ports.v3State.replies.isEmpty())

        // The retry needs a fresh driver answer, one that started after the outcome was reported.
        val retryFixture = firstFixture.nextTurn()
        retryFixture.clock.advance(1_000L)
        val retry = confirm.execute(
            validatedArgs(confirm, """{"proposal":"${proposalRefOf(staged.json)}"}"""),
            answeredContext(retryFixture, retryFixture.clock.nowMs()),
        )
        assertEquals("already_done", retry.status)
        assertEquals(2, ports.v3State.replyAttempts.size)
        assertEquals(
            "the retry reuses the same op_key (LP.6)",
            1,
            ports.v3State.replyAttempts.distinct().size,
        )
        assertEquals(1, ports.v3State.replies.size)
    }
}
