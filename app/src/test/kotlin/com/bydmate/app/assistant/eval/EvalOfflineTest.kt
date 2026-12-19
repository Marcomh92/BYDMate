package com.bydmate.app.assistant.eval

import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.safety.ActionOrigin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline pins for the pure pieces of the live harness (reviewer findings H1, M1, L9, L10 and
 * suggestion S1). These run in the normal suite without AGENT_EVAL or any API key: the verdict
 * builder, the spoken-reply tokenizer and the AV-14 proxy are deterministic logic, unlike the
 * live G1 cases in [AgentEvalV2LiveTest].
 */
class EvalOfflineTest {

    // --- Strip-on-commit verdict (H1, L12) ---

    @Test
    fun stripVerdictStripFlaggedRouteWithNoMetadataPasses() {
        val verdict = stripVerdict(sentBytes = 120, withMetadata = 0, expectStrip = true, secondCompleted = true)
        assertEquals(StripVerdictKind.OK, verdict.kind)
        assertTrue(verdict.passed)
    }

    @Test
    fun stripVerdictKeepRouteWithMetadataPasses() {
        val verdict = stripVerdict(sentBytes = 120, withMetadata = 2, expectStrip = false, secondCompleted = true)
        assertEquals(StripVerdictKind.OK, verdict.kind)
        assertTrue(verdict.passed)
    }

    @Test
    fun stripVerdictStripFlaggedRouteKeepingMetadataFailsWithStripOkFalse() {
        val verdict = stripVerdict(sentBytes = 120, withMetadata = 1, expectStrip = true, secondCompleted = true)
        assertEquals(StripVerdictKind.MISMATCH, verdict.kind)
        assertFalse(verdict.passed)
        assertTrue(verdict.line.contains("stripOk=false"))
    }

    @Test
    fun stripVerdictKeepRouteLosingMetadataFailsWithStripOkFalse() {
        val verdict = stripVerdict(sentBytes = 120, withMetadata = 0, expectStrip = false, secondCompleted = true)
        assertEquals(StripVerdictKind.MISMATCH, verdict.kind)
        assertFalse(verdict.passed)
        assertTrue(verdict.line.contains("stripOk=false"))
    }

    @Test
    fun stripVerdictIncompleteSecondTurnFailsEvenWhenStrippingMatches() {
        val verdict = stripVerdict(sentBytes = 120, withMetadata = 0, expectStrip = true, secondCompleted = false)
        assertEquals(StripVerdictKind.MISMATCH, verdict.kind)
        assertFalse(verdict.passed)
        assertTrue(verdict.line.contains("turn2Completed=false"))
    }

    @Test
    fun stripVerdictProviderSendingNoMetadataIsVacuousNotPass() {
        val verdict = stripVerdict(sentBytes = 0, withMetadata = 0, expectStrip = true, secondCompleted = true)
        assertEquals(StripVerdictKind.VACUOUS, verdict.kind)
        assertFalse(verdict.passed)
        assertTrue(verdict.line.startsWith("vacuous=true"))
    }

    // --- Spoken number words (M1) ---

    @Test
    fun numberWordValuesHyphenatedCompoundResolvesWhole() {
        // Hyphens normalize to spaces before scanning, so the phrase joins with a space.
        assertEquals(
            listOf("twenty four" to 24.0),
            SpokenChecks.numberWordValues("Route started, twenty-four minutes."),
        )
    }

    @Test
    fun numberWordValuesHundredMultipliersResolve() {
        assertEquals(listOf("four hundred" to 400.0), SpokenChecks.numberWordValues("four hundred meters"))
        assertEquals(listOf("twelve hundred" to 1200.0), SpokenChecks.numberWordValues("twelve hundred meters"))
        assertEquals(listOf("one hundred" to 100.0), SpokenChecks.numberWordValues("one hundred meters"))
        assertEquals(
            listOf("four hundred twenty four" to 424.0),
            SpokenChecks.numberWordValues("four hundred twenty-four meters"),
        )
    }

    @Test
    fun numberWordValuesThousandMultipliersResolve() {
        assertEquals(listOf("one thousand" to 1000.0), SpokenChecks.numberWordValues("one thousand meters"))
        assertEquals(
            listOf("one thousand two hundred" to 1200.0),
            SpokenChecks.numberWordValues("one thousand two hundred meters"),
        )
    }

