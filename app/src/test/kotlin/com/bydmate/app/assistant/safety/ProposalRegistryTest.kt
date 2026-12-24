package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.testkit.FakeClock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U2 proposals (plan AV-17, Section 4.10 item 2, BUG-021 item 3): registry lifecycle,
 * every `confirm` rule (a)-(e), the S69/S70/S74 analogues, atomicity, and the v2 gate
 * invariants — stale SHOWN/EXPIRED proposals no longer authorize, v3 targets never pass the
 * presentation rule, SYSTEM/AUTOMATION/CARD_TAP never create or confirm.
 */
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

    private fun register(proposal: Proposal, atMs: Long = clock.nowMs(), windowEndMs: Long? = null): Proposal {
        val registered = registry.register(proposal, "summary", "{}", atMs, windowEndMs)
        assertNotNull(registered)
        return registered!!
    }

    private fun voiceOk(ref: String, turnId: Long = 2L, atMs: Long = clock.nowMs()) =
        registry.evaluateConfirm(ref, ActionOrigin.VOICE, turnId, tainted = false, atMs = atMs)

    @Test
    fun `register assigns x refs supersedes older and stamps expiry and window`() {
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
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)
        assertEquals(second.id, registry.latestUnresolved()?.id)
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
        assertEquals(ProposalState.CONFIRMED, confirmed!!.state)
        // A tap for a different/unknown id confirms nothing.
        assertNull(registry.confirmByTap("nope"))
        // The in-flight tap blocks a voice confirm of the same proposal.
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED),
            voiceOk("x1"),
        )
    }

    @Test
    fun `beginConfirm is atomic so a double confirm runs once`() {
        val staged = stageV3()
        register(staged)
        val first = registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs())
        assertTrue(first is ConfirmDecision.Ready)
        val second = registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs())
        assertEquals(ConfirmDecision.Refused(ProposalRefusal.NOT_PRESENTED), second)

        registry.settle(staged.id, ProposalOutcome.DONE)
        assertEquals(ProposalState.DONE, registry.byRef("x1")!!.state)
        assertTrue(voiceOk("x1") is ConfirmDecision.AlreadyDone)
    }

    @Test
    fun `outcome unknown keeps the op key and retries only while latest (S74)`() {
        val staged = stageV3()
        val presented = register(staged)
        val begun = registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs())
        assertTrue(begun is ConfirmDecision.Ready)
        registry.settle(staged.id, ProposalOutcome.OUTCOME_UNKNOWN)
        assertEquals(ProposalState.UNKNOWN, registry.byRef("x1")!!.state)

        val retry = registry.beginConfirm("x1", ActionOrigin.VOICE, 3L, false, clock.nowMs())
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
        assertTrue(registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs()) is ConfirmDecision.Ready)
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 3L))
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
        assertTrue(registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs()) is ConfirmDecision.Ready)
        clock.advance(100L)
        register(stageV3(key = "b", turnId = 3L))
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)

        registry.settle(first.id, ProposalOutcome.FAILED)
        assertEquals(ProposalState.SUPERSEDED, registry.byRef("x1")!!.state)
        assertEquals(
            ConfirmDecision.Refused(ProposalRefusal.SUPERSEDED),
            voiceOk("x1", turnId = 4L),
        )
    }

    @Test
    fun `failed confirmed proposal retries with same op key while latest`() {
        val staged = stageV3()
        val presented = register(staged)
        registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs())
        registry.settle(staged.id, ProposalOutcome.FAILED)
        assertEquals(ProposalState.CONFIRMED, registry.byRef("x1")!!.state)

        val retry = registry.beginConfirm("x1", ActionOrigin.VOICE, 3L, false, clock.nowMs())
        assertTrue(retry is ConfirmDecision.Ready)
        assertEquals(presented.opKey, (retry as ConfirmDecision.Ready).proposal.opKey)
    }

    @Test
    fun `abandon closes a staged v3 proposal so it can never confirm`() {
        val staged = stageV3()
        register(staged)
        registry.beginConfirm("x1", ActionOrigin.VOICE, 2L, false, clock.nowMs())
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
}
