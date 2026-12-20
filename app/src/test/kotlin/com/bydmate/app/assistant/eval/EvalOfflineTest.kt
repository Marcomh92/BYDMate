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

}
