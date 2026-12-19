package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.entities.PresentationLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The AV-04 gate decision table with a fake clock, plus the memory write guard (Section 4.12). */
class SensitiveActionGateTest {

    private val clock = FakeClock(startMs = 1_000_000L)
    private val log = PresentationLog(clock::nowMs)
    private val gate = SensitiveActionGate(log, clock::nowMs)

    private val placeRef: EntityRef = EntityRef.of(EntityKind.PLACE, 1)
    private val contactRef: EntityRef = EntityRef.of(EntityKind.CONTACT, 1)
    private val weatherRef: EntityRef = EntityRef.of(EntityKind.WEATHER, 1)

    private fun callCtx(turnId: Long, chooseNumber: Boolean = false, confirmAll: Boolean = false) =
        GateContext(
            origin = ActionOrigin.VOICE,
            turnId = turnId,
            confirmAllCalls = confirmAll,
            chooseNumber = chooseNumber,
        )

    private fun callDecision(ref: EntityRef, turnId: Long, chooseNumber: Boolean = false, confirmAll: Boolean = false) =
        gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(ref),
            callCtx(turnId, chooseNumber, confirmAll),
        )

    private fun needsConfirmation(decision: GateDecision): GateDecision.ConfirmationRequired {
        assertTrue("expected needs_confirmation, got $decision", decision is GateDecision.ConfirmationRequired)
        return decision as GateDecision.ConfirmationRequired
    }

    @Test
    fun `unpresented target stages a confirmation proposal`() {
        val decision = needsConfirmation(callDecision(placeRef, turnId = 1L))
        assertEquals(ConfirmationStatus.NEEDS_CONFIRMATION, decision.status)
        assertEquals("pr1", decision.proposal.id)
        assertEquals(SensitiveActionKind.CALL, decision.proposal.action)
        assertEquals(ActionTarget.Entity(placeRef), decision.proposal.target)
        assertEquals(decision.proposal, gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef)))
    }

    @Test
    fun `automation is denied before any other rule`() {
        val decision = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(weatherRef),
            GateContext(origin = ActionOrigin.AUTOMATION, turnId = 1L),
        )
        assertEquals(GateDecision.Denied(GateDenyReason.NOT_IN_AUTOMATION), decision)
    }

    @Test
    fun `invalid routed pairs are denied`() {
        assertEquals(
            GateDecision.Denied(GateDenyReason.INVALID_TARGET),
            gate.check(SensitiveActionKind.CALL, ActionTarget.Entity(weatherRef), callCtx(1L)),
        )
        assertEquals(
            GateDecision.Denied(GateDenyReason.INVALID_TARGET),
            gate.check(
                SensitiveActionKind.FORGET_ALL,
                ActionTarget.Entity(placeRef),
                callCtx(1L),
            ),
        )
    }

    @Test
    fun `earlier presentation allows inside the window and not past it`() {
        log.recordCard(placeRef, turnId = 1L)
        clock.advance(60_000L)
        assertEquals(GateDecision.Allowed, callDecision(placeRef, turnId = 2L))

        clock.advance(540_001L)
        val decision = needsConfirmation(callDecision(placeRef, turnId = 2L))
        assertEquals(ConfirmationStatus.NEEDS_CONFIRMATION, decision.status)
    }

    @Test
    fun `same turn presentation never allows`() {
        log.recordCard(placeRef, turnId = 1L)
        needsConfirmation(callDecision(placeRef, turnId = 1L))
    }

    @Test
    fun `harness card tap with matching action and target allows`() {
        val tapped = TappedCardAction(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        val decision = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(placeRef),
            GateContext(origin = ActionOrigin.CARD_ACTION, turnId = 1L, tappedCard = tapped),
        )
        assertEquals(GateDecision.Allowed, decision)
    }

    @Test
    fun `harness card tap for a different target does not allow`() {
        val tapped = TappedCardAction(SensitiveActionKind.CALL, ActionTarget.Entity(contactRef))
        val decision = gate.check(
            SensitiveActionKind.CALL,
            ActionTarget.Entity(placeRef),
            GateContext(origin = ActionOrigin.CARD_ACTION, turnId = 1L, tappedCard = tapped),
        )
        needsConfirmation(decision)
    }

    @Test
    fun `confirm all calls skips the presentation rule`() {
        log.recordCard(placeRef, turnId = 1L)
        clock.advance(5_000L)
        val decision = needsConfirmation(callDecision(placeRef, turnId = 2L, confirmAll = true))
        assertEquals(ConfirmationStatus.NEEDS_CONFIRMATION, decision.status)
        // The staged proposal itself still confirms the next attempt.
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        clock.advance(5_000L)
        assertEquals(GateDecision.Allowed, callDecision(placeRef, turnId = 3L, confirmAll = true))
    }

    @Test
    fun `choose number stages a choose_number proposal visible via openProposal`() {
        val decision = needsConfirmation(callDecision(contactRef, turnId = 1L, chooseNumber = true))
        assertEquals(ConfirmationStatus.CHOOSE_NUMBER, decision.status)
        val open = gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(contactRef))
        assertNotNull(open)
        assertEquals(decision.proposal, open)
        assertEquals(ProposalState.STAGED, open!!.state)
    }

    @Test
    fun `shown proposal allows a later chosen-number call`() {
        needsConfirmation(callDecision(placeRef, turnId = 1L))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        clock.advance(30_000L)
        assertEquals(GateDecision.Allowed, callDecision(placeRef, turnId = 2L))
    }

    @Test
    fun `cancelled proposal no longer allows under always confirm calls`() {
        // With confirm-all on the presentation rule is skipped for calls, so only the proposal
        // rule can allow; a cancelled proposal must not.
        needsConfirmation(callDecision(placeRef, turnId = 1L, confirmAll = true))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        assertTrue(gate.cancel(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef), atMs = clock.nowMs()))
        clock.advance(5_000L)
        val decision = needsConfirmation(callDecision(placeRef, turnId = 2L, confirmAll = true))
        assertEquals("pr2", decision.proposal.id)
    }

    @Test
    fun `shown confirmation card presents the target for a later call`() {
        // Section 4.9(a): a target shown on a harness card (confirmation card included) in an
        // earlier turn counts as presented (scenario S4d); cancelling the proposal does not
        // revoke that presentation when always-confirm-calls is off.
        needsConfirmation(callDecision(placeRef, turnId = 1L))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        assertTrue(gate.cancel(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef), atMs = clock.nowMs()))
        clock.advance(5_000L)
        assertEquals(GateDecision.Allowed, callDecision(placeRef, turnId = 2L))
    }

    @Test
    fun `expired proposal still allows inside the window`() {
        needsConfirmation(callDecision(placeRef, turnId = 1L))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        assertTrue(gate.expire(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef), atMs = clock.nowMs()))
        clock.advance(120_000L)
        assertEquals(GateDecision.Allowed, callDecision(placeRef, turnId = 2L))
    }

    @Test
    fun `proposal window closes ten minutes after it was shown`() {
        needsConfirmation(callDecision(placeRef, turnId = 1L))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        clock.advance(600_001L)
        needsConfirmation(callDecision(placeRef, turnId = 2L))
    }

    @Test
    fun `staging again in a later turn cancels the stale staged proposal`() {
        val first = needsConfirmation(callDecision(placeRef, turnId = 1L))
        val second = needsConfirmation(callDecision(placeRef, turnId = 2L))
        assertEquals(ProposalState.CANCELLED, gate.proposals().first { it.id == first.proposal.id }.state)
        assertEquals(second.proposal, gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef)))
    }

    @Test
    fun `staging twice in one turn returns the same proposal`() {
        val first = needsConfirmation(callDecision(placeRef, turnId = 1L))
        val second = needsConfirmation(callDecision(placeRef, turnId = 1L))
        assertEquals(first.proposal.id, second.proposal.id)
        assertEquals(1, gate.proposals().size)
    }

    @Test
    fun `vehicle commands and forget all route through the same gate`() {
        val vehicle = gate.check(
            SensitiveActionKind.VEHICLE_COMMAND,
            ActionTarget.VehicleCommand("unlock_doors"),
            GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
        )
        needsConfirmation(vehicle)

        val forgetAll = gate.check(
            SensitiveActionKind.FORGET_ALL,
            ActionTarget.ForgetAll,
            GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
        )
        needsConfirmation(forgetAll)

        assertNull(gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef)))
    }

    @Test
    fun `visible confirmation suspends idle expiry only while shown and fresh`() {
        assertFalse(gate.hasVisibleConfirmation(clock.nowMs()))
        needsConfirmation(callDecision(placeRef, turnId = 1L))
        assertFalse("staged but not shown does not suspend", gate.hasVisibleConfirmation(clock.nowMs()))
        gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(placeRef))
        assertTrue(gate.hasVisibleConfirmation(clock.nowMs()))
        clock.advance(600_001L)
        assertFalse(gate.hasVisibleConfirmation(clock.nowMs()))
    }

    @Test
    fun `memory guard blocks the tainted turn and the next turn only`() {
        val guard = MemoryWriteGuard()
        guard.onTurnStart()
        assertEquals(MemoryWriteDecision.ALLOWED, guard.check(ActionOrigin.VOICE))

        guard.markTainted()
        assertEquals(MemoryWriteDecision.BLOCKED_UNTRUSTED, guard.check(ActionOrigin.VOICE))
        guard.onTurnComplete()

        guard.onTurnStart()
        assertEquals(
            "the turn after untrusted content is also blocked",
            MemoryWriteDecision.BLOCKED_UNTRUSTED,
            guard.check(ActionOrigin.VOICE),
        )
        guard.onTurnComplete()

        guard.onTurnStart()
        assertEquals(MemoryWriteDecision.ALLOWED, guard.check(ActionOrigin.VOICE))
    }

    @Test
    fun `memory guard denies automation regardless of taint`() {
        val guard = MemoryWriteGuard()
        assertEquals(MemoryWriteDecision.DENIED_AUTOMATION, guard.check(ActionOrigin.AUTOMATION))
        guard.markTainted()
        assertEquals(MemoryWriteDecision.DENIED_AUTOMATION, guard.check(ActionOrigin.AUTOMATION))
    }

    @Test
    fun `memory guard reset clears both turns`() {
        val guard = MemoryWriteGuard()
        guard.markTainted()
        guard.reset()
        assertEquals(MemoryWriteDecision.ALLOWED, guard.check(ActionOrigin.VOICE))
    }
}
