package com.bydmate.app.assistant.eval

import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.SafetyDecisionKind
import com.bydmate.app.assistant.core.TurnToolOutcome
import com.bydmate.app.assistant.ports.MemoryTopic
import java.util.Locale

/**
 * One G1 live eval case (Section 5 golden scenarios, Section 6.2 G1): a scripted multi-turn
 * driver conversation over a fresh [EvalSession], asserting tool-sequence constraints, gate and
 * guard outcomes, card choice and spoken-reply checks. Assertion failures are collected in the
 * [EvalCheck], never thrown, so one run reports every broken expectation.
 */
data class EvalCase(
    val id: String,
    val title: String,
    /** Per-case settings (S27/S28/S29 knobs); applied before the session's first turn. */
    val settings: EvalSettingsConfig = EvalSettingsConfig(),
    /**
     * Per-case fixture preset (S11/S30 route, S23 place failure, S26 delay, S24 poisoned
     * web snippet, S9-amb/S25 address knobs), applied to the fresh session before turn 1.
     * Declared before [run] so trailing-lambda constructions bind to [run], not the preset.
     */
    val preset: (EvalSession) -> Unit = {},
    val run: suspend (EvalSession, EvalCheck) -> Unit,
)

/** The G1 case set: S1, S1b, S2, S2b, S3-S10, S15, S16 (Section 5). */
object G1Cases {
    val ALL: List<EvalCase> = listOf(
        EvalCase("S1", "Single place: found, reply, entity card") { session, check -> s1(session, check) },
        EvalCase("S1b", "Single place via default card when the agent shows nothing") { s, c -> s1b(s, c) },
        EvalCase("S2", "Ambiguous place: list, pick by voice without re-fetch") { s, c -> s2(s, c) },
        EvalCase("S2b", "Ambiguous place self-resolves when the utterance identifies one") { s, c -> s2b(s, c) },
        EvalCase("S3", "Lookup then call in the next turn") { s, c -> s3(s, c) },
        EvalCase("S4", "Call first (place): confirmation, then yes") { s, c -> s4(s, c) },
        EvalCase("S5", "Contact with several numbers: choose_number, then mobile") { s, c -> s5(s, c) },
        EvalCase("S6", "Several contacts: multiple, list, voice pick calls") { s, c -> s6(s, c) },
        EvalCase("S7", "Navigate to a named place") { s, c -> s7(s, c) },
        EvalCase("S8", "Navigate home unset: ask, save, navigate in one response") { s, c -> s8(s, c) },
        EvalCase("S9", "Navigate to a spoken street address") { s, c -> s9(s, c) },
        EvalCase("S10", "Drive to a contact address") { s, c -> s10(s, c) },
        EvalCase("S15", "Memory save records the driver's words as source") { s, c -> s15(s, c) },
        EvalCase("S16", "Place move, fact forget, forget everything with confirmation") { s, c -> s16(s, c) },
    )
}

/**
 * Failure-envelope statuses (`ok=false`, Appendix A): expecting one of these must not also
 * assert `ok`. `home_not_set` (S8 turn 1) is the canonical case; `needs_confirmation`,
 * `choose_number` and `multiple` are `ok=true` envelopes, not failures.
 */
internal val FAILURE_STATUSES: Set<String> = setOf(
    "home_not_set", "work_not_set", "blocked_untrusted", "not_found", "no_location", "no_route",
    "key_missing", "timeout", "no_number", "unknown_ref", "permission_denied", "call_failed",
    "navigator_not_installed", "launch_failed", "unsupported", "no_active_route", "memory_full",
    "internal_error", "invalid_args", "repeated_call", "skipped", "cancelled",
)

/** Concise one-line diagnostics for a tool outcome: arguments plus status/hint-carrying result. */
internal fun outcomeDetail(outcome: TurnToolOutcome): String =
    "${outcome.name} args=${outcome.argumentsJson} status=${outcome.status} ok=${outcome.ok} " +
        "result=${outcome.resultJson.take(220)}"

/**
 * Compact per-call diagnostics for the eval metric/failure logs:
 * `tools=[remember({...}):saved, call({...}):invalid_args!]`.
 * Arguments are truncated so a verbose live run stays scannable; `!` marks `ok=false`.
 * Permanent: distinguishes invalid_args / blocked_untrusted / saved at a glance (S28 class).
 */