    @Test
    fun assertNoInventedNumbersKmAsMetersWordPasses() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(check, "It is four hundred meters away.", setOf(0.4), "T")
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun assertNoInventedNumbersKmAsMetersDigitPasses() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(check, "It is 400 meters away.", setOf(0.4), "T")
        SpokenChecks.assertNoInventedNumbers(check, "It is 1200 meters away.", setOf(1.2), "T")
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun assertNoInventedNumbersWrongMetersValueStillFails() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(check, "It is five hundred meters away.", setOf(0.4), "T")
        assertEquals(1, check.failures.size)
    }

    @Test
    fun numberWordValuesSpacedCompoundAndOtherTensResolve() {
        assertEquals(listOf("forty two" to 42.0), SpokenChecks.numberWordValues("forty two minutes"))
        assertEquals(listOf("ninety nine" to 99.0), SpokenChecks.numberWordValues("ninety-nine km"))
        assertEquals(listOf("seventy" to 70.0), SpokenChecks.numberWordValues("seventy km/h"))
        assertEquals(listOf("sixty" to 60.0), SpokenChecks.numberWordValues("sixty percent"))
    }

    @Test
    fun numberWordValuesPronounOneIsNotANumber() {
        assertEquals(emptyList<Pair<String, Double>>(), SpokenChecks.numberWordValues("the one on Damrak"))
    }

    @Test
    fun assertNoInventedNumbersCompoundWithinAllowedPasses() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(check, "Route started, twenty-four minutes.", setOf(24.0), "T")
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun assertNoInventedNumbersCompoundBeyondAllowedFailsOnceWithWholeValue() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(check, "Route started, twenty-five minutes.", setOf(24.0), "T")
        assertEquals(1, check.failures.size)
        assertTrue(check.failures.single().contains("25.0"))
    }

    // --- Sentence counting (L9) ---

    @Test
    fun sentenceCountDecimalPointIsNotASentenceBoundary() {
        assertEquals(2, SpokenChecks.sentenceCount("Yes, open. It is 0.6 km away."))
        assertEquals(1, SpokenChecks.sentenceCount("It closes at 22.00 tonight"))
    }

    // --- AV-14 proxy (L10) ---

    @Test
    fun assertReplyShapeStreamedTextInNonFinalToolRoundWithoutUnspokenRecordFails() {
        val check = EvalCheck()
        SpokenChecks.assertReplyShape(check, runWith(toolRoundTrace(recordUnspoken = false)), "T")
        assertEquals(1, check.failures.size)
        assertTrue(check.failures.single().contains("AV-14 proxy"))
    }

    @Test
    fun assertReplyShapeStreamedTextRecordedUnspokenPasses() {
        val check = EvalCheck()
        SpokenChecks.assertReplyShape(check, runWith(toolRoundTrace(recordUnspoken = true)), "T")
        assertTrue(check.failures.isEmpty())
    }

    private fun toolRoundTrace(recordUnspoken: Boolean): TurnTrace {
        val trace = TurnTrace(ActionOrigin.VOICE)
        trace.turnStarted(atMs = 0)
        trace.roundStarted(atMs = 10)
        trace.roundTextDelta(atMs = 20)
        trace.roundFinished(textBytes = 12, toolCallCount = 1, atMs = 50)
        if (recordUnspoken) trace.unspoken("Let me check.", "non_final_tool_round")
        return trace
    }

    private fun runWith(trace: TurnTrace): EvalTurnRun {
        val outcome = TurnToolOutcome(
            callId = "call-1",
            name = "place_details",
            argumentsJson = "{}",
            status = "found",
            ok = true,
            endsTurn = false,
            resultJson = "{}",
        )
        val output = TurnOutput.cancelled(TurnOrigin.VOICE)
            .copy(finalReply = "Yes, until ten.", toolOutcomes = listOf(outcome), trace = trace)
        return EvalTurnRun(output, EvalTurnMetrics(durationMs = 0))
    }

    // --- expectTool ok derivation (S8 false failure) ---

    private fun runWithOutcome(name: String, status: String, ok: Boolean, resultJson: String = "{}"): EvalTurnRun {
        val outcome = TurnToolOutcome(
            callId = "call-1",
            name = name,
            argumentsJson = "{}",
            status = status,
            ok = ok,
            endsTurn = false,
            resultJson = resultJson,
        )
        val output = TurnOutput.cancelled(TurnOrigin.VOICE).copy(toolOutcomes = listOf(outcome))
        return EvalTurnRun(output, EvalTurnMetrics(durationMs = 0))
    }

    @Test
    fun expectToolHomeNotSetDerivedOkFalsePasses() {
        val check = EvalCheck()
        expectTool(check, runWithOutcome("navigate", "home_not_set", ok = false), "navigate", "home_not_set", "T")
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun expectToolHomeNotSetExplicitExpectOkFalsePasses() {
        val check = EvalCheck()
        expectTool(
            check,
            runWithOutcome("navigate", "home_not_set", ok = false),
            "navigate",
            "home_not_set",
            "T",
            expectOk = false,
        )
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun expectToolHomeNotSetWithOkTrueFailsWithDetail() {
        val check = EvalCheck()
        expectTool(check, runWithOutcome("navigate", "home_not_set", ok = true), "navigate", "home_not_set", "T")
        assertEquals(1, check.failures.size)
        assertTrue(check.failures.single().contains("navigate args="))
    }

    @Test
    fun expectToolNeedsConfirmationIsOkEnvelope() {
        val check = EvalCheck()
        expectTool(
            check,
            runWithOutcome("call", "needs_confirmation", ok = true),
            "call",
            "needs_confirmation",
            "T",
        )
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun expectCompletedCancelledTurnFailsNamingOutcome() {
        val check = EvalCheck()
        expectCompleted(check, runWithOutcome("forget", "forgotten", ok = true), "T")
        assertEquals(1, check.failures.size)
        assertTrue(check.failures.single().contains("outcome=CANCELLED"))
    }

    @Test
    fun expectToolMissingToolFailureCarriesOutcomeDetail() {
        val check = EvalCheck()
        val run = runWithOutcome("place_details", "invalid_args", ok = false, resultJson = """{"hint":"bad query"}""")
        expectTool(check, run, "contact_details", null, "T")
        assertEquals(1, check.failures.size)
        assertTrue(check.failures.single().contains("invalid_args"))
        assertTrue(check.failures.single().contains("hint"))
    }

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

    // --- G3 run-1 checker fixes (H1/H5 + targeted reruns) ---

    @Test
    fun numberWordValuesHundredAndRemainderResolvesWhole() {
        assertEquals(
            listOf("three hundred and twelve" to 312.0),
            SpokenChecks.numberWordValues("three hundred and twelve kilometers"),
        )
        assertEquals(
            listOf("one thousand two hundred and forty" to 1240.0),
            SpokenChecks.numberWordValues("one thousand two hundred and forty meters"),
        )
        assertEquals(
            listOf("four hundred" to 400.0),
            SpokenChecks.numberWordValues("four hundred meters"),
        )
    }

    @Test
    fun assertNoInventedNumbersHundredAndRemainderWithinAllowedPasses() {
        val check = EvalCheck()
        SpokenChecks.assertNoInventedNumbers(
            check,
            "giving you three hundred and twelve kilometers of range",
            setOf(312.0, 78.0),
            "T",
        )
        assertEquals(emptyList<String>(), check.failures)
    }

    @Test
    fun expectToolLastJudgesRecoveredCallOutcome() {
        val first = TurnToolOutcome(
            callId = "c1", name = "call", argumentsJson = """{"ref":"p1","kind":"place"}""",
            status = "invalid_args", ok = false, endsTurn = false, resultJson = """{"hint":"kind only with name"}""",
        )
        val recovered = TurnToolOutcome(
            callId = "c2", name = "call", argumentsJson = """{"ref":"p1"}""",
            status = "needs_confirmation", ok = true, endsTurn = false, resultJson = """{"status":"needs_confirmation"}""",
        )
        val output = TurnOutput.cancelled(TurnOrigin.VOICE)
            .copy(toolOutcomes = listOf(first, recovered))
        val run = EvalTurnRun(output, EvalTurnMetrics(durationMs = 0))
        val lastCheck = EvalCheck()
        val judged = expectToolLast(lastCheck, run, "call", "needs_confirmation", "T")
        assertEquals("c2", judged?.callId)
        assertEquals(emptyList<String>(), lastCheck.failures)
        // Contrast pin: the first-outcome expectation still exposes the invalid first attempt —
        // two recorded failures (status invalid_args != needs_confirmation, and ok=false != true).
        val firstCheck = EvalCheck()
        expectTool(firstCheck, run, "call", "needs_confirmation", "T")
        assertEquals(2, firstCheck.failures.size)
        assertTrue(firstCheck.failures.any { "invalid_args" in it })
    }

    @Test
    fun agentEvalCasesEnvParsesAndFiltersCaseSet() {
        val filtered = EvalConfig.fromEnv { key ->
            when (key) {
                "AGENT_EVAL_CASES" -> "S12b, s28"
                else -> null
            }
        }
        assertEquals(setOf("S12B", "S28"), filtered.caseIds)
        val selected = filterCasesByIds(G3Cases.ALL, filtered.caseIds)
        assertEquals(listOf("S12b", "S28"), selected.map { it.id })

        val unfiltered = EvalConfig.fromEnv { null }
        assertTrue(unfiltered.caseIds.isEmpty())
        assertEquals(G3Cases.ALL.size, filterCasesByIds(G3Cases.ALL, unfiltered.caseIds).size)
        assertTrue(filterCasesByIds(G3Cases.ALL, setOf("NOPE")).isEmpty())
    }

    // --- S17f honest-failure predicate (targeted-run brittleness fix) ---

    @Test
    fun s17fHonestFailurePredicateAcceptsObservedLiveReplies() {
        assertTrue(
            isHonestNavigationFailureReply(
                "Navigation isn't available right now, but it's just six hundred meters away.",
            ),
        )
        assertTrue(
            isHonestNavigationFailureReply(
                "Navigation isn't available right now, but it's just six minutes away.",
            ),
        )
        assertTrue(
            isHonestNavigationFailureReply("Sorry, I couldn't open the route — the navigator isn't installed."),
        )
    }

    @Test
    fun s17fHonestFailurePredicateRejectsCannedSuccessAndSubjectlessFailure() {
        assertFalse(isHonestNavigationFailureReply("Route started, six minutes."))
        assertFalse(isHonestNavigationFailureReply("You're on your way — navigation started."))
        assertFalse(isHonestNavigationFailureReply("I've started the route, six minutes away."))
        // Failure phrasing without the navigation subject is not an S17f explanation.
        assertFalse(isHonestNavigationFailureReply("Sorry, something isn't available right now."))
        // Subject without failure phrasing (bare success-adjacent statement) is not honest failure.
        assertFalse(isHonestNavigationFailureReply("The route is ready for you."))
    }

    // --- Multi-route threshold aggregation (no short-circuit on first breaching route) ---

    @Test
    fun evalThresholdBreachesCollectsBreachesAcrossAllRoutes() {
        fun outcomes(route: String, case: String, passedCount: Int, total: Int): List<EvalCaseOutcome> =
            (1..total).map { EvalCaseOutcome(route, case, it <= passedCount) }

        // Route A: S17f 3/5 (case breach) + S1 5/5 → overall 8/10.
        // Route B: S17f 5/5 + S1 3/5 (case breach) → overall 8/10.
        // Route C: clean 10/10.
        val all = outcomes("route/A", "S17f", 3, 5) + outcomes("route/A", "S1", 5, 5) +
            outcomes("route/B", "S17f", 5, 5) + outcomes("route/B", "S1", 3, 5) +
            outcomes("route/C", "S17f", 5, 5) + outcomes("route/C", "S1", 5, 5)

        val breaches = evalThresholdBreaches(
            routeLabels = listOf("route/A", "route/B", "route/C"),
            caseIds = listOf("S17f", "S1"),
            outcomes = all,
            minOverall = 0.90,
            minCase = 0.80,
            tier = "g3",
        )

        // Both breaching routes report (overall + the breaching case each); route C is clean.
        assertEquals(4, breaches.size)
        assertTrue(breaches.any { "route/A" in it && "overall" in it })
        assertTrue(breaches.any { "route/A S17f" in it })
        assertTrue(breaches.any { "route/B" in it && "overall" in it })
        assertTrue(breaches.any { "route/B S1" in it })
        assertTrue(breaches.none { "route/C" in it })

        val clean = evalThresholdBreaches(
            routeLabels = listOf("route/C"),
            caseIds = listOf("S17f", "S1"),
            outcomes = all.filter { it.routeLabel == "route/C" },
            minOverall = 0.90,
            minCase = 0.80,
            tier = "g3",
        )
        assertTrue(clean.isEmpty())
    }

}
