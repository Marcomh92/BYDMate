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
 * Offline pins for the eval harness configuration (AGENT_EVAL_* env parsing, routes
 * and strip defaults), the HTTP-body printout and the threshold aggregation. Split
 * out of [EvalOfflineTest] (detekt LargeClass); the tests are unchanged.
 */
class EvalConfigOfflineTest {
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

    // --- HTTP body in the live printout (deferred Phase A Low) ---

    @Test
    fun evalHttpBodyForPrintCapsLengthAndIgnoresBlank() {
        assertEquals(null, evalHttpBodyForPrint(null))
        assertEquals(null, evalHttpBodyForPrint("   "))
        assertEquals("bad request", evalHttpBodyForPrint("bad request"))
        val longBody = "x".repeat(600)
        val printed = evalHttpBodyForPrint(longBody)
        assertEquals(EVAL_HTTP_BODY_MAX_CHARS, printed!!.length)
        assertTrue(printed.endsWith("..."))
        assertEquals(com.bydmate.app.assistant.llm.LlmError.Http.MAX_BODY_CHARS, EVAL_HTTP_BODY_MAX_CHARS)
    }

    @Test
    fun evalHttpBodyForPrintShowsExtractedErrorFieldsNotEchoedPrompt() {
        // Round-3 C3: LlmError.Http reduces a JSON body to error.message /
        // metadata.raw / metadata.provider_name before the harness prints it, so
        // the live printout never carries echoed prompt text.
        val extracted = com.bydmate.app.assistant.llm.LlmError.Http(
            400,
            body = """{"error":{"message":"bad field x",""" +
                """"metadata":{"raw":"raw detail","provider_name":"prov-y"}},""" +
                """"prompt":"ECHOED PROMPT SECRET"}""",
        ).body
        val printed = evalHttpBodyForPrint(extracted)
        assertEquals("bad field x raw detail prov-y", printed)
        assertFalse(printed!!.contains("ECHOED PROMPT"))

        // JSON without an error object yields no body, so the print carries none.
        val noError = com.bydmate.app.assistant.llm.LlmError.Http(
            400,
            body = """{"detail":"only detail"}""",
        ).body
        assertEquals(null, evalHttpBodyForPrint(noError))

        // A JSON-null message renders empty, never the text "null", in the printout.
        val nullMessage = com.bydmate.app.assistant.llm.LlmError.Http(
            400,
            body = """{"error":{"message":null,"metadata":{"provider_name":"prov-z"}}}""",
        ).body
        assertEquals("prov-z", evalHttpBodyForPrint(nullMessage))
    }

    @Test
    fun turnMetricsLineCarriesHttpBodyWhenPresent() {
        val withBody = EvalTurnMetrics(durationMs = 5, failure = "bad_request", httpBody = "{\"error\":\"nope\"}")
        assertTrue(withBody.line().contains("httpBody={\"error\":\"nope\"}"))
        val without = EvalTurnMetrics(durationMs = 5)
        assertFalse(without.line().contains("httpBody"))
    }

    // --- Canonical eval route (D2): AGENT_EVAL_MODELS + strip defaults ---

    @Test
    fun evalConfigModelsDefaultToMuseAndHonorCanonicalKnob() {
        fun envOf(vars: Map<String, String>): (String) -> String? = { key -> vars[key] }
        val base = mapOf("OPENROUTER_API_KEY" to "sk-test")

        val defaulted = EvalConfig.fromEnv(envOf(base))
        assertEquals(listOf("meta/muse-ember-1.1"), defaulted.models)
        assertEquals(listOf("meta/muse-ember-1.1"), defaulted.routes.map { it.model })

        val canonical = EvalConfig.fromEnv(envOf(base + ("AGENT_EVAL_MODELS" to "meta/muse-ember-1.1, google/gemini-3.5-flash-lite")))
        assertEquals(listOf("meta/muse-ember-1.1", "google/gemini-3.5-flash-lite"), canonical.models)

        // Precedence: the canonical knob wins over the legacy list when both are set.
        val both = EvalConfig.fromEnv(envOf(base + mapOf("AGENT_EVAL_MODELS" to "a/model", "AGENT_EVAL_MODEL" to "b/model")))
        assertEquals(listOf("a/model"), both.models)

        // Legacy knob alone still works (existing operator scripts).
        val legacy = EvalConfig.fromEnv(envOf(base + ("AGENT_EVAL_MODEL" to "google/gemini-3.5-flash-lite")))
        assertEquals(listOf("google/gemini-3.5-flash-lite"), legacy.models)

        // Blank/whitespace entries never become routes.
        val sparse = EvalConfig.fromEnv(envOf(base + ("AGENT_EVAL_MODELS" to " , meta/muse-ember-1.1, ")))
        assertEquals(listOf("meta/muse-ember-1.1"), sparse.models)

        // Duplicates collapse (order preserved): one route/label per model, never two.
        val duped = EvalConfig.fromEnv(envOf(base + ("AGENT_EVAL_MODELS" to "meta/muse-ember-1.1,meta/muse-ember-1.1")))
        assertEquals(listOf("meta/muse-ember-1.1"), duped.models)
        assertEquals(1, duped.routes.size)
    }

