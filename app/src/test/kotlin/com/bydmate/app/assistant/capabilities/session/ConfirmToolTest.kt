package com.bydmate.app.assistant.capabilities.session

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.fakes.fakeWriteRunner
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.AnswerEvidence
import com.bydmate.app.assistant.safety.AnswerOrigin
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRisk
import kotlinx.coroutines.CancellationException
import com.bydmate.app.assistant.fakes.validatedArgs
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U2 `confirm` tool (plan AV-17, Appendix A, S74): done ends the turn, `already_done`,
 * `outcome_unknown` retry with the same `op_key`, tainted refusals omit the proposal key,
 * and a missing/throwing handler never leaves the proposal confirmable.
 */
class ConfirmToolTest {

    private val clock = FakeClock(startMs = 1_000_000L)
    private val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
    private val seenOpKeys = mutableListOf<String?>()
    private val seenArgs = mutableListOf<String?>()

    private var handlerResult: ProposalExecutionResult = ProposalExecutionResult.done()
    private var handlerError: Throwable? = null

    private val handler = object : ProposalHandler {
        override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE
        override suspend fun execute(proposal: com.bydmate.app.assistant.safety.Proposal): ProposalExecutionResult {
            seenOpKeys += proposal.opKey
            seenArgs += proposal.normalizedArguments
            handlerError?.let { throw it }
            return handlerResult
        }
    }

    private fun tool(handlers: ProposalHandlers = ProposalHandlers(setOf(handler))) =
        ConfirmTool(fakeWriteRunner(handlers))

    /** Stages and registers x1 in turn 1; returns its proposal id. */
    private fun presented(): String {
        val decision = gate.check(
            SensitiveActionKind.MESSAGE_WRITE,
            ActionTarget.MessageWrite("k1"),
            GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
        )
        assertTrue(decision is GateDecision.ConfirmationRequired)
        val proposal = (decision as GateDecision.ConfirmationRequired).proposal
        val registered = gate.registry.register(
            proposal,
            "Send to Anna",
            """{"text":"hi"}""",
            clock.nowMs(),
            listeningWindowEndMs = clock.nowMs() + 15_000L,
        )
        assertEquals("x1", registered!!.ref)
        return proposal.id
    }

