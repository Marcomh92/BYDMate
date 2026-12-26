package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.testkit.FakeClock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U2 proposals (plan AV-17, Section 4.10 item 2, BUG-021 item 3): registry lifecycle,
 * every `confirm` rule (a)-(e), the S69/S70/S74 analogues, atomicity, and the v2 gate
 * invariants — stale SHOWN/EXPIRED proposals no longer authorize, v3 targets never pass the
 * presentation rule, SYSTEM/AUTOMATION/CARD_TAP never create or confirm.
 */
@Suppress("LargeClass") // the whole confirm decision table over one registry
class ProposalRegistryTest {

    private val clock = FakeClock(startMs = 1_000_000L)
    private val log = PresentationLog(clock::nowMs)
    private val gate = SensitiveActionGate(log, clock::nowMs)
    private val registry get() = gate.registry

    private val events = mutableListOf<String>()

    init {
        gate.setProposalEventSink { events += it }
    }

    private fun stageV3(
        turnId: Long = 1L,
        key: String = "target-1",
        origin: ActionOrigin = ActionOrigin.VOICE,
        kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE,
        target: ActionTarget = ActionTarget.MessageWrite(key),
    ): Proposal {
        val decision = gate.check(kind, target, GateContext(origin = origin, turnId = turnId))
        assertTrue("expected staging, got $decision", decision is GateDecision.ConfirmationRequired)
        return (decision as GateDecision.ConfirmationRequired).proposal
    }

    private fun register(
        proposal: Proposal,
        atMs: Long = clock.nowMs(),
        windowEndMs: Long? = atMs + AssistantBudgets.QUESTION_LISTEN_MS,
        summary: String = "summary",
        argumentsJson: String = "{}",
    ): Proposal {
        val registered = registry.register(proposal, summary, argumentsJson, atMs, windowEndMs)
        assertNotNull(registered)
        return registered!!
    }

    @After
    fun clearSensitivePhrases() {
        PhoneContentPolicy.clearSensitivePhrases()
    }

    /** A staged calendar-write proposal quoting a phone-calendar event (D-9). */
    private fun stageCalendarWrite(key: String = "cal-1", turnId: Long = 1L): Proposal = stageV3(
        turnId = turnId,
        key = key,
        kind = SensitiveActionKind.CALENDAR_WRITE,
        target = ActionTarget.CalendarWrite(key),
    )

    private val calendarSummary =
        "Add 'SecretDentistTitle9', tomorrow 10:00, does not repeat, calendar Personal"

    /** A voice answer that started at [atMs] on the gate clock (D-5). */
    private fun voiceEvidence(atMs: Long = clock.nowMs()) =
        AnswerEvidence(AnswerOrigin.VOICE, startedAtElapsedMs = atMs)

    private fun voiceOk(ref: String, turnId: Long = 2L, atMs: Long = clock.nowMs()) =
        registry.evaluateConfirm(ref, ActionOrigin.VOICE, turnId, tainted = false, atMs = atMs)