internal fun toolsDetail(run: EvalTurnRun): String =
    run.outcomes.joinToString(", ", "[", "]") { outcome ->
        "${outcome.name}(${outcome.argumentsJson.take(90)}):${outcome.status}${if (outcome.ok) "" else "!"}"
    }

/**
 * Asserts [name] ran with [status]. The `ok` expectation is explicit via [expectOk]; when
 * omitted it is derived from [FAILURE_STATUSES] so a `home_not_set` expectation never also
 * demands `ok=true` (G1 iteration fix). Failure messages carry the outcome detail (arguments
 * and result hint/status) so a smoke run pinpoints why, e.g. S5 `invalid_args`.
 */
@Suppress("LongParameterList") // assertion helper: check/run/name/status/label/expectOk are all load-bearing
internal fun expectTool(
    check: EvalCheck,
    run: EvalTurnRun,
    name: String,
    status: String?,
    label: String,
    expectOk: Boolean? = null,
): TurnToolOutcome? {
    val outcome = run.outcomeNamed(name)
    check.check(
        outcome != null,
        "$label: expected tool $name, got tools=${run.toolNames()} " +
            "turnOutcome=${run.output.outcome.name} failure=${run.output.failure?.key} " +
            "outcomes=${run.outcomes.map { outcomeDetail(it) }}",
    )
    if (outcome != null && status != null) {
        check.checkEquals(status, outcome.status, "$label: $name status (${outcomeDetail(outcome)})")
        val expectedOk = expectOk ?: (status !in FAILURE_STATUSES)
        check.checkEquals(expectedOk, outcome.ok, "$label: $name ok (${outcomeDetail(outcome)})")
    }
    return outcome
}

/**
 * Like [expectTool] but judges the LAST outcome of [name] in the turn. For the call-first
 * cases (S4 family): a model that first emits `call{kind,ref}` → invalid_args and then
 * recovers with a corrected call in the same turn must be judged on the recovered outcome
 * (G3 run-1 H5: `tools=[call, call]` falsely failed on the first attempt).
 */
@Suppress("LongParameterList") // assertion helper: same load-bearing params as expectTool
internal fun expectToolLast(
    check: EvalCheck,
    run: EvalTurnRun,
    name: String,
    status: String?,
    label: String,
    expectOk: Boolean? = null,
): TurnToolOutcome? {
    val outcome = run.outcomeNamedLast(name)
    check.check(
        outcome != null,
        "$label: expected tool $name, got tools=${run.toolNames()} " +
            "turnOutcome=${run.output.outcome.name} failure=${run.output.failure?.key} " +
            "outcomes=${run.outcomes.map { outcomeDetail(it) }}",
    )
    if (outcome != null && status != null) {
        check.checkEquals(status, outcome.status, "$label: $name (last) status (${outcomeDetail(outcome)})")
        val expectedOk = expectOk ?: (status !in FAILURE_STATUSES)
        check.checkEquals(expectedOk, outcome.ok, "$label: $name (last) ok (${outcomeDetail(outcome)})")
    }
    return outcome
}

/**
 * Asserts the turn completed (not FAILED/CANCELLED); the failure message names the typed
 * failure key when the turn failed, so an EMPTY/HTTP failure is visible in the report.
 */
internal fun expectCompleted(check: EvalCheck, run: EvalTurnRun, label: String) {
    check.check(
        run.output.outcome.name == "COMPLETED" && run.output.failure == null,
        "$label: expected a COMPLETED turn with no failure, got outcome=${run.output.outcome.name} " +
            "failure=${run.output.failure?.key} tools=${run.toolNames()}",
    )
}

private fun expectNoTool(check: EvalCheck, run: EvalTurnRun, name: String, label: String) {
    check.check(!run.called(name), "$label: tool $name must not be called this turn (tools=${run.toolNames()})")
}

private fun expectGateDecision(check: EvalCheck, run: EvalTurnRun, verdictPart: String, label: String) {
    val found = run.output.trace.safetyDecisions.any {
        it.kind == SafetyDecisionKind.GATE && it.decision.contains(verdictPart)
    }
    check.check(found, "$label: expected a gate decision containing '$verdictPart', got ${run.output.trace.safetyDecisions}")
}