    private fun context(
        turnId: Long,
        tainted: Boolean = false,
        origin: ToolOrigin = ToolOrigin.VOICE,
        answerStartedAtMs: Long? = null,
    ): ToolContext {
        val context = ToolContext(
            origin = origin,
            turnId = turnId.toString(),
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = turnId,
                    entities = EntityStore(),
                    gate = gate,
                    memoryGuard = MemoryWriteGuard(),
                    answer = answerStartedAtMs?.let { AnswerEvidence(AnswerOrigin.VOICE, it) },
                ),
            ),
        )
        if (tainted) {
            // Internal to the main module; test source is a friend module and calls it
            // directly, exactly as the executor does in production.
            context.markTainted()
        }
        return context
    }

    private fun args() = validatedArgs(tool(), """{"proposal":"x1"}""")

    @Test
    fun `done ends the turn and the handler ran with the staged op key`() = runTest {
        val id = presented()
        val result = tool().execute(args(), context(turnId = 2L))

        assertTrue(result.ok)
        assertEquals("done", result.status)
        assertTrue("done must end the turn so the app speaks", result.endsTurn)
        assertEquals(1, seenOpKeys.size)
        assertEquals(listOf("""{"text":"hi"}"""), seenArgs)
        assertEquals(ProposalState.DONE, gate.registry.byRef("x1")!!.state)
        assertEquals(id, gate.registry.byRef("x1")!!.id)
    }

    @Test
    fun `second confirm of a done proposal is already_done and runs nothing`() = runTest {
        presented()
        tool().execute(args(), context(turnId = 2L))
        val second = tool().execute(args(), context(turnId = 3L))

        assertTrue(second.ok)
        assertEquals("already_done", second.status)
        assertEquals(1, seenOpKeys.size)
    }

    @Test
    fun `outcome unknown then retry reuses the op key and replay answers already_done (S74)`() = runTest {
        presented()
        handlerResult = ProposalExecutionResult.outcomeUnknown()
        val first = tool().execute(args(), context(turnId = 2L))
        assertEquals("outcome_unknown", first.status)
        assertFalse(first.ok)
        assertEquals(ProposalState.UNKNOWN, gate.registry.byRef("x1")!!.state)

        // An answer that started before the outcome was reported was not about the retry.
        handlerResult = ProposalExecutionResult.alreadyDone()
        val early = tool().execute(args(), context(turnId = 3L, answerStartedAtMs = clock.nowMs() - 1L))
        assertEquals("failed", early.status)
        assertEquals(1, seenOpKeys.size)

        clock.advance(1_000L)
        val retry = tool().execute(args(), context(turnId = 3L, answerStartedAtMs = clock.nowMs()))
        assertEquals("already_done", retry.status)
        assertEquals(2, seenOpKeys.size)
        assertEquals("retry must reuse the same op_key", seenOpKeys[0], seenOpKeys[1])
        assertEquals(ProposalState.DONE, gate.registry.byRef("x1")!!.state)
    }

    @Test
    fun `tainted refusal omits the proposal key (S69)`() = runTest {
        presented()
        val result = tool().execute(args(), context(turnId = 2L, tainted = true))

        assertEquals("tainted", result.status)
        assertFalse("tainted result must not carry a proposal key", result.json.contains(""""proposal""""))
        assertTrue(seenOpKeys.isEmpty())
    }

    @Test
    fun `failed handler settles failed and retries only after a fresh answer (D-8)`() = runTest {
        presented()
        handlerResult = ProposalExecutionResult.failed("no route")
        val first = tool().execute(args(), context(turnId = 2L))
        assertEquals("failed", first.status)
        assertTrue(first.json.contains("no route"))
        assertEquals(ProposalState.FAILED, gate.registry.byRef("x1")!!.state)

        // The failed write's own answer cannot replay it; only a fresh answer that
        // started after the failure was reported may run the handler again.
        val stale = tool().execute(args(), context(turnId = 3L))
        assertEquals("failed", stale.status)
        assertEquals(1, seenOpKeys.size)

        clock.advance(1_000L)
        handlerResult = ProposalExecutionResult.done()
        val retry = tool().execute(
            args(),
            context(turnId = 3L, answerStartedAtMs = clock.nowMs()),
        )
        assertEquals("done", retry.status)
        assertEquals(seenOpKeys[0], seenOpKeys[1])
    }

    @Test
    fun `throwing handler becomes failed and a fresh answer retries it`() = runTest {
        presented()
        handlerError = IllegalStateException("boom")
        val first = tool().execute(args(), context(turnId = 2L))
        assertEquals("failed", first.status)
        assertEquals(ProposalState.FAILED, gate.registry.byRef("x1")!!.state)

        clock.advance(1_000L)
        handlerError = null
        handlerResult = ProposalExecutionResult.done()
        val retry = tool().execute(
            args(),
            context(turnId = 3L, answerStartedAtMs = clock.nowMs()),
        )
        assertEquals("done", retry.status)
    }

    @Test
    fun `missing handler abandons the proposal so it never confirms again`() = runTest {
        presented()
        val result = tool(ProposalHandlers.EMPTY).execute(args(), context(turnId = 2L))

        assertEquals("failed", result.status)
        assertEquals(ProposalState.CANCELLED, gate.registry.byRef("x1")!!.state)
        val again = tool().execute(args(), context(turnId = 3L))
        assertEquals("cancelled", again.status)
    }

    @Test
    fun `unknown proposal is not_presented`() = runTest {
        val result = tool().execute(validatedArgs(tool(), """{"proposal":"x9"}"""), context(turnId = 2L))
        assertEquals("not_presented", result.status)
        assertTrue(result.json.contains("x9"))
    }

    @Test
    fun `blank proposal is invalid args`() = runTest {
        val result = tool().execute(validatedArgs(tool(), """{"proposal":"  "}"""), context(turnId = 2L))
        assertEquals("invalid_args", result.status)
    }

    @Test
    fun `system context without a scope is an internal error not a run`() = runTest {
        // SYSTEM turns are offered no tools by the registry; if one somehow runs, the missing
        // capability scope must fail closed rather than confirm anything.
        presented()
        val bare = ToolContext(origin = ToolOrigin.SYSTEM, turnId = "2")
        val result = tool().execute(args(), bare)
        assertEquals("internal_error", result.status)
        assertTrue(seenOpKeys.isEmpty())
        assertEquals(
            "the missing-scope path must not settle the proposal",
            ProposalState.SHOWN,
            gate.registry.byRef("x1")!!.state,
        )
    }

    @Test
    fun `policy is sensitive exclusive eight seconds and automation denied`() = runTest {
        val policy = tool().policy
        assertEquals(ToolRisk.SENSITIVE, policy.risk)
        assertEquals(ToolConcurrency.EXCLUSIVE, policy.concurrency)
        assertEquals(8_000L, policy.timeoutMs)
        assertEquals(ToolAutomation.DENIED, policy.automation)
        assertEquals(policy, tool().policyFor(args()))

        assertTrue(tool().available(AvailabilityContext(ToolOrigin.VOICE)))
        assertFalse(
            tool().available(
                AvailabilityContext(
                    ToolOrigin.VOICE,
                    CapabilityAvailability(reminders = false),
                ),
            ),
        )
    }

    @Test
    fun `system and automation contexts with a scope are refused by the registry`() = runTest {
        presented()
        for (origin in listOf(ToolOrigin.SYSTEM, ToolOrigin.AUTOMATION)) {
            val result = tool().execute(args(), context(turnId = 2L, origin = origin))
            assertEquals("$origin must be refused", "not_presented", result.status)
        }
        assertTrue(seenOpKeys.isEmpty())
        assertEquals(ProposalState.SHOWN, gate.registry.byRef("x1")!!.state)
    }

    @Test
    fun `handler's own cancellation settles unknown and never stays sending (D-6)`() = runTest {
        presented()
        handlerError = CancellationException("cancelled")
        // The write runs in its own job (D-6), so a CancellationException can only come from
        // the handler itself: the write may have reached the phone, so it is outcome_unknown.
        val first = tool().execute(args(), context(turnId = 2L))
        assertEquals("outcome_unknown", first.status)
        assertEquals(ProposalState.UNKNOWN, gate.registry.byRef("x1")!!.state)

        // Without a fresh driver answer the same write is not started twice.
        handlerError = null
        handlerResult = ProposalExecutionResult.done()
        val retry = tool().execute(args(), context(turnId = 3L))
        assertEquals("failed", retry.status)
        assertEquals(1, seenOpKeys.size)
    }

    @Test
    fun `handler throwable settles unknown and retries with the same op key`() = runTest {
        presented()
        handlerError = AssertionError("boom")
        // A crashing (non-Exception) handler becomes outcome_unknown in the runner: the
        // write may have reached the phone, so a retry reuses the same op_key.
        val first = tool().execute(args(), context(turnId = 2L))
        assertEquals("outcome_unknown", first.status)
        assertEquals(ProposalState.UNKNOWN, gate.registry.byRef("x1")!!.state)

        handlerError = null
        handlerResult = ProposalExecutionResult.done()
        clock.advance(1_000L)
        val retry = tool().execute(args(), context(turnId = 3L, answerStartedAtMs = clock.nowMs()))
        assertEquals("done", retry.status)
        assertEquals(seenOpKeys[0], seenOpKeys[1])
    }
}