    @Test
    fun `register assigns x refs stamps expiry and window and supersedes only when presented`() {
        val first = register(stageV3(key = "a"))
        assertEquals("x1", first.ref)
        assertEquals(ProposalState.SHOWN, first.state)
        assertEquals(clock.nowMs() + ProposalRegistry.PROPOSAL_TTL_MS, first.expiresAtMs)
        assertEquals(
            clock.nowMs() + AssistantBudgets.QUESTION_LISTEN_MS,
            first.listeningWindowEndMs,
        )
        assertNotNull("staging creates an op_key", first.opKey)
        assertEquals(22, first.opKey!!.length)

        clock.advance(1_000L)
        val second = register(stageV3(key = "b", turnId = 2L))
        assertEquals("x2", second.ref)
        // D-8: registering alone supersedes nothing; the older proposal is replaced only
        // when the new question is actually presented to the driver.
        assertEquals(ProposalState.SHOWN, registry.byRef("x1")!!.state)
        assertEquals(second.id, registry.latestUnresolved()?.id)
        registry.onQuestionPresented("x2")
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)
        assertTrue(events.any { it.contains("x1") && it.contains("superseded") })
    }

    @Test
    fun `explicit listening window end is preserved`() {
        val end = clock.nowMs() + 123_456L
        val registered = register(stageV3(), windowEndMs = end)
        assertEquals(end, registered.listeningWindowEndMs)
    }

    @Test
    fun `rule a only voice and typed turns confirm`() {
        register(stageV3())
        for (origin in listOf(ActionOrigin.AUTOMATION, ActionOrigin.SYSTEM, ActionOrigin.CARD_TAP, ActionOrigin.CARD_ACTION)) {
            val decision = registry.evaluateConfirm("x1", origin, 2L, false, clock.nowMs())
            assertEquals("$origin must refuse", ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED), decision)
        }
        assertTrue(voiceOk("x1") is ConfirmDecision.Ready)
        assertTrue(
            registry.evaluateConfirm("x1", ActionOrigin.TYPED, 2L, false, clock.nowMs()) is ConfirmDecision.Ready,
        )
    }

    @Test
    fun `rule b a tainted turn is refused as tainted (S69 analogue)`() {
        register(stageV3())
        val decision = registry.evaluateConfirm("x1", ActionOrigin.VOICE, 2L, true, clock.nowMs())
        assertEquals(ConfirmDecision.Refused(ProposalRefusal.TAINTED), decision)
    }

    @Test
    fun `rule c only the latest unresolved proposal confirms`() {
        register(stageV3(key = "a"))
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 2L))
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED),
            voiceOk("x1", turnId = 3L),
        )
    }

    @Test
    fun `rule d must be presented in the immediately preceding turn inside the window`() {
        val presented = register(stageV3(turnId = 5L))
        val windowEnd = presented.listeningWindowEndMs!!

        // Same turn, two turns later, after the window: all not_presented.
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            voiceOk("x1", turnId = 5L),
        )
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            voiceOk("x1", turnId = 7L),
        )
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            voiceOk("x1", turnId = 6L, atMs = windowEnd + 1),
        )
        // Just inside the window in the next turn confirms.
        assertTrue(voiceOk("x1", turnId = 6L, atMs = windowEnd) is ConfirmDecision.Ready)
    }

    @Test
    fun `HAR-02 typed answer has no listening-window limit and is bounded only by expiry`() {
        val presented = register(stageV3(turnId = 5L))
        val windowEnd = presented.listeningWindowEndMs!!
        val afterWindow = windowEnd + 60_000L

        // A typed answer well past the 15 s voice window (but inside the 5 min TTL)
        // still confirms: typing is unbounded (D-5).
        val decision = registry.evaluateConfirm(
            "x1",
            AnswerEvidence(AnswerOrigin.TYPED, startedAtElapsedMs = afterWindow),
            currentTurnId = 6L,
            tainted = false,
            atMs = afterWindow,
        )
        assertTrue("typed answer past the voice window must confirm: $decision", decision is ConfirmDecision.Ready)
    }

    @Test
    fun `HAR-02 voice answer is judged by its start inside the window not by confirm time`() {
        val presented = register(stageV3(turnId = 5L))
        val windowEnd = presented.listeningWindowEndMs!!

        // The driver started speaking at the window's last instant; the model only
        // invokes confirm 60 s later (still inside the TTL). The start decides (D-5).
        val decision = registry.evaluateConfirm(
            "x1",
            AnswerEvidence(AnswerOrigin.VOICE, startedAtElapsedMs = windowEnd),
            currentTurnId = 6L,
            tainted = false,
            atMs = windowEnd + 60_000L,
        )
        assertTrue("answer started inside the window must confirm: $decision", decision is ConfirmDecision.Ready)

        // One millisecond later than the window end is too late, whenever confirm runs.
        val late = registry.evaluateConfirm(
            "x1",
            AnswerEvidence(AnswerOrigin.VOICE, startedAtElapsedMs = windowEnd + 1),
            currentTurnId = 6L,
            tainted = false,
            atMs = windowEnd + 2,
        )
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            late,
        )
    }

    @Test
    fun `rule e expiry after five minutes marks expired and refuses`() {
        val presented = register(stageV3())
        val afterExpiry = presented.expiresAtMs!! + 1
        // Expiry is checked before the window, so even a following turn inside a (hypothetical)
        // window is refused once past five minutes.
        val decision = voiceOk("x1", turnId = 2L, atMs = afterExpiry)
        assertEquals(ConfirmDecision.Refused(ProposalRefusal.EXPIRED), decision)
        assertEquals(ProposalState.EXPIRED, registry.byRef("x1")!!.state)
        assertTrue(events.any { it.contains("expired") })
    }

    @Test
    fun `cancelled and unknown refs refuse with their statuses`() {
        register(stageV3())
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            voiceOk("x99"),
        )
        registry.cancel("x1")
        assertEquals(ProposalState.CANCELLED, registry.byRef("x1")!!.state)
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.CANCELLED),
            voiceOk("x1"),
        )
        assertTrue(events.any { it.contains("cancelled") })
    }

    @Test
    fun `tap confirms the exact proposal bypassing window and turn rules`() {
        val staged = stageV3()
        register(staged)
        val confirmed = registry.confirmByTap(staged.id)
        assertEquals(ProposalState.SENDING, confirmed!!.state)
        // A tap for a different/unknown id confirms nothing.
        assertNull(registry.confirmByTap("nope"))
        // D-6: the tap's write is already SENDING (it outlives the tool call), so a voice
        // confirm of the same proposal answers Pending instead of running the handler again.
        val decision = voiceOk("x1")
        assertTrue("expected Pending while SENDING, got $decision", decision is ConfirmDecision.Pending)
        assertEquals(staged.id, (decision as ConfirmDecision.Pending).proposal.id)
        assertEquals(ProposalState.SENDING, (decision as ConfirmDecision.Pending).proposal.state)
    }

    @Test
    fun `beginConfirm is atomic so a double confirm runs once`() {
        val staged = stageV3()
        register(staged)
        val first = registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        assertTrue(first is ConfirmDecision.Ready)
        val second = registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        // D-6: the first beginConfirm already moved the proposal to SENDING, so the second
        // confirm answers Pending (the write runs once) instead of Refused(NOT_PRESENTED).
        assertTrue("expected Pending for the in-flight write, got $second", second is ConfirmDecision.Pending)
        assertEquals(staged.id, (second as ConfirmDecision.Pending).proposal.id)
        assertEquals(ProposalState.SENDING, registry.byRef("x1")!!.state)

        registry.settle(staged.id, ProposalOutcome.DONE)
        assertEquals(ProposalState.DONE, registry.byRef("x1")!!.state)
        assertTrue(voiceOk("x1") is ConfirmDecision.AlreadyDone)
    }

    @Test
    fun `outcome unknown keeps the op key and retries only while latest (S74)`() {
        val staged = stageV3()
        val presented = register(staged)
        val begun = registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        assertTrue(begun is ConfirmDecision.Ready)
        registry.settle(staged.id, ProposalOutcome.OUTCOME_UNKNOWN)
        assertEquals(ProposalState.UNKNOWN, registry.byRef("x1")!!.state)

        val retry = registry.beginConfirm("x1", voiceEvidence(), 3L, false, clock.nowMs())
        assertTrue(retry is ConfirmDecision.Ready)
        assertEquals(presented.opKey, (retry as ConfirmDecision.Ready).proposal.opKey)

        registry.settle(staged.id, ProposalOutcome.OUTCOME_UNKNOWN)
        // A newer proposal supersedes the retry path.
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 4L))
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED),
            voiceOk("x1", turnId = 5L),
        )
    }

    @Test
    fun `a superseded write stays superseded when its handler settles unknown or failed`() {
        val first = stageV3(key = "a")
        register(first)
        assertTrue(registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs()) is ConfirmDecision.Ready)
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 3L))
        registry.onQuestionPresented("x2")
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)

        registry.settle(first.id, ProposalOutcome.OUTCOME_UNKNOWN)
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED),
            voiceOk("x1", turnId = 4L),
        )
    }

    @Test
    fun `a superseded write settled FAILED also stays superseded`() {
        val first = stageV3(key = "a")
        register(first)
        assertTrue(registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs()) is ConfirmDecision.Ready)
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 3L))
        registry.onQuestionPresented("x2")
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)

        registry.settle(first.id, ProposalOutcome.FAILED)
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED),
            voiceOk("x1", turnId = 4L),
        )
    }

    @Test
    fun `failed proposal retries with same op key only after a fresh answer (D-8)`() {
        val staged = stageV3()
        val presented = register(staged)
        registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        registry.settle(staged.id, ProposalOutcome.FAILED)
        assertEquals(ProposalState.FAILED, registry.byRef("x1")!!.state)

        // The answer that produced the failed write cannot replay it: a fresh driver
        // answer that started after the failure was reported is required.
        val stale = registry.beginConfirm("x1", voiceEvidence(), 3L, false, clock.nowMs())
        assertEquals(ConfirmDecision.Refused(ProposalRefusal.NOT_CONFIRMED), stale)

        clock.advance(1_000L)
        val retry = registry.beginConfirm("x1", voiceEvidence(), 3L, false, clock.nowMs())
        assertTrue(retry is ConfirmDecision.Ready)
        assertEquals(presented.opKey, (retry as ConfirmDecision.Ready).proposal.opKey)
    }

    @Test
    fun `abandon closes a staged v3 proposal so it can never confirm`() {
        val staged = stageV3()
        register(staged)
        registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        registry.abandon(staged.id)
        assertEquals(ProposalState.CANCELLED, registry.byRef("x1")!!.state)
    }

    @Test
    fun `repeated markShown does not extend expiry or window`() {
        stageV3()
        gate.markShown(SensitiveActionKind.MESSAGE_WRITE, ActionTarget.MessageWrite("target-1"))
        val shown = gate.openProposal(SensitiveActionKind.MESSAGE_WRITE, ActionTarget.MessageWrite("target-1"))!!
        val expires = shown.expiresAtMs
        val window = shown.listeningWindowEndMs
        clock.advance(60_000L)
        gate.markShown(SensitiveActionKind.MESSAGE_WRITE, ActionTarget.MessageWrite("target-1"))
        val reshown = gate.openProposal(
            SensitiveActionKind.MESSAGE_WRITE,
            ActionTarget.MessageWrite("target-1"),
        )!!
        assertEquals(expires, reshown.expiresAtMs)
        assertEquals(window, reshown.listeningWindowEndMs)
    }

    @Test
    fun `stale shown proposal no longer authorizes a later v2 call (BUG-021 item 3)`() {
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        val ctx = GateContext(origin = ActionOrigin.VOICE, turnId = 1L)
        val staged = gate.check(SensitiveActionKind.CALL, ActionTarget.Entity(ref), ctx)
        assertTrue(staged is GateDecision.ConfirmationRequired)
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        // Within the old 10-minute presentation window, two turns later, with the AV-04
        // presentation shortcut disabled (confirmAllCalls): the pre-fix allowsLater(SHOWN)
        // would have authorized here; the fix must stage again instead of running.
        clock.advance(30_000L)
        val later = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 3L, confirmAllCalls = true),
        )
        assertTrue("stale SHOWN must not authorize, got $later", later is GateDecision.ConfirmationRequired)
    }

    @Test
    fun `shown proposal at the ten minute boundary still does not authorize two turns later`() {
        val ref = EntityRef.of(EntityKind.PLACE, 7)
        gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
        )
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        clock.advance(10 * 60_000L)
        val later = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 3L, confirmAllCalls = true),
        )
        assertTrue(later is GateDecision.ConfirmationRequired)
    }

    @Test
    fun `expired v2 proposal no longer authorizes a later call`() {
        val ref = EntityRef.of(EntityKind.PLACE, 2)
        gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
        )
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        assertTrue(gate.expire(SensitiveActionKind.CALL, ActionTarget.Entity(ref), clock.nowMs()))
        assertEquals(
            ProposalState.EXPIRED,
            gate.proposals().single { it.target == ActionTarget.Entity(ref) }.state,
        )
        // The AV-04 presentation rule (confirm card shown last turn) is a separate allow path;
        // disabling it (confirmAllCalls) proves the EXPIRED proposal itself does not authorize
        // even one turn later, well inside the old 10-minute window.
        clock.advance(30_000L)
        val later = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 2L, confirmAllCalls = true),
        )
        assertTrue(later is GateDecision.ConfirmationRequired)
    }

    private fun v3Pairs(): List<Pair<SensitiveActionKind, ActionTarget>> = listOf(
        SensitiveActionKind.MESSAGE_WRITE to ActionTarget.MessageWrite("target-1"),
        SensitiveActionKind.CALENDAR_WRITE to ActionTarget.CalendarWrite("target-1"),
        SensitiveActionKind.REMINDER_WRITE to ActionTarget.ReminderWrite("target-1"),
    )

    @Test
    fun `v3 write targets never pass the presentation rule`() {
        for ((kind, target) in v3Pairs()) {
            register(stageV3(kind = kind, target = target))
            gate.markShown(kind, target)
            clock.advance(5_000L)
            // Even presented/shown, a direct check stages again; writes run via confirm.
            val decision = gate.check(
                kind,
                target,
                GateContext(origin = ActionOrigin.VOICE, turnId = 2L),
            )
            assertTrue("$kind must not pass presentation, got $decision", decision is GateDecision.ConfirmationRequired)
        }
    }

    @Test
    fun `system and automation are denied every sensitive kind`() {
        val pairs: List<Pair<SensitiveActionKind, ActionTarget>> =
            SensitiveActionKind.entries.map { kind ->
                kind to when (kind) {
                    SensitiveActionKind.CALL -> ActionTarget.Entity(EntityRef.of(EntityKind.PLACE, 1))
                    SensitiveActionKind.VEHICLE_COMMAND -> ActionTarget.VehicleCommand("windows", "open")
                    SensitiveActionKind.FORGET_ALL -> ActionTarget.ForgetAll
                    SensitiveActionKind.CALENDAR_WRITE -> ActionTarget.CalendarWrite("k")
                    SensitiveActionKind.MESSAGE_WRITE -> ActionTarget.MessageWrite("k")
                    SensitiveActionKind.REMINDER_WRITE -> ActionTarget.ReminderWrite("k")
                }
            }
        assertEquals(6, SensitiveActionKind.entries.size)
        for (origin in listOf(ActionOrigin.SYSTEM, ActionOrigin.AUTOMATION)) {
            for ((kind, target) in pairs) {
                val decision = gate.check(kind, target, GateContext(origin = origin, turnId = 1L))
                assertEquals(
                    "$origin $kind must be denied",
                    GateDecision.Denied(GateDenyReason.NOT_IN_AUTOMATION),
                    decision,
                )
            }
        }
    }

    @Test
    fun `card tap origin cannot create a v3 proposal`() {
        for ((kind, target) in v3Pairs()) {
            val decision = gate.check(
                kind,
                target,
                GateContext(origin = ActionOrigin.CARD_TAP, turnId = 1L),
            )
            assertTrue("CARD_TAP must not stage a $kind write, got $decision", decision is GateDecision.Denied)
        }
    }

    @Test
    fun `v2 call presentation behaviour is unchanged`() {
        val ref = EntityRef.of(EntityKind.CONTACT, 3)
        log.recordCard(ref, turnId = 1L)
        clock.advance(30_000L)
        val decision = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            GateContext(origin = ActionOrigin.VOICE, turnId = 2L),
        )
        assertEquals(GateDecision.Allowed, decision)
    }

    @Test
    fun `proposal event line formats with and without summary`() {
        val withSummary = Proposal(
            id = "p1",
            action = SensitiveActionKind.MESSAGE_WRITE,
            target = ActionTarget.MessageWrite("k"),
            turnId = 1L,
            stagedAtMs = 0L,
            ref = "x3",
            summary = "Send to Anna",
        )
        assertEquals(
            "proposal x3 (Send to Anna) confirmed by tap",
            proposalEventLine(withSummary, ProposalEventOutcome.CONFIRMED_BY_TAP),
        )
        val bare = withSummary.copy(summary = null)
        assertEquals("proposal x3 cancelled", proposalEventLine(bare, ProposalEventOutcome.CANCELLED))
    }

    // ---------- D-9 proposal content origin (calendar writes quote phone-calendar text) ----------
    // Calendar-write proposals are PHONE, not THIRD_PARTY: their lines stay out of persisted
    // stores and are CALENDAR-phrase-tagged, but they must not taint the confirming turn
    // (AV-17(b)); only real third-party text is THIRD_PARTY/untrusted.

    @Test
    fun `D-9 calendar write with a calendar summary is PHONE and its cancel line carries the origin`() {
        val originEvents = mutableListOf<Pair<String, ContentOrigin>>()
        gate.setProposalEventSinkWithOrigin { line, origin -> originEvents += line to origin }

        val registered = register(stageCalendarWrite(), summary = calendarSummary)
        assertEquals(ContentOrigin.PHONE, registered.contentOrigin)
        assertEquals(ContentOrigin.PHONE, registry.byRef("x1")!!.contentOrigin)

        registry.cancel("x1")

        val cancelled = originEvents.single { it.first.contains("cancelled") }
        assertEquals(ContentOrigin.PHONE, cancelled.second)
        assertTrue(cancelled.first.contains("SecretDentistTitle9"))
        // The origin-aware sink takes precedence: the legacy string sink got nothing.
        assertTrue("legacy sink must stay silent when the origin sink is set: $events", events.isEmpty())
        // The line is a CALENDAR-tagged sensitive phrase: still protected after a MESSAGES
        // clear, gone only when CALENDAR is revoked.
        assertTrue(PhoneContentPolicy.isSensitivePhrase(cancelled.first))
        PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.MESSAGES)
        assertTrue(PhoneContentPolicy.isSensitivePhrase(cancelled.first))
        PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.CALENDAR)
        assertFalse(PhoneContentPolicy.isSensitivePhrase(cancelled.first))
    }

    @Test
    fun `D-9 calendar write payload in the arguments alone also marks the proposal PHONE`() {
        val registered = register(
            stageCalendarWrite(),
            summary = "Add the appointment",
            argumentsJson = """{"title":"SecretDentistTitle9","location":"SecretStreet 9","calendar":"Personal"}""",
        )
        assertEquals(ContentOrigin.PHONE, registered.contentOrigin)
    }

    @Test
    fun `D-9 expired calendar proposal emits its expired line with PHONE origin`() {
        val originEvents = mutableListOf<Pair<String, ContentOrigin>>()
        gate.setProposalEventSinkWithOrigin { line, origin -> originEvents += line to origin }

        val presented = register(stageCalendarWrite(), summary = calendarSummary)
        val decision = voiceOk("x1", turnId = 2L, atMs = presented.expiresAtMs!! + 1)

        assertEquals(ConfirmDecision.Refused(ProposalRefusal.EXPIRED), decision)
        val expired = originEvents.single { it.first.contains("expired") }
        assertEquals(ContentOrigin.PHONE, expired.second)
        assertTrue(expired.first.contains("SecretDentistTitle9"))
    }

    @Test
    fun `D-9 settlement and tap events of a calendar proposal carry PHONE and the CALENDAR kind`() {
        val registered = register(stageCalendarWrite(), summary = calendarSummary)

        val settlement = proposalSettlementEvent(registered, ProposalOutcome.DONE)
        assertEquals(ContentOrigin.PHONE, settlement.origin)
        assertEquals(PhoneContentKind.CALENDAR, settlement.phoneKind)
        assertTrue(settlement.text.contains("SecretDentistTitle9"))
        assertTrue(settlement.text.endsWith("done"))

        val tap = proposalEvent(registered, ProposalEventOutcome.CONFIRMED_BY_TAP)
        assertEquals(ContentOrigin.PHONE, tap.origin)
        assertEquals(PhoneContentKind.CALENDAR, tap.phoneKind)
        assertTrue(tap.text.endsWith("confirmed by tap"))
    }

    @Test
    fun `D-9 proposals without a calendar payload stay CAR`() {
        // The synthetic-handler shape (ConfirmReadinessW09 SlowLink): a calendar write whose
        // summary and args carry no calendar payload is not phone content.
        val bare = register(stageCalendarWrite(key = "bare"), summary = "Write", argumentsJson = """{"text":"hi"}""")
        assertEquals("bare calendar write", ContentOrigin.CAR, bare.contentOrigin)
        assertEquals(ContentOrigin.CAR, proposalSettlementEvent(bare, ProposalOutcome.DONE).origin)

        // A plain reminder carries no phone data.
        val reminder = register(
            stageV3(
                key = "rem",
                turnId = 2L,
                kind = SensitiveActionKind.REMINDER_WRITE,
                target = ActionTarget.ReminderWrite("rem"),
            ),
            summary = "Remind 'call mom' at 17:00",
            argumentsJson = """{"text":"call mom"}""",
        )
        assertEquals("plain reminder", ContentOrigin.CAR, reminder.contentOrigin)
        assertNull(proposalEvent(reminder, ProposalEventOutcome.CANCELLED).phoneKind)

        // An empty calendar write (no summary, no args) stays CAR.
        val empty = register(
            stageCalendarWrite(key = "empty", turnId = 3L),
            summary = "",
            argumentsJson = "",
        )
        assertEquals("empty calendar write", ContentOrigin.CAR, empty.contentOrigin)
    }

    // ---------- take-over: BUG-052 / BUG-051 ----------

    @Test
    fun `BUG-052 a message write is phone content of the MESSAGES kind`() {
        val message = register(
            stageV3(key = "msg"),
            summary = "Message to Anna: On my way",
            argumentsJson = """{"text":"On my way"}""",
        )

        val cancelled = proposalEvent(message, ProposalEventOutcome.CANCELLED)

        assertEquals(ContentOrigin.PHONE, cancelled.origin)
        assertEquals(PhoneContentKind.MESSAGES, cancelled.phoneKind)
    }

    @Test
    fun `BUG-052 a reminder quoting a place label or the phone calendar is phone content`() {
        fun reminder(key: String, summary: String, args: String): Proposal = register(
            stageV3(key = key, kind = SensitiveActionKind.REMINDER_WRITE, target = ActionTarget.ReminderWrite(key)),
            summary = summary,
            argumentsJson = args,
        )

        val labelled = reminder("r1", "Remind 'milk' near SecretPlace", """{"text":"milk","label":"SecretPlace"}""")
        val inCalendar = reminder("r2", "Remind 'milk' in the phone calendar", """{"text":"milk"}""")

        assertEquals(ContentOrigin.PHONE, labelled.contentOrigin)
        assertEquals(ContentOrigin.PHONE, inCalendar.contentOrigin)
    }

    @Test
    fun `BUG-051 lifecycle lines of calendar changes never carry the event title`() {
        val cases = listOf(
            """{"action":"delete","title":"SecretDentistTitle9"}""" to "cancel",
            """{"action":"update","title":"SecretDentistTitle9"}""" to "change",
            """{"action":"create","title":"SecretDentistTitle9","third_party":true}""" to "change",
        )
        cases.forEachIndexed { index, (args, verb) ->
            val registered = register(
                stageCalendarWrite(key = "c$index", turnId = index + 1L),
                summary = calendarSummary,
                argumentsJson = args,
            )
            val expected = "proposal ${registered.ref} ($verb the appointment in the phone calendar) "

            val cancelled = proposalEvent(registered, ProposalEventOutcome.CANCELLED)
            val settled = proposalSettlementEvent(registered, ProposalOutcome.DONE)

            assertEquals(args, expected + "cancelled", cancelled.text)
            assertEquals(args, expected + "done", settled.text)
            assertEquals(ContentOrigin.PHONE, cancelled.origin)
            assertEquals("the question and card keep the title", calendarSummary, registered.summary)
        }
    }

    @Test
    fun `BUG-051 a create of the driver's own words keeps its title`() {
        val registered = register(
            stageCalendarWrite(),
            summary = calendarSummary,
            argumentsJson = """{"action":"create","title":"SecretDentistTitle9"}""",
        )

        assertTrue(proposalEvent(registered, ProposalEventOutcome.CANCELLED).text.contains("SecretDentistTitle9"))
    }

    // ---------- take-over: confirm-calls M8/L2 and L1 ----------

    private fun stageOffer(key: String = "offer"): Proposal = stageCalendarWrite(key = key, turnId = 9L)

    private fun offer(proposal: Proposal): AppOfferResult =
        registry.offerFromApp(proposal, "Tell them you are late?", "{}", clock.nowMs())

    @Test
    fun `M8 an ignored question stops blocking app offers once its answer window passed`() {
        register(stageV3())
        registry.onQuestionFinished("x1", clock.nowMs())
        val offered = stageOffer()
        assertEquals("still askable", AppOfferResult.Queued, offer(offered))

        clock.advance(AssistantBudgets.QUESTION_LISTEN_MS + 1L)

        assertTrue(offer(offered) is AppOfferResult.Presented)
    }

    @Test
    fun `the answer window runs from the question finish for the length it was given`() {
        register(stageV3(), windowEndMs = null)
        registry.onQuestionPresented("x1")
        registry.anchorPresentation("x1", 1L, clock.nowMs(), clock.nowMs())
        val finishedAt = clock.nowMs()

        val updated = registry.onQuestionFinished("x1", finishedAt, answerWindowMs = 30_000L)

        assertEquals(finishedAt + 30_000L, updated?.listeningWindowEndMs)
        assertTrue(
            registry.evaluateConfirm("x1", ActionOrigin.VOICE, 2L, false, finishedAt + 30_000L) is
                ConfirmDecision.Ready,
        )
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            registry.evaluateConfirm("x1", ActionOrigin.VOICE, 2L, false, finishedAt + 30_001L),
        )
    }

    @Test
    fun `extendAnswerWindow only ever grows the window of the open question`() {
        register(stageV3(), windowEndMs = clock.nowMs() + 10_000L)
        val start = clock.nowMs()

        assertEquals(start + 40_000L, registry.extendAnswerWindow("x1", start, 40_000L)?.listeningWindowEndMs)
        registry.extendAnswerWindow("x1", start, 5_000L)

        assertEquals(start + 40_000L, registry.byRef("x1")!!.listeningWindowEndMs)
    }

    @Test
    fun `restarts stop at twice the window counted from the moment the question was heard`() {
        register(stageV3(), windowEndMs = null)
        val heardAt = clock.nowMs()
        registry.onQuestionPresented("x1")
        registry.onQuestionFinished("x1", heardAt, answerWindowMs = 30_000L)

        fun restartAt(offsetMs: Long) =
            registry.extendAnswerWindow("x1", heardAt + offsetMs, 30_000L)?.listeningWindowEndMs

        assertEquals(heardAt + 55_000L, restartAt(25_000L))
        assertEquals(heardAt + 60_000L, restartAt(50_000L))
        assertEquals(heardAt + 60_000L, restartAt(59_000L))
    }

    @Test
    fun `after the voice session closed only a tap or typing still confirms`() {
        val staged = stageV3()
        register(staged)

        clock.advance(1_000L)
        registry.closeAnswerWindows()
        registry.extendAnswerWindow("x1", clock.nowMs(), 30_000L)

        assertTrue(voiceOk("x1") is ConfirmDecision.Refused)
        assertTrue(
            registry.evaluateConfirm("x1", ActionOrigin.TYPED, 2L, false, clock.nowMs()) is ConfirmDecision.Ready,
        )
        assertNotNull(registry.confirmByTap(staged.id))
    }

    @Test
    fun `extendAnswerWindow does not start a window for a question that was never heard`() {
        register(stageV3(), windowEndMs = null)

        assertNull(registry.extendAnswerWindow("x1", clock.nowMs(), 40_000L))

        assertNull(registry.byRef("x1")!!.listeningWindowEndMs)
    }

    @Test
    fun `extendAnswerWindow leaves an older question behind a newer one alone`() {
        val oldEnd = clock.nowMs() + 10_000L
        register(stageV3(key = "a"), windowEndMs = oldEnd)
        register(stageV3(key = "b", turnId = 2L), windowEndMs = oldEnd)

        assertNull(registry.extendAnswerWindow("x1", clock.nowMs(), 40_000L))

        assertEquals(oldEnd, registry.byRef("x1")!!.listeningWindowEndMs)
    }

    @Test
    fun `extendAnswerWindow leaves answered and cancelled questions alone`() {
        val oldEnd = clock.nowMs() + 10_000L
        val answered = stageV3(key = "a")
        register(answered, windowEndMs = oldEnd)
        registry.confirmByTap(answered.id)
        assertNull(registry.extendAnswerWindow("x1", clock.nowMs(), 40_000L))
        assertEquals(oldEnd, registry.byRef("x1")!!.listeningWindowEndMs)

        register(stageV3(key = "b", turnId = 2L), windowEndMs = oldEnd)
        registry.cancel("x2")
        assertNull(registry.extendAnswerWindow("x2", clock.nowMs(), 40_000L))
        assertEquals(oldEnd, registry.byRef("x2")!!.listeningWindowEndMs)
    }

    @Test
    fun `a window extended past the expiry does not keep the proposal confirmable`() {
        register(stageV3())
        registry.extendAnswerWindow("x1", clock.nowMs(), 2 * ProposalRegistry.PROPOSAL_TTL_MS)

        clock.advance(ProposalRegistry.PROPOSAL_TTL_MS + 1L)

        assertTrue(voiceOk("x1") is ConfirmDecision.Refused)
    }

    @Test
    fun `M8 a write still being sent blocks app offers`() {
        val staged = stageV3()
        register(staged)
        assertNotNull(registry.confirmByTap(staged.id))
        clock.advance(AssistantBudgets.QUESTION_LISTEN_MS + 1L)

        assertEquals(AppOfferResult.Queued, offer(stageOffer()))
    }

    @Test
    fun `L2 a failed write keeps its retry ahead of app offers until it expires`() {
        val staged = stageV3()
        register(staged)
        registry.confirmByTap(staged.id)
        registry.settle(staged.id, ProposalOutcome.FAILED)
        clock.advance(AssistantBudgets.QUESTION_LISTEN_MS + 1L)
        assertEquals(AppOfferResult.Queued, offer(stageOffer()))

        clock.advance(ProposalRegistry.PROPOSAL_TTL_MS)

        assertTrue(offer(stageOffer("later-offer")) is AppOfferResult.Presented)
    }

    @Test
    fun `L1 an unknown write is not retried by an answer that started before it was reported`() {
        val staged = stageV3()
        register(staged)
        registry.beginConfirm("x1", voiceEvidence(), 2L, false, clock.nowMs())
        clock.advance(5_000L)
        registry.settle(staged.id, ProposalOutcome.OUTCOME_UNKNOWN)

        val earlier = registry.beginConfirm(
            "x1",
            voiceEvidence(atMs = clock.nowMs() - 2_000L),
            3L,
            false,
            clock.nowMs(),
        )
        assertEquals(ConfirmDecision.Refused(ProposalRefusal.NOT_CONFIRMED), earlier)

        clock.advance(1_000L)
        assertTrue(registry.beginConfirm("x1", voiceEvidence(), 4L, false, clock.nowMs()) is ConfirmDecision.Ready)
    }

    @Test
    fun `D-9 clearing the origin sink restores the legacy string sink`() {
        val originEvents = mutableListOf<String>()
        gate.setProposalEventSinkWithOrigin { line, _ -> originEvents += line }
        gate.setProposalEventSinkWithOrigin(null)

        register(stageV3())
        registry.cancel("x1")

        assertTrue(originEvents.isEmpty())
        assertTrue("legacy sink receives the line again: $events", events.any { it.contains("x1") && it.contains("cancelled") })
    }
}