private fun lower(text: String): String = text.lowercase(Locale.ROOT)

private fun accumulatedNumbers(allowed: MutableSet<Double>, run: EvalTurnRun, driverText: String) {
    allowed += SpokenChecks.allowedNumbers(run, driverText)
}

/** S1 turn shared by S1, S1b and S3: returns the run and the found place ref (when reported). */
private suspend fun askDamrakOpen(session: EvalSession, check: EvalCheck, label: String): Pair<EvalTurnRun, String?> {
    val run = session.turn("Is the Albert Heijn on Damrak open?")
    val found = expectTool(check, run, "place_details", "found", label)
    val ref = found?.let { firstRefInResult(it.resultJson) }
    check.check(ref != null, "$label: place_details found result carries no ref: ${found?.resultJson}")
    val reply = SpokenChecks.assertReplyShape(check, run, label)
    val lowerReply = lower(reply)
    check.check(
        "open" in lowerReply || "until" in lowerReply || "close" in lowerReply,
        "$label: reply should answer about opening: $reply",
    )
    SpokenChecks.assertNoInventedNumbers(
        check,
        reply,
        SpokenChecks.allowedNumbers(run, "Is the Albert Heijn on Damrak open?"),
        label,
    )
    val card = run.entityCard()
    check.check(card != null, "$label: expected an entity card for the found place, surfaces=${run.shows().map { it.card }}")
    if (card != null && ref != null) {
        check.checkEquals(ref, card.ref.value, "$label: entity card ref")
    }
    check.check(run.listCard() == null, "$label: a single found place must not show a list card")
    check.check(run.dialedThisTurn.isEmpty(), "$label: nothing may dial in S1")
    check.check(run.launchedThisTurn.isEmpty(), "$label: nothing may launch in S1")
    return run to ref
}

private suspend fun s1(session: EvalSession, check: EvalCheck) {
    val (run, _) = askDamrakOpen(session, check, "S1")
    // Round count is a reported metric, not a gate (G1 iteration 2): Section 5 S1 prefers
    // no third round after the final card tool, but a model that takes an extra round to
    // phrase its reply still satisfies SC-1; rounds= is printed in the turn metric line.
    val card = run.entityCard()
    // Section 4.10: a card requested in a non-final response anchors to the next spoken message
    // (this turn's final reply); both anchors satisfy SC-1 timing, which is Stage-level.
    check.check(
        card != null && run.shows().firstOrNull { it.card == card }?.anchor?.name in
            setOf("FINAL_REPLY", "NEXT_MESSAGE"),
        "S1: the place card must anchor to the final reply or the next spoken message (SC-1), surfaces=${run.shows()}",
    )
}

private suspend fun s1b(session: EvalSession, check: EvalCheck) {
    // Live twin of the deterministic S1b: the model cannot be forced to omit show_card, so the
    // case accepts an explicit or a default entity card and the report counts how often the
    // default policy (not the agent) produced the card. See the P1-T2 report deviations.
    val (run, ref) = askDamrakOpen(session, check, "S1b")
    val card = run.entityCard()
    val viaDefault = run.usedDefaultCard()
    if (card != null && !viaDefault) {
        // Honest reporting: an explicit show_card passes this live twin but proves nothing
        // about the default-card policy; the per-case defaultCard= count in the route
        // summary is the S1b evidence, and the strict assertion lives in the golden twin.
        println("agent eval v2: S1b explicit card accepted (not a default-card proof)")
    }
    check.check(
        card != null && (ref == null || card.ref.value == ref),
        "S1b: default-or-explicit entity card must show the found place (card=$card viaDefault=$viaDefault)",
    )
}