    @Test
    fun evalConfigFromEnvGoogleAppendRunsEffortTierAndAcceptanceLabels() {
        fun envOf(vars: Map<String, String>): (String) -> String? = { key -> vars[key] }
        val bothKeys = mapOf(
            "OPENROUTER_API_KEY" to "sk-test",
            "GOOGLE_API_KEY" to "g-test",
            "AGENT_EVAL_MODELS" to "meta/muse-ember-1.1",
        )
        // Google append: routes gain the Google-direct route, models stays the OpenRouter list.
        val withGoogle = EvalConfig.fromEnv(envOf(bothKeys))
        assertEquals(listOf("meta/muse-ember-1.1"), withGoogle.models)
        assertEquals(
            listOf("openrouter/meta/muse-ember-1.1", "google/gemini-3.5-flash-lite"),
            withGoogle.routes.map { it.label },
        )
        // Runs: clamped to 1..20, default 1, garbage falls back to the default.
        assertEquals(1, withGoogle.runs)
        assertEquals(20, EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_RUNS" to "99"))).runs)
        assertEquals(1, EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_RUNS" to "abc"))).runs)
        // Reasoning effort: default minimal, explicit value honored.
        assertEquals("minimal", withGoogle.reasoningEffort)
        assertEquals(
            "high",
            EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_REASONING_EFFORT" to "high"))).reasoningEffort,
        )
        // Tier: AGENT_EVAL_TIER wins; AGENT_EVAL_FULL=1 alone means g3.
        assertEquals("g3", EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_TIER" to "g3"))).tier)
        assertEquals("g3", EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_FULL" to "1"))).tier)
        assertEquals("g1", withGoogle.tier)
        // Acceptance labels: unfiltered g3 gates only on the OpenRouter (AGENT_EVAL_MODELS)
        // routes — the Google-direct route runs but never gates acceptance; other runs gate all.
        val g3 = EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_TIER" to "g3")))
        assertEquals(listOf("openrouter/meta/muse-ember-1.1"), g3.acceptanceRouteLabels())
        assertEquals(withGoogle.routes.map { it.label }, withGoogle.acceptanceRouteLabels())
        val g3Filtered = EvalConfig.fromEnv(envOf(bothKeys + mapOf("AGENT_EVAL_TIER" to "g3", "AGENT_EVAL_CASES" to "S17")))
        assertEquals(withGoogle.routes.map { it.label }, g3Filtered.acceptanceRouteLabels())
    }

    @Test
    fun v3TierSelectsV3CasesAndKeepsV2TiersUnchanged() {
        fun configOf(vars: Map<String, String>): EvalConfig =
            EvalConfig.fromEnv { key -> vars[key] }
        val base = mapOf("AGENT_EVAL" to "1")

        // P14-U4: AGENT_EVAL_TIER=v3 (script mode `v3`) selects the S31-S80 live set; the
        // tier value is trimmed/lower-cased like every other tier knob.
        val v3 = configOf(base + ("AGENT_EVAL_TIER" to " V3 "))
        assertEquals("v3", v3.tier)
        assertTrue(v3.isV3Set)
        assertTrue(v3.isFullSet)
        val v3Selected = selectEvalCases(v3)
        assertEquals(V3Cases.ALL.map { it.id }, v3Selected.map { it.id })
        assertEquals(58, v3Selected.size)
        assertEquals("S31", v3Selected.first().id)
        assertEquals("S80", v3Selected.last().id)
        assertTrue(v3Selected.none { it.id == "S75" })

        // v2 selection is unchanged: g1 -> G1 spike set, g3 -> full S1-S30 set, and an
        // unknown tier still folds back to g1 rather than selecting anything else.
        val g1 = configOf(base)
        assertEquals("g1", g1.tier)
        assertFalse(g1.isV3Set)
        assertFalse(g1.isFullSet)
        assertEquals(G1Cases.ALL.map { it.id }, selectEvalCases(g1).map { it.id })
        val g3 = configOf(base + ("AGENT_EVAL_TIER" to "g3"))
        assertFalse(g3.isV3Set)
        assertTrue(g3.isFullSet)
        assertEquals(G3Cases.ALL.map { it.id }, selectEvalCases(g3).map { it.id })
        val unknown = configOf(base + ("AGENT_EVAL_TIER" to "v9"))
        assertEquals("g1", unknown.tier)
        assertEquals(G1Cases.ALL.map { it.id }, selectEvalCases(unknown).map { it.id })

        // AGENT_EVAL_FULL=1 still means g3 (never v3), and an explicit v3 wins over it.
        assertEquals("g3", configOf(base + ("AGENT_EVAL_FULL" to "1")).tier)
        assertEquals(
            "v3",
            configOf(base + mapOf("AGENT_EVAL_TIER" to "v3", "AGENT_EVAL_FULL" to "1")).tier,
        )

        // Id filtering over the v3 set keeps the pre-P14-U4 helper behavior.
        val selected = filterCasesByIds(V3Cases.ALL, setOf("S35", "S35B", "S80"))
        assertEquals(listOf("S35", "S35b", "S80"), selected.map { it.id })
    }

    @Test
    fun v3TierUsesFullSetFloorsAndAcceptanceRoutes() {
        fun envOf(vars: Map<String, String>): (String) -> String? = { key -> vars[key] }
        val bothKeys = mapOf(
            "OPENROUTER_API_KEY" to "sk-test",
            "GOOGLE_API_KEY" to "g-test",
            "AGENT_EVAL_MODELS" to "meta/muse-ember-1.1",
        )
        val v3 = EvalConfig.fromEnv(envOf(bothKeys + ("AGENT_EVAL_TIER" to "v3")))
        // Full-set floors (G7: >=90% overall, no case <80% at 5 runs) feed off isFullSet.
        assertEquals(EvalThresholds(0.90, 0.80), resolveEvalThresholds(runs = 5, isFullSet = v3.isFullSet))
        // Unfiltered v3 gates acceptance on the configured OpenRouter routes only (a stray
        // Google-direct route runs and prints but never gates), mirroring G3; a filtered
        // v3 diagnostic gates on every route it ran.
        assertEquals(listOf("openrouter/meta/muse-ember-1.1"), v3.acceptanceRouteLabels())
        val v3Filtered = EvalConfig.fromEnv(
            envOf(bothKeys + mapOf("AGENT_EVAL_TIER" to "v3", "AGENT_EVAL_CASES" to "S31-S40")),
        )
        assertEquals(v3.routes.map { it.label }, v3Filtered.acceptanceRouteLabels())
    }

    @Test
    fun filterCasesByIdsExpandsInclusiveRangesMixedWithIds() {
        // Ranges are inclusive on the scenario number, so suffix variants inside the
        // numeric span run too (S35b and the Dutch S35nl inside S31-S35) — unlike an
        // exact id (see below). The Dutch twins (S31nl etc., W-19 TST-3) carry the same
        // scenario number as their English base, so ranges pull them in as well.
        val ranged = filterCasesByIds(V3Cases.ALL, setOf("S31-S35"))
        assertEquals(
            listOf("S31", "S31nl", "S32", "S32nl", "S33", "S33nl", "S34", "S35", "S35nl", "S35b"),
            ranged.map { it.id },
        )

        // Mixed ids + ranges keep set order (not filter order) and never duplicate.
        val mixed = filterCasesByIds(V3Cases.ALL, setOf("S80", "s41-s42", "S31-S33", "S32"))
        assertEquals(
            listOf("S31", "S31nl", "S32", "S32nl", "S33", "S33nl", "S41", "S41b", "S42", "S80"),
            mixed.map { it.id },
        )

        // An exact id stays exact: S35 never pulls in S35b (or S35nl).
        assertEquals(listOf("S35"), filterCasesByIds(V3Cases.ALL, setOf("S35")).map { it.id })

        // The `..` separator and whitespace inside a token parse the same as `-`.
        assertEquals(
            listOf("S31", "S31nl", "S32", "S32nl"),
            filterCasesByIds(V3Cases.ALL, setOf("S31..S32")).map { it.id },
        )
        assertEquals(
            listOf("S31", "S31nl", "S32", "S32nl", "S33", "S33nl"),
            filterCasesByIds(V3Cases.ALL, setOf(" S31 - S33 ")).map { it.id },
        )

        // Ranges also widen a v2 set (an S1-S30 regression filter), suffix cases included.
        val g3Ranged = filterCasesByIds(G3Cases.ALL, setOf("S1-S2"))
        assertEquals(listOf("S1", "S1b", "S2", "S2b"), g3Ranged.map { it.id })
    }

    @Test
    fun filterCasesByIdsRangesRejectReversedMalformedAndUnknownTokens() {
        // A reversed range matches nothing (never silently swapped).
        assertEquals(31 to 35, evalCaseRangeBounds("S31-S35"))
        assertEquals(35 to 31, evalCaseRangeBounds("S35-S31"))
        assertTrue(filterCasesByIds(V3Cases.ALL, setOf("S40-S31")).isEmpty())

        // Malformed range shapes are not ranges and match no id either.
        listOf("S31-", "S-S40", "S31-S", "S31-Sfoo", "X31-X40", "31-40", "S31--S40").forEach { token ->
            assertEquals(null, evalCaseRangeBounds(token))
            assertTrue(
                "token $token selects nothing",
                filterCasesByIds(V3Cases.ALL, setOf(token)).isEmpty(),
            )
        }

        // Suffix endpoints parse by scenario number: S35b-S36 spans 35..36 inclusive
        // (and pulls in the Dutch S35nl, whose scenario number is 35).
        assertEquals(35 to 36, evalCaseRangeBounds("S35b-S36"))
        assertEquals(
            listOf("S35", "S35nl", "S35b", "S36"),
            filterCasesByIds(V3Cases.ALL, setOf("S35b-S36")).map { it.id },
        )

        // Unknown ids and out-of-set ranges still select nothing; numbers the set does
        // not carry (S75) contribute no phantom case.
        assertTrue(filterCasesByIds(V3Cases.ALL, setOf("S90-S99")).isEmpty())
        val aroundGap = filterCasesByIds(V3Cases.ALL, setOf("S74-S76"))
        assertEquals(listOf("S74", "S76"), aroundGap.map { it.id })

        // Scenario-number parsing itself: suffixes do not change the number.
        assertEquals(35, evalCaseNumber("S35b"))
        assertEquals(9, evalCaseNumber("S9amb"))
        assertEquals(null, evalCaseNumber("NOPE"))
    }

    @Test
    fun agentEvalCasesEnvParsesRangesForV3Selection() {
        fun envOf(vars: Map<String, String>): (String) -> String? = { key -> vars[key] }
        val ranged = EvalConfig.fromEnv(
            envOf(
                mapOf(
                    "AGENT_EVAL" to "1",
                    "AGENT_EVAL_TIER" to "v3",
                    "AGENT_EVAL_CASES" to "S31 - S33, s46",
                ),
            ),
        )
        // The env token keeps its (upper-cased) range shape; selection resolves it.
        // The range pulls in the Dutch twins (same scenario numbers); the exact S46
        // stays exact and does not pull in S46nl.
        assertEquals(setOf("S31 - S33", "S46"), ranged.caseIds)
        assertEquals(
            listOf("S31", "S31nl", "S32", "S32nl", "S33", "S33nl", "S46"),
            selectEvalCases(ranged).map { it.id },
        )

        // The same filter against a v2 tier matches only that tier's set: v3 ids select
        // nothing in G1 (the live run then breaches on the empty selection, never passes).
        val g1Ranged = EvalConfig.fromEnv(
            envOf(mapOf("AGENT_EVAL" to "1", "AGENT_EVAL_CASES" to "S31-S33")),
        )
        assertTrue(selectEvalCases(g1Ranged).isEmpty())
    }

    @Test
    fun evalConfigStripRoutesDefaultToOpenRouterOnly() {
        fun envOf(vars: Map<String, String>): (String) -> String? = { key -> vars[key] }
        // Unset: A1 policy — strip ON for OpenRouter, OFF for Google direct (google absent).
        val defaulted = EvalConfig.fromEnv(envOf(emptyMap()))
        assertEquals(setOf("openrouter"), defaulted.stripRouteIds)
        assertTrue(defaulted.stripPolicy().stripsOnCommit(com.bydmate.app.assistant.llm.LlmRoute("openrouter", "meta/muse-ember-1.1")))
        assertFalse(defaulted.stripPolicy().stripsOnCommit(com.bydmate.app.assistant.llm.LlmRoute("google", "gemini-3.5-flash-lite")))
        // Explicit override replaces the default entirely.
        val explicit = EvalConfig.fromEnv(envOf(mapOf("AGENT_EVAL_STRIP_ROUTES" to "google")))
        assertEquals(setOf("google"), explicit.stripRouteIds)
        // Explicitly empty is an operator override (strip off everywhere), not the default.
        val emptied = EvalConfig.fromEnv(envOf(mapOf("AGENT_EVAL_STRIP_ROUTES" to "")))
        assertTrue(emptied.stripRouteIds.isEmpty())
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
