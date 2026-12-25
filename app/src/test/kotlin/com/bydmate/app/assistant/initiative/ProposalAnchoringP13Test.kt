package com.bydmate.app.assistant.initiative

import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P13EngineHarness
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4-INT proposal anchoring for app-created proactive offers (Section 4.8.5, AV-17 (d)): the
 * running-late message proposal is registered before its SYSTEM turn exists, anchored at
 * delivery (chime only after the anchor), confirmable inside the speech-end question window,
 * abandoned when no listening window opens, and dropped as `unanchored_proposal` when anchoring
 * fails. Also pins the phone-clock versus head-unit-clock expiry split between the briefing
 * stamps and the initiative engine.
 */
class ProposalAnchoringP13Test {

    private class RecordingMessageHandler : ProposalHandler {
        override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE
        val executed = mutableListOf<Proposal>()

        override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
            executed += proposal
            return ProposalExecutionResult.done()
        }
    }

    private fun registerMessageProposal(
        conversation: Conversation,
        targetKey: String = "route:thread-9",
    ): String {
        val gate = conversation.gate
        val decision = gate.check(
            SensitiveActionKind.MESSAGE_WRITE,
            ActionTarget.MessageWrite(targetKey),
            GateContext(origin = ActionOrigin.CARD_ACTION, turnId = conversation.nextTurnId + 1),
        )
        assertTrue("expected staging, got $decision", decision is GateDecision.ConfirmationRequired)
        val staged = (decision as GateDecision.ConfirmationRequired).proposal
        val registered = gate.registry.register(
            staged,
            "message to Jan (c1) via WhatsApp",
            """{"kind":"new","recipient":"Jan","app":"whatsapp","text":"I'll be about 10 minutes late.","route":"whatsapp_saved_link","thread_id":"thread-9","age_min":12,"name":"Jan"}""",
        )
        assertNotNull(registered)
        return registered!!.ref!!
    }

    private fun lateInitiative(ref: String, now: Long) = Initiative(
        id = "running-late-evt-1-$now",
        kind = InitiativeKind.RUNNING_LATE,
        text = "You'll be about 10 minutes late for Dentist. Send Jan a message that you're running late?",
        triggerText = "ETA 09:40, 10 min after the start. $ref = message to Jan (c1) via WhatsApp.",
        offer = InitiativeOffer(
            question = "Send Jan a message that you're running late?",
            proposalRef = ref,
        ),
        createdAtMs = now,
        dedupeKey = "evt-1@1",
    )

    private fun confirmContext(conversation: Conversation, turnId: Long) = ToolContext(
        origin = ToolOrigin.VOICE,
        turnId = turnId.toString(),
        attachments = mapOf(
            CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                turnId = turnId,
                entities = EntityStore(),
                gate = conversation.gate,
                memoryGuard = MemoryWriteGuard(),
            ),
        ),
    )

    @Suppress("LongMethod") // anchoring lifecycle in one test: register, deliver, window, confirm
    @Test
    fun `anchored proposal confirms after system delivery inside the question window`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val conversation = harness.conversation()
            val gate = conversation.gate
            val ref = registerMessageProposal(conversation)
            assertEquals("x1", ref)
            val handler = RecordingMessageHandler()
            val tool = ConfirmTool(
                com.bydmate.app.assistant.fakes.fakeWriteRunner(
                    ProposalHandlers(setOf(handler)),
                    settings = harness.settings,
                    stage = harness.stage,
                    engine = dagger.Lazy { harness.engine },
                    bridge = dagger.Lazy { harness.bridge },
                    scope = harness.scope,
                ),
            )
            var chimes = 0
            var anchoredAtChime = false
            val deliverer = SystemTurnDeliverer(
                engine = harness.engine,
                stage = harness.stage,
                chimeEnabled = { true },
                playChime = {
                    chimes++
                    anchoredAtChime = gate.registry.byRef(ref)?.presentedTurnId != null
                },
                voiceBridge = harness.bridge,
            )

            val result = deliverer.deliver(
                lateInitiative(ref, gate.nowMs()),
                TurnTrace(ActionOrigin.SYSTEM) { gate.nowMs() },
                InitiativeDeliveryOptions(),
            )

            assertTrue("anchored delivery must be delivered", result.delivered)
            assertEquals(null, result.skippedReason)
            assertEquals("chime plays once, after the anchor", 1, chimes)
            assertTrue("the anchor is already stamped when the chime plays", anchoredAtChime)
            assertTrue(
                "the offer question is spoken",
                harness.speech.allTexts().any { it.contains("Send Jan a message") },
            )

            val anchored = gate.registry.byRef(ref)!!
            assertEquals(ProposalState.SHOWN, anchored.state)
            val presentedTurnId = anchored.presentedTurnId!!
            assertEquals(
                "anchored to the delivered SYSTEM turn",
                conversation.nextTurnId,
                presentedTurnId,
            )

            // Speech ends: the Stage opens the QUESTION window and the bridge extends the
            // anchored listening window to the speech-end instant plus the window.
            harness.advance(5_000L)
            harness.speech.lastHandle().fireEnd(0)
            harness.speech.lastHandle().fireDrained()
            P2Harness.awaitTrue {
                harness.port.listeningOutputs.any {
                    it is ListeningOutput.Listen && it.mode == ListeningMode.QUESTION
                }
            }
            val widened = gate.registry.byRef(ref)!!
            assertTrue(
                "window must extend past the anchor instant: ${widened.listeningWindowEndMs}",
                widened.listeningWindowEndMs!! > anchored.listeningWindowEndMs!!,
            )

            val confirmResult = tool.execute(
                validatedArgs(tool, """{"proposal":"x1"}"""),
                confirmContext(conversation, presentedTurnId + 1),
            )
            assertTrue("confirm must succeed: $confirmResult", confirmResult.ok)
            assertEquals("done", confirmResult.status)
            assertEquals(1, handler.executed.size)
            assertTrue(
                "handler ran the registered message arguments",
                handler.executed.single().normalizedArguments.orEmpty().contains("thread-9"),
            )
            assertEquals(ProposalState.DONE, gate.registry.byRef(ref)!!.state)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `proposal is abandoned when no listening window opens`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val conversation = harness.conversation()
            val gate = conversation.gate
            val ref = registerMessageProposal(conversation)
            val deliverer = SystemTurnDeliverer(
                engine = harness.engine,
                stage = harness.stage,
                voiceBridge = harness.bridge,
            )
            val result = deliverer.deliver(
                lateInitiative(ref, gate.nowMs()),
                TurnTrace(ActionOrigin.SYSTEM) { gate.nowMs() },
                InitiativeDeliveryOptions(),
            )
            assertTrue(result.delivered)
            assertEquals(ProposalState.SHOWN, gate.registry.byRef(ref)!!.state)

            harness.port.sessionOpen = false
            harness.port.openSessionResult = false
            harness.speech.lastHandle().fireEnd(0)
            harness.speech.lastHandle().fireDrained()

            P2Harness.awaitTrue {
                gate.registry.byRef(ref)?.state == ProposalState.CANCELLED
            }
            val cancelledRef = gate.registry.byRef(ref)!!.ref!!
            val handler = RecordingMessageHandler()
            val tool = ConfirmTool(
                com.bydmate.app.assistant.fakes.fakeWriteRunner(
                    ProposalHandlers(setOf(handler)),
                    settings = harness.settings,
                    stage = harness.stage,
                    engine = dagger.Lazy { harness.engine },
                    bridge = dagger.Lazy { harness.bridge },
                    scope = harness.scope,
                ),
            )
            val presentedTurnId = checkNotNull(gate.registry.byRef(ref)!!.presentedTurnId)
            val confirmResult = tool.execute(
                validatedArgs(tool, """{"proposal":"$cancelledRef"}"""),
                confirmContext(conversation, presentedTurnId + 1),
            )
            assertTrue("a cancelled proposal cannot confirm", !confirmResult.ok)
            assertTrue(handler.executed.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun `unregistered proposal ref is dropped unanchored without speech or chime`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val conversation = harness.conversation()
            var chimes = 0
            val deliverer = SystemTurnDeliverer(
                engine = harness.engine,
                stage = harness.stage,
                chimeEnabled = { true },
                playChime = { chimes++ },
                voiceBridge = harness.bridge,
            )

            val result = deliverer.deliver(
                lateInitiative("x9", conversation.gate.nowMs()),
                TurnTrace(ActionOrigin.SYSTEM) { conversation.gate.nowMs() },
                InitiativeDeliveryOptions(),
            )

            assertTrue(result.delivered)
            assertEquals("unanchored_proposal", result.skippedReason)
            assertEquals("no chime before an unanchored drop", 0, chimes)
            assertTrue(
                "the offer question must never be spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().none { it.contains("Send Jan a message") },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `older proposal can no longer anchor once a newer one is registered`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val conversation = harness.conversation()
            val gate = conversation.gate
            val first = registerMessageProposal(conversation, targetKey = "route:thread-1")
            val second = registerMessageProposal(conversation, targetKey = "route:thread-2")
            assertEquals("x1", first)
            assertEquals("x2", second)
            // D-8: registering the newer proposal supersedes nothing yet; the older one
            // simply stops being the latest unresolved proposal, so it can no longer anchor.
            assertEquals(ProposalState.SHOWN, gate.registry.byRef(first)!!.state)
            assertEquals(second, gate.registry.latestUnresolved()?.ref)

            var chimes = 0
            val deliverer = SystemTurnDeliverer(
                engine = harness.engine,
                stage = harness.stage,
                chimeEnabled = { true },
                playChime = { chimes++ },
                voiceBridge = harness.bridge,
            )
            val result = deliverer.deliver(
                lateInitiative(first, gate.nowMs()),
                TurnTrace(ActionOrigin.SYSTEM) { gate.nowMs() },
                InitiativeDeliveryOptions(),
            )

            assertEquals("unanchored_proposal", result.skippedReason)
            assertEquals(0, chimes)
            assertTrue(harness.speech.allTexts().none { it.contains("Send Jan a message") })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `second anchor keeps the delivered turn and only grows the window`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val conversation = harness.conversation()
            val gate = conversation.gate
            val ref = registerMessageProposal(conversation)
            val deliverer = SystemTurnDeliverer(
                engine = harness.engine,
                stage = harness.stage,
                voiceBridge = harness.bridge,
            )
            deliverer.deliver(
                lateInitiative(ref, gate.nowMs()),
                TurnTrace(ActionOrigin.SYSTEM) { gate.nowMs() },
                InitiativeDeliveryOptions(),
            )
            val anchored = gate.registry.byRef(ref)!!
            val windowEnd = anchored.listeningWindowEndMs!!

            val reanchored = gate.anchorSystemProposal(
                ref,
                presentedTurnId = anchored.presentedTurnId!! + 99,
                listeningWindowEndMs = windowEnd + 60_000L,
                atMs = gate.nowMs(),
            )
            assertNotNull(reanchored)
            assertEquals(
                "the first anchor owns the presented turn",
                anchored.presentedTurnId,
                reanchored!!.presentedTurnId,
            )
            assertEquals(windowEnd + 60_000L, reanchored.listeningWindowEndMs)

            val shrunk = gate.anchorSystemProposal(
                ref,
                presentedTurnId = anchored.presentedTurnId!! + 100,
                listeningWindowEndMs = windowEnd,
                atMs = gate.nowMs(),
            )
            assertEquals(
                "the window never shrinks",
                windowEnd + 60_000L,
                shrunk!!.listeningWindowEndMs,
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `engine expiry uses its injected clock, not created-at stamps`() = runTest {
        // Explicit no-gap: this test isolates expiry against the injected clock. The
        // production gap (the harness default) would hold the second briefing (D-3),
        // which has its own coverage elsewhere.
        val harness = P13EngineHarness(gapMs = 0L)
        val headNow = harness.now
        val phoneAheadMs = headNow + 10 * 60_000L

        // Production injects one phone-aligned clock (clockSync.phoneNowMs) into the
        // engine, the briefing clock option and both monitors, so a real clock split cannot
        // occur. This pins only the engine invariant: expiresAtMs is compared against the
        // injected engine clock alone, never derived from createdAtMs. Briefing-shaped stamps
        // whose window lies ahead of that clock are therefore not expired at submit.
        val briefing = Initiative(
            id = "briefing-$phoneAheadMs",
            kind = InitiativeKind.BRIEFING,
            text = "Here is your briefing.",
            createdAtMs = phoneAheadMs,
            expiresAtMs = phoneAheadMs + 120_000L,
            dedupeKey = "briefing-$phoneAheadMs",
        )
        assertTrue("expiry ahead of the engine clock must not drop", harness.engine.submit(briefing))
        harness.pump()
        assertEquals(1, harness.deliverer.delivered.size)

        // The same two-minute window measured on the injected engine clock expires on tick.
        val stale = Initiative(
            id = "briefing-stale",
            kind = InitiativeKind.BRIEFING,
            text = "Here is your briefing.",
            createdAtMs = headNow,
            expiresAtMs = headNow + 120_000L,
            dedupeKey = "briefing-stale",
        )
        harness.holds = InitiativeHoldInputs(voiceSessionActive = true)
        assertTrue(harness.engine.submit(stale))
        harness.now += 121_000L
        harness.engine.tick()
        assertTrue(
            "expired by the engine clock on tick: ${harness.engine.diagnostics.snapshot()}",
            harness.engine.diagnostics.snapshot().any {
                it is InitiativeDecision.Dropped &&
                    it.id == "briefing-stale" && it.reason == DropReason.EXPIRED
            },
        )
        assertEquals(
            "the stale briefing was never delivered",
            listOf(briefing.id),
            harness.deliverer.deliveredIds(),
        )

        // Behind direction: an expiry already behind the engine clock is dropped, never
        // delivered, even though its createdAtMs is plausible.
        val behind = Initiative(
            id = "briefing-behind",
            kind = InitiativeKind.BRIEFING,
            text = "Here is your briefing.",
            createdAtMs = headNow - 600_000L,
            expiresAtMs = headNow - 1L,
            dedupeKey = "briefing-behind",
        )
        harness.engine.submit(behind)
        harness.pump()
        assertEquals(
            "an expiry behind the engine clock is dropped",
            listOf(briefing.id),
            harness.deliverer.deliveredIds(),
        )
    }
}