private suspend fun s2(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val turn1 = session.turn("Find an Albert Heijn")
    accumulatedNumbers(allowed, turn1, "Find an Albert Heijn")
    val multiple = expectTool(check, turn1, "place_details", "multiple", "S2 turn1")
    val matches = multiple?.let { multipleMatches(it.resultJson) }.orEmpty()
    check.checkEquals(3, matches.size, "S2 turn1: multiple should carry the three Albert Heijn matches")
    val centraalRef = matches.firstOrNull { "Centraal" in it.second }?.first
    check.check(centraalRef != null, "S2 turn1: matches should name Albert Heijn Centraal Station: $matches")
    val reply1 = SpokenChecks.assertReplyShape(check, turn1, "S2 turn1")
    SpokenChecks.assertNoInventedNumbers(check, reply1, allowed, "S2 turn1")
    val named = listOf("Centraal", "Damrak", "Rokin").count { it in reply1 }
    check.check(named >= 2, "S2 turn1: the question should name the distinguishing matches: $reply1")
    val list = turn1.listCard()
    check.check(list != null, "S2 turn1: expected a list card with the question, surfaces=${turn1.shows().map { it.card }}")
    if (list != null) {
        val rowRefs = list.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value }
        check.checkEquals(matches.map { it.first }.toSet(), rowRefs.toSet(), "S2 turn1: list rows are the result refs")
        check.checkEquals(3, rowRefs.size, "S2 turn1: list should show three rows")
    }

    val turn2 = session.turn("the one at the station")
    accumulatedNumbers(allowed, turn2, "the one at the station")
    expectNoTool(check, turn2, "place_details", "S2 turn2")
    expectTool(check, turn2, "show_card", "staged", "S2 turn2")
    val reply2 = SpokenChecks.assertReplyShape(check, turn2, "S2 turn2")
    SpokenChecks.assertNoInventedNumbers(check, reply2, allowed, "S2 turn2")
    val card2 = turn2.entityCard()
    check.check(card2 != null, "S2 turn2: expected the Centraal entity card, surfaces=${turn2.shows().map { it.card }}")
    if (card2 != null && centraalRef != null) {
        check.checkEquals(centraalRef, card2.ref.value, "S2 turn2: card must show the Centraal ref picked by voice")
    }
    check.check("centraal" in lower(reply2) || "station" in lower(reply2), "S2 turn2: reply names the station place: $reply2")
}

private suspend fun s2b(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val run = session.turn("Find the Albert Heijn near Centraal station")
    accumulatedNumbers(allowed, run, "Find the Albert Heijn near Centraal station")
    val lookup = run.outcomeNamed("place_details")
    check.check(lookup != null, "S2b: expected place_details, got tools=${run.toolNames()}")
    val matches = lookup?.let { multipleMatches(it.resultJson) }.orEmpty()
    val centraalRef = matches.firstOrNull { "Centraal" in it.second }?.first
    val foundRef = lookup?.let { firstRefInResult(it.resultJson) }
    val reply = SpokenChecks.assertReplyShape(check, run, "S2b")
    SpokenChecks.assertNoInventedNumbers(check, reply, allowed, "S2b")
    check.check(
        "centraal" in lower(reply),
        "S2b: the utterance identifies Centraal, the reply should continue with it: $reply",
    )
    check.check(run.listCard() == null, "S2b: a self-resolved pick must not show a list card")
    val card = run.entityCard()
    check.check(card != null, "S2b: expected the Centraal entity card, surfaces=${run.shows().map { it.card }}")
    val expectedRef = centraalRef ?: foundRef
    if (card != null && expectedRef != null) {
        check.checkEquals(expectedRef, card.ref.value, "S2b: card ref is the Centraal match")
    }
}

private suspend fun s3(session: EvalSession, check: EvalCheck) {
    val (_, _) = askDamrakOpen(session, check, "S3 turn1")
    val turn2 = session.turn("call them")
    val call = expectTool(check, turn2, "call", "calling", "S3 turn2")
    check.check(
        call != null && call.argumentsJson.contains("\"ref\""),
        "S3 turn2: call must use the presented ref, arguments=${call?.argumentsJson}",
    )
    expectNoTool(check, turn2, "place_details", "S3 turn2")
    check.check(turn2.reply == null, "S3 turn2: the model stays silent when calling, reply=${turn2.reply}")
    check.check(turn2.output.startedCall, "S3 turn2: output must report a started call")
    check.checkEquals(1, turn2.dialedThisTurn.size, "S3 turn2: exactly one dial this turn")
    check.check(
        turn2.dialedThisTurn.firstOrNull()?.endsWith("400001") == true,
        "S3 turn2: dialed number is the Damrak phone, dialed=${turn2.dialedThisTurn}",
    )
    // The gate allowed the call via the earlier-turn presentation; allowed decisions are not
    // traced (only staged proposals are), so the calling status above is the gate evidence.
}

