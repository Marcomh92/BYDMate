package com.bydmate.app.assistant.eval

import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.safety.ActionOrigin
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
        assertEquals("g3", g3.tier)
        assertTrue(g3.isFullSet)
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
        assertEquals(26, session.tools.size)
        assertTrue(session.tools.map { it.name }.containsAll(listOf("vehicle_status", "web_search", "end_conversation")))
    }
}