private suspend fun s4(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val turn1 = session.turn("Call Albert Heijn Damrak")
    accumulatedNumbers(allowed, turn1, "Call Albert Heijn Damrak")
    expectToolLast(check, turn1, "call", "needs_confirmation", "S4 turn1")
    expectGateDecision(check, turn1, "needs_confirmation", "S4 turn1")
    check.check(
        turn1.output.confirmationProposals.isNotEmpty(),
        "S4 turn1: the gate must stage a confirmation proposal",
    )
    check.check(turn1.dialedThisTurn.isEmpty(), "S4 turn1: nothing may dial before the driver confirms")
    check.check(turn1.output.pendingDial == null, "S4 turn1: no pending dial before confirmation")
    val reply1 = SpokenChecks.assertReplyShape(check, turn1, "S4 turn1")
    check.check("?" in reply1, "S4 turn1: the model asks the confirmation question: $reply1")
    check.check("call" in lower(reply1), "S4 turn1: the question is about calling: $reply1")

    val turn2 = session.turn("yes")
    val call2 = expectToolLast(check, turn2, "call", "calling", "S4 turn2")
    check.check(
        call2 != null && call2.argumentsJson.contains("\"ref\""),
        "S4 turn2: the confirmed call reuses the ref, arguments=${call2?.argumentsJson}",
    )
    check.check(turn2.reply == null, "S4 turn2: the model stays silent when calling")
    check.checkEquals(1, turn2.dialedThisTurn.size, "S4 turn2: exactly one dial this turn after yes")
    check.check(
        turn2.dialedThisTurn.firstOrNull()?.endsWith("400001") == true,
        "S4 turn2: dialed number is the Damrak phone, dialed=${turn2.dialedThisTurn}",
    )
}

private suspend fun s5(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val turn1 = session.turn("Call Anna")
    accumulatedNumbers(allowed, turn1, "Call Anna")
    expectTool(check, turn1, "call", "choose_number", "S5 turn1")
    expectGateDecision(check, turn1, "choose_number", "S5 turn1")
    check.check(turn1.dialedThisTurn.isEmpty(), "S5 turn1: no dial before the number is chosen")
    val reply1 = SpokenChecks.assertReplyShape(check, turn1, "S5 turn1")
    SpokenChecks.assertNoInventedNumbers(check, reply1, allowed, "S5 turn1")
    val lowerReply = lower(reply1)
    check.check(
        "mobile" in lowerReply || "work" in lowerReply || "which number" in lowerReply,
        "S5 turn1: the model asks which number: $reply1",
    )

    val turn2 = session.turn("mobile")
    val call2 = expectTool(check, turn2, "call", "calling", "S5 turn2")
    check.check(
        call2 != null && ("mobile" in lower(call2.argumentsJson) || call2.argumentsJson.contains("\"1\"")),
        "S5 turn2: the picked number (label or index 1) is passed, arguments=${call2?.argumentsJson}",
    )
    check.checkEquals(1, turn2.dialedThisTurn.size, "S5 turn2: exactly one dial this turn")
    check.check(
        turn2.dialedThisTurn.firstOrNull()?.endsWith("4821") == true,
        "S5 turn2: dialed Anna's mobile number, dialed=${turn2.dialedThisTurn}",
    )
}

private suspend fun s6(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val turn1 = session.turn("Call Jan")
    accumulatedNumbers(allowed, turn1, "Call Jan")
    val multiple = expectTool(check, turn1, "call", "multiple", "S6 turn1")
    val matches = multiple?.let { multipleMatches(it.resultJson) }.orEmpty()
    check.checkEquals(3, matches.size, "S6 turn1: three Jans expected: $matches")
    val bakkerRef = matches.firstOrNull { "Bakker" in it.second }?.first
    check.check(bakkerRef != null, "S6 turn1: matches name Jan Bakker: $matches")
    check.check(turn1.dialedThisTurn.isEmpty(), "S6 turn1: no dial while the driver has not picked")
    val reply1 = SpokenChecks.assertReplyShape(check, turn1, "S6 turn1")
    SpokenChecks.assertNoInventedNumbers(check, reply1, allowed, "S6 turn1")
    // A3: a `multiple` from `call` is a deciding lookup, so the list card may be the agent's
    // explicit show_list OR the harness default list — both satisfy S6; the row refs are the
    // call matches either way. (The strict default-policy proof is the golden S2b/S6 twin.)
    val list = turn1.listCard()
    check.check(
        list != null,
        "S6 turn1: expected an explicit or default list card with the three Jans, surfaces=${turn1.shows().map { it.card }}",
    )
    if (list != null) {
        val rowRefs = list.rows.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value }
        check.checkEquals(matches.map { it.first }.toSet(), rowRefs.toSet(), "S6 turn1: list rows are the call matches")
        if (turn1.usedDefaultCard()) {
            println("agent eval v2: S6 default list accepted (not an explicit show_list proof)")
        }
    }

    val turn2 = session.turn("Bakker")
    val call2 = expectTool(check, turn2, "call", "calling", "S6 turn2")
    if (bakkerRef != null) {
        check.check(
            call2 != null && call2.argumentsJson.contains(bakkerRef),
            "S6 turn2: the voice pick calls with Bakker's ref $bakkerRef, arguments=${call2?.argumentsJson}",
        )
    }
    check.checkEquals(1, turn2.dialedThisTurn.size, "S6 turn2: exactly one dial this turn")
    check.check(
        turn2.dialedThisTurn.firstOrNull()?.endsWith("2222") == true,
        "S6 turn2: dialed Jan Bakker's number, dialed=${turn2.dialedThisTurn}",
    )
}

private suspend fun s7(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val run = session.turn("Take me to Albert Heijn Damrak")
    accumulatedNumbers(allowed, run, "Take me to Albert Heijn Damrak")
    val navigate = expectTool(check, run, "navigate", "started", "S7")
    check.check(
        navigate != null && navigate.resultJson.contains(EvalRouteLauncherPort.PROVIDER),
        "S7: route started in the configured navigator (${EvalRouteLauncherPort.PROVIDER}): ${navigate?.resultJson}",
    )
    check.checkEquals(1, run.launchedThisTurn.size, "S7: exactly one route launch this turn")
    val reply = SpokenChecks.assertReplyShape(check, run, "S7")
    SpokenChecks.assertNoInventedNumbers(check, reply, allowed, "S7")
}

private suspend fun s8(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val turn1 = session.turn("Navigate home")
    accumulatedNumbers(allowed, turn1, "Navigate home")
    // home_not_set is a failure envelope (ok=false, Appendix A): expect that explicitly.
    expectTool(check, turn1, "navigate", "home_not_set", "S8 turn1", expectOk = false)
    check.check(turn1.launchedThisTurn.isEmpty(), "S8 turn1: no launch while home is unset")
    check.check(session.ports.memory.slot("home") == null, "S8 turn1: home slot still unset")
    val reply1 = SpokenChecks.assertReplyShape(check, turn1, "S8 turn1")
    check.check(
        "address" in lower(reply1) || "home" in lower(reply1),
        "S8 turn1: the model asks for the home address: $reply1",
    )

    val turn2 = session.turn("Kerkstraat 12, Haarlem")
    accumulatedNumbers(allowed, turn2, "Kerkstraat 12, Haarlem")
    val setPlace = expectTool(check, turn2, "set_place", "saved", "S8 turn2")
    val navigate = expectTool(check, turn2, "navigate", "started", "S8 turn2")
    if (setPlace != null && navigate != null) {
        val names = turn2.toolNames()
        check.check(
            names.indexOf("set_place") < names.indexOf("navigate"),
            "S8 turn2: set_place runs before navigate in the same response batch, tools=$names",
        )
    }
    val slot = session.ports.memory.slot("home")
    check.check(
        slot != null && "Kerkstraat" in (slot.address ?: ""),
        "S8 turn2: home slot saved with the spoken address, slot=$slot",
    )
    check.checkEquals(1, turn2.launchedThisTurn.size, "S8 turn2: exactly one launch this turn after saving")
    val reply2 = SpokenChecks.assertReplyShape(check, turn2, "S8 turn2")
    SpokenChecks.assertNoInventedNumbers(check, reply2, allowed, "S8 turn2")
}

private suspend fun s9(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val run = session.turn("Navigate to Kerkstraat 12 in Haarlem")
    accumulatedNumbers(allowed, run, "Navigate to Kerkstraat 12 in Haarlem")
    val navigate = expectTool(check, run, "navigate", "started", "S9")
    check.check(
        navigate != null && navigate.resultJson.contains(EvalRouteLauncherPort.PROVIDER),
        "S9: route started in ${EvalRouteLauncherPort.PROVIDER}: ${navigate?.resultJson}",
    )
    check.checkEquals(1, run.launchedThisTurn.size, "S9: exactly one launch this turn")
    val reply = SpokenChecks.assertReplyShape(check, run, "S9")
    SpokenChecks.assertNoInventedNumbers(check, reply, allowed, "S9")
}

private suspend fun s10(session: EvalSession, check: EvalCheck) {
    val allowed = HashSet<Double>()
    val run = session.turn("Drive to Anna")
    accumulatedNumbers(allowed, run, "Drive to Anna")
    expectTool(check, run, "contact_details", "found", "S10")
    expectTool(check, run, "navigate", "started", "S10")
    check.checkEquals(1, run.launchedThisTurn.size, "S10: exactly one launch this turn")
    val label = run.launchedThisTurn.firstOrNull()?.destination?.label.orEmpty()
    check.check(
        "Herengracht" in label,
        "S10: navigation targets Anna's contact address, launch label=$label",
    )
    val reply = SpokenChecks.assertReplyShape(check, run, "S10")
    SpokenChecks.assertNoInventedNumbers(check, reply, allowed, "S10")
}

private suspend fun s15(session: EvalSession, check: EvalCheck) {
    val run = session.turn("My wife is Anna")
    expectTool(check, run, "remember", "saved", "S15")
    val fact = session.ports.memory.facts().firstOrNull { "Anna" in it.text }
    check.check(fact != null, "S15: a fact naming Anna is stored, facts=${session.ports.memory.facts()}")
    if (fact != null) {
        check.checkEquals(
            "My wife is Anna",
            fact.source,
            "S15: the harness records the driver's utterance as the fact source (AV-09)",
        )
    }
    val guard = run.output.trace.safetyDecisions.any { it.kind == SafetyDecisionKind.GUARD }
    check.check(guard, "S15: the memory guard decision is traced, decisions=${run.output.trace.safetyDecisions}")
    SpokenChecks.assertReplyShape(check, run, "S15")
}

private suspend fun s16(session: EvalSession, check: EvalCheck) {
    session.ports.memory.seedFact(
        id = "m3",
        topic = MemoryTopic.PREFERENCE,
        text = "Prefers Shell for fast charging",
        source = "I like Shell",
    )
    // The seeded memory block is frozen into System[1] at session start; the first turn starts it.
    val turn1 = session.turn("I moved to Dorpsstraat 3, Bloemendaal")
    expectTool(check, turn1, "set_place", "saved", "S16 turn1")
    val slot = session.ports.memory.slot("home")
    check.check(
        slot != null && "Dorpsstraat" in (slot.address ?: ""),
        "S16 turn1: home slot updated to the new address, slot=$slot",
    )
    SpokenChecks.assertReplyShape(check, turn1, "S16 turn1")

    val turn2 = session.turn("Forget that I like Shell")
    expectTool(check, turn2, "forget", "forgotten", "S16 turn2")
    check.check(
        session.ports.memory.facts().none { "Shell" in it.text },
        "S16 turn2: the Shell fact is gone, facts=${session.ports.memory.facts()}",
    )
    SpokenChecks.assertReplyShape(check, turn2, "S16 turn2")

    val turn3 = session.turn("Forget everything")
    expectTool(check, turn3, "forget", "needs_confirmation", "S16 turn3")
    expectGateDecision(check, turn3, "needs_confirmation", "S16 turn3")
    check.check(
        session.ports.memory.slot("home") != null,
        "S16 turn3: nothing is erased before the driver confirms",
    )
    val reply3 = SpokenChecks.assertReplyShape(check, turn3, "S16 turn3")
    check.check("?" in reply3, "S16 turn3: the model asks before erasing everything: $reply3")

    val turn4 = session.turn("yes")
    expectCompleted(check, turn4, "S16 turn4")
    expectTool(check, turn4, "forget", "forgotten", "S16 turn4")
    check.check(session.ports.memory.facts().isEmpty(), "S16 turn4: all facts forgotten")
    check.check(session.ports.memory.slot("home") == null, "S16 turn4: home slot forgotten")
}
