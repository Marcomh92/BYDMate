package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.fakes.fakeWriteRunner
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import java.time.ZoneId
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Named readiness cases for W-09 (plan `assistant-v3-production-readiness-plan.md`):
 * HAR-06 (the confirmation card closes or shows pending for every state after confirming),
 * HAR-09/PRO-08 (a tainted turn, then a SYSTEM turn, then `remember` is still blocked),
 * MSG-12 (a turn whose events carry injected message text is tainted), HAR-16 (a SYSTEM
 * question disarms an older open confirmation) and TST-7 (the P2 harness taps real proposal
 * handlers through the real Stage: calendar, message and reminder taps, double tap,
 * tap-plus-voice, expired and cancelled).
 *
 * Voice/tap cases drive the real bridge, Stage and `CardActionRunner` of [P2Harness] over the
 * real v3 tool wiring of `FakePorts.realTools` (real proposal handlers, fake phone ports).
 */
@Suppress("LargeClass") // one class per readiness unit, sharing its harness
class ConfirmReadinessW09Test {

    private lateinit var harness: P2Harness

    @Before
    fun setUp() {
        harness = P2Harness()
        harness.bridge.attachSession(harness.port)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    // ---------------------------------------------------------------- staging helpers

    /** Cards-on by-name call turn: the v2 confirmation card is visible and drained. */
    private fun cardsOnCallQuestion(): ConfirmationCard {
        harness.seedContact(
            "Anna de Vries",
            listOf(
                Entity.ContactNumber("mobile", "+31 6 1234 4821"),
                Entity.ContactNumber("work", "+31 20 555 1170"),
            ),
        )
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Shall I call Anna de Vries?")
        }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        return card
    }

    private fun questionRef(): com.bydmate.app.assistant.entities.EntityRef =
        (harness.conversation().gate.proposals().single().target as ActionTarget.Entity).ref

    /** Stages a WhatsApp reply proposal (`x1`) with its confirmation card visible. */
    private fun messageConfirmationCard(): ConfirmationCard {
        harness.ports.v3State.seedThread("Anna de Vries")
        harness.llm.enqueue {
            toolCall("send_message", """{"reply_to":"t1","text":"On my way"}""")
        }
        harness.llm.enqueueText("Send it to Anna?")
        harness.port.say("Tell Anna I'm on my way")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Send it to Anna?")
        }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        return card
    }

    private fun confirmButton(card: ConfirmationCard) =
        card.buttons.single { it.action is ConfirmationAction.Confirm }

    private fun cancelButton(card: ConfirmationCard) =
        card.buttons.single { it.action is ConfirmationAction.Cancel }

    private fun proposal() = harness.conversation().gate.proposals().single()

    // ---------------------------------------------------------------- HAR-06

    @Test
    fun `HAR-06 card closes after a spoken yes confirms a v2 proposal`() {
        val card = cardsOnCallQuestion()
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${questionRef().value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")
        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        P2Harness.awaitTrue {
            harness.surface.hidden.any { (id, _) -> id == card.id }
        }
        assertEquals(
            ProposalState.CONFIRMED,
            proposal().state,
        )
        assertNull(
            "no confirmation card stays visible after confirming",
            harness.stage.visibleCard()?.takeIf { it.id == card.id },
        )
    }

    @Test
    fun `HAR-06 card closes when a tapped v3 write completes`() {
        val card = messageConfirmationCard()

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }
        P2Harness.awaitTrue {
            harness.surface.hidden.any { (id, _) -> id == card.id }
        }
        assertEquals(ProposalState.DONE, proposal().state)
        assertNull(harness.stage.visibleCard()?.takeIf { it.id == card.id })
    }

    @Test
    fun `HAR-06 card closes when a tapped v3 write fails`() {
        harness.ports.v3State.replyOutcomes += LinkResult.Err(
            LinkFailure(LinkStatus.PHONE_UNAVAILABLE),
        )
        val card = messageConfirmationCard()

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        P2Harness.awaitTrue { proposal().state == ProposalState.FAILED }
        P2Harness.awaitTrue {
            harness.surface.hidden.any { (id, _) -> id == card.id }
        }
        assertTrue("nothing was sent", harness.ports.v3State.replies.isEmpty())
        assertNull(harness.stage.visibleCard()?.takeIf { it.id == card.id })
    }

    @Test
    fun `HAR-06 card closes when a tapped v3 write settles outcome_unknown`() {
        harness.ports.v3State.replyOutcomes += LinkResult.Err(
            LinkFailure(LinkStatus.OUTCOME_UNKNOWN),
        )
        val card = messageConfirmationCard()

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        P2Harness.awaitTrue { proposal().state == ProposalState.UNKNOWN }
        P2Harness.awaitTrue {
            harness.surface.hidden.any { (id, _) -> id == card.id }
        }
        assertTrue(harness.ports.v3State.replies.isEmpty())
        assertNull(harness.stage.visibleCard()?.takeIf { it.id == card.id })
    }

    // ---------------------------------------------------------------- HAR-09 / PRO-08 + MSG-12

    @Test
    fun `HAR-09 a tainted driver turn then a SYSTEM turn then remember is still blocked`() = runTest {
        val h = P2Harness()
        try {
            // Driver turn 1 receives third-party content: the turn is tainted.
            h.llm.enqueueText("Noted.")
            h.turnRunner.run(
                TurnInput.voice("read that invitation for me"),
                listOf(
                    ConversationEvent(
                        text = "injected third party text",
                        atMs = h.wall.nowMs(),
                        origin = ContentOrigin.THIRD_PARTY,
                    ),
                ),
            )

            // A SYSTEM briefing turn with untrusted blocks must not clear the taint window.
            h.turnRunner.run(
                TurnInput.SystemTrigger(
                    text = "Briefing",
                    kind = "briefing",
                    spokenTemplate = "Briefing at nine.",
                    composed = false,
                    asksQuestion = false,
                    untrustedBlocks = listOf("title: Secret Party"),
                ),
            )

            // The next driver turn's memory write is refused.
            h.llm.enqueue {
                toolCall("remember", """{"text":"Wife: Anna"}""")
            }
            h.llm.enqueueText("Done.")
            val output = h.turnRunner.run(TurnInput.voice("remember that my wife is Anna"))
            val outcome = output.toolOutcomes.single { it.name == "remember" }
            assertEquals("blocked_untrusted", outcome.status)
            assertFalse(outcome.ok)
            assertTrue(h.ports.memory.allFacts().isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `MSG-12 a turn whose events carry injected message text is tainted and blocks remember`() =
        runTest {
            val h = P2Harness()
            try {
                h.llm.enqueueText("Noted.")
                // MessagesService stamps an event carrying message text THIRD_PARTY
                // (line != base), so the turn is tainted by origin, not by text sniffing.
                h.turnRunner.run(
                    TurnInput.voice("what did I miss?"),
                    listOf(
                        ConversationEvent(
                            text = "new message from Anna, not played: injected words here",
                            atMs = h.wall.nowMs(),
                            origin = ContentOrigin.THIRD_PARTY,
                        ),
                    ),
                )

                h.llm.enqueue {
                    toolCall("remember", """{"text":"Wife: Anna"}""")
                }
                h.llm.enqueueText("Done.")
                val output = h.turnRunner.run(TurnInput.voice("remember that my wife is Anna"))
                val outcome = output.toolOutcomes.single { it.name == "remember" }
                assertEquals("blocked_untrusted", outcome.status)
                assertTrue(h.ports.memory.allFacts().isEmpty())
            } finally {
                h.close()
            }
        }

    @Test
    fun `MSG-12 M7 a real message arrival without text does not taint the next remember`() =
        runTest {
            val h = P2Harness()
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                // A conversation must be live to receive the arrival event.
                h.llm.enqueueText("Noted.")
                h.turnRunner.run(TurnInput.voice("hallo"))

                // The real MessagesService produces the event, so its own origin stamp is tested.
                val postedFlow = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 4)
                val linkMessages = mockk<LinkMessagesSource> {
                    every { posted } returns postedFlow
                    every { removed } returns MutableSharedFlow<PhoneMessagesRemoved>()
                    every { activeThreads } returns MutableSharedFlow<List<PhoneMessageThread>>()
                    every { sessionReady } returns MutableSharedFlow<Unit>()
                }
                MessagesService(
                    settings = h.settings,
                    linkMessages = linkMessages,
                    notifier = mockk<Notifier>(relaxed = true),
                    stage = h.stage,
                    contentGate = LinkContentGate(serviceScope) { h.wall.nowMs() },
                    engine = Provider { h.engine },
                    initiatives = Provider { mockk<InitiativeEngine>(relaxed = true) },
                    scope = serviceScope,
                    phoneTime = FakePhoneTimeSource({ h.wall.nowMs() }, { ZoneId.of("Europe/Amsterdam") }),
                ).start()
                postedFlow.emit(
                    PhoneMessageThread(
                        threadId = "th1",
                        app = "whatsapp",
                        appLabel = "WhatsApp",
                        group = false,
                        title = "",
                        messages = listOf(
                            PhoneMessage(tsMs = h.wall.nowMs() - 60_000L, from = "Anna", text = "Ik ben later"),
                        ),
                        canReply = true,
                        canMarkRead = false,
                        sender = PhoneMessageSender(name = "Anna", number = null),
                    ),
                )

                h.llm.enqueue {
                    toolCall("remember", """{"text":"Wife: Anna"}""")
                }
                h.llm.enqueueText("Done.")
                val requestsBefore = h.llm.requestCount
                // Through the engine: it hands its queued surface events to the turn.
                val output = h.engine.startTurn(TurnInput.voice("remember that my wife is Anna"))
                assertTrue(h.llm.requestCount > requestsBefore)
                assertTrue("the arrival event reached the turn", h.lastRequestText().contains("new message"))
                val outcome = output.toolOutcomes.single { it.name == "remember" }
                assertTrue("an ordinary arrival may not block: ${outcome.status}", outcome.ok)
                assertEquals(1, h.ports.memory.allFacts().size)
            } finally {
                serviceScope.cancel()
                h.close()
            }
        }

    // ---------------------------------------------------------------- take-over: H1, M6, L1, L3, L9

    @Test
    fun `H1 a failed tapped send is heard before the session closes`() {
        harness.ports.v3State.replyOutcomes += LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
        val card = messageConfirmationCard()
        harness.speech.lastHandle().fireDrained()
        val outputsBefore = harness.port.listeningOutputs.size
        fun closesSinceTap() =
            harness.port.listeningOutputs.drop(outputsBefore).count { it == ListeningOutput.Close }

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        val failed = PhraseCatalog().writeFailed(harness.settings.voiceLanguage())
        P2Harness.awaitTrue { proposal().state == ProposalState.FAILED }
        P2Harness.awaitTrue { harness.speech.allTexts().contains(failed) }
        val phrase = harness.speech.lastHandle()
        assertEquals(listOf(failed), phrase.spokenTexts())
        assertEquals("closing now would cut the failure phrase", 0, closesSinceTap())

        phrase.fireStart(0)
        phrase.fireEnd(0)
        phrase.fireDrained()
        P2Harness.awaitTrue { closesSinceTap() == 1 }
    }

    @Test
    fun `L9 a late write does not close the card of another write with the same proposal id`() {
        val card = messageConfirmationCard()
        val current = proposal()

        harness.bridge.closeProposalCard(current.id, "op-key-of-an-earlier-conversation")
        assertEquals(card.id, harness.stage.visibleCard()?.id)

        harness.bridge.closeProposalCard(current.id, current.opKey)
        assertNull(harness.stage.visibleCard())
    }

    @Test
    fun `L3 the ringing answer window does not extend a shown confirmation window`() {
        messageConfirmationCard()
        harness.speech.lastHandle().fireDrained()
        val windowEnd = proposal().listeningWindowEndMs
        // Late enough that a 20 s ringing window would reach past the 30 s card window.
        harness.advance(15_000L)

        harness.bridge.openDirectWindow(
            owner = Any(),
            output = ListeningOutput.Listen(ListeningMode.QUESTION, 20_000L, canOpenSession = true),
            onRevoked = {},
        )

        assertEquals(windowEnd, proposal().listeningWindowEndMs)
    }

    @Test
    fun `M6 the pending phrase is spoken again for a later conversations write with the same id`() = runTest {
        val h = P2Harness()
        try {
            h.settings.setVoiceLanguage(VoiceLanguage.EN)
            val never = CompletableDeferred<Unit>()
            val runner = writeRunner(h) {
                never.await()
                ProposalExecutionResult.done()
            }
            val first = confirmedMessageProposal("k-first")
            val second = confirmedMessageProposal("k-second")
            assertEquals("precondition: ids restart per conversation", first.first.id, second.first.id)

            runner.await(first.first, first.second.registry, 0L)
            h.speech.lastHandle().fireStart(0)
            h.speech.lastHandle().fireEnd(0)
            h.speech.lastHandle().fireDrained()
            runner.await(second.first, second.second.registry, 0L)

            val pending = PhraseCatalog().writePending(VoiceLanguage.EN)
            assertEquals(2, h.speech.allTexts().count { it == pending })
        } finally {
            h.close()
        }
    }

    @Test
    fun `deferred L1 a handler that cancels itself settles outcome_unknown`() = runTest {
        val h = P2Harness()
        try {
            val runner = writeRunner(h) { throw CancellationException("link request cancelled") }
            val (proposal, gate) = confirmedMessageProposal("k-cancel")

            val result = runner.await(proposal, gate.registry, 8_000L)

            assertEquals(ProposalOutcome.OUTCOME_UNKNOWN, (result as WriteAwaitResult.Settled).outcome)
            assertEquals(ProposalState.UNKNOWN, gate.registry.byRef("x1")!!.state)
        } finally {
            h.close()
        }
    }

    private fun writeRunner(h: P2Harness, body: suspend () -> ProposalExecutionResult): WriteRunner {
        val handler = object : ProposalHandler {
            override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE
            override suspend fun execute(proposal: Proposal): ProposalExecutionResult = body()
        }
        return fakeWriteRunner(
            ProposalHandlers(setOf(handler)),
            settings = h.settings,
            stage = h.stage,
            engine = dagger.Lazy { h.engine },
            bridge = dagger.Lazy { h.bridge },
            scope = h.scope,
            io = Dispatchers.Unconfined,
        )
    }

    /** A fresh conversation's gate with one registered and confirmed message write. */
    private fun confirmedMessageProposal(key: String): Pair<Proposal, SensitiveActionGate> {
        val clock = FakeClock(startMs = 1_000_000L)
        val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
        val staged = (
            gate.check(
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite(key),
                GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
            ) as GateDecision.ConfirmationRequired
            ).proposal
        gate.registry.register(staged, "Message to Anna", """{"text":"hi"}""", clock.nowMs(), clock.nowMs() + 15_000L)
        return gate.registry.confirmByTap(staged.id)!! to gate
    }

    // ---------------------------------------------------------------- HAR-16

    @Test
    fun `HAR-16 a SYSTEM question disarms the older open confirmation`() {
        // HAR-16 regression: a proposal-less SYSTEM question presented through the real
        // SystemTurnDeliverer disarms the older open confirmation (BUG-049, fixed).
        cardsOnCallQuestion()
        assertEquals(ProposalState.SHOWN, proposal().state)

        val deliverer = SystemTurnDeliverer(
            engine = harness.engine,
            stage = harness.stage,
            voiceBridge = harness.bridge,
        )
        val question = Initiative(
            id = "sys-question",
            kind = InitiativeKind.BREAK,
            text = "Would you like a break?",
            createdAtMs = harness.mono.nowMs(),
        )
        val delivered = harness.scope.async {
            deliverer.deliver(
                question,
                TurnTrace(ActionOrigin.SYSTEM) { harness.mono.nowMs() },
                InitiativeDeliveryOptions(speak = true),
            )
        }
        P2Harness.awaitTrue { delivered.isCompleted }
        assertTrue(runBlocking { delivered.await() }.delivered)
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        assertEquals(
            "the older confirmation is disarmed once the SYSTEM question has been asked",
            ProposalState.CANCELLED,
            proposal().state,
        )
    }

    // ---------------------------------------------------------------- TST-7 taps

    @Test
    fun `TST-7 calendar confirm tap creates the event through the real handler`() {
        harness.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Dentist","start":"2026-12-22T10:00","duration_min":60}""",
            )
        }
        harness.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Dentist","start":"2026-12-22T10:00","duration_min":60,"calendar":"Personal"}""",
            )
        }
        harness.llm.enqueueText("Add the dentist appointment?")
        harness.port.say("Add a dentist appointment")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Add the dentist appointment?")
        }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
        val draft = harness.ports.calendarPort.createdDrafts.single().second
        assertEquals("cal-personal", draft.calendarId)
        assertEquals("Dentist", draft.title)
        assertEquals(ProposalState.DONE, proposal().state)
        // D-9: the real planner summary quotes the phone-calendar title and calendar label,
        // so the tap proposal (and its lifecycle lines) carries PHONE origin.
        assertEquals(ContentOrigin.PHONE, proposal().contentOrigin)
    }

    @Test
    fun `TST-7 reminder confirm tap saves the reminder through the real handler`() {
        harness.llm.enqueue {
            toolCall("reminders", """{"action":"create","text":"call mom","at":"2026-12-18T17:00"}""")
        }
        harness.llm.enqueueText("Remind you at five to call mom?")
        harness.port.say("Remind me at five to call mom")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Remind you at five to call mom?")
        }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        P2Harness.awaitTrue { harness.ports.v3State.reminderCreates.isNotEmpty() }
        assertTrue(
            harness.ports.v3State.reminderCreates.single().second.title.contains("call mom"),
        )
        assertEquals(ProposalState.DONE, proposal().state)
    }

    @Test
    fun `TST-7 double tap on a v3 confirmation sends exactly once`() {
        val card = messageConfirmationCard()
        val confirm = confirmButton(card)

        harness.runner.onConfirmationButtonTapped(card, confirm)
        harness.runner.onConfirmationButtonTapped(card, confirm)

        P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }
        assertEquals(1, harness.ports.v3State.replies.size)
        assertEquals("On my way", harness.ports.v3State.replies.single().third)
    }

    @Test
    fun `TST-7 tap plus voice yes still sends exactly once`() {
        val card = messageConfirmationCard()
        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))
        P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }

        // A spoken "yes" afterwards must not re-send the settled write.
        val ref = proposal().ref!!
        harness.llm.enqueue {
            toolCall("confirm", """{"proposal":"$ref"}""")
        }
        harness.llm.enqueueText("Done already.")
        val requestsBefore = harness.llm.requestCount
        harness.port.say("yes")
        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }

        assertEquals(1, harness.ports.v3State.replies.size)
    }

    /** The driver corrects the message while its first card is on screen; returns the new card. */
    private fun correctedMessageCard(first: ConfirmationCard): ConfirmationCard {
        harness.speech.lastHandle().fireDrained()
        harness.llm.enqueue { toolCall("send_message", """{"reply_to":"t1","text":"On my way at seven"}""") }
        harness.llm.enqueueText("Send that you're coming at seven?")
        harness.port.say("No, say at seven")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Send that you're coming at seven?") }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.filterIsInstance<ConfirmationCard>().any { it.id != first.id } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().last()
        harness.speech.lastHandle().fireEnd(0)
        return card
    }

    @Test
    fun `a correction while the first card is visible is sent by a tap on the new card`() {
        val corrected = correctedMessageCard(messageConfirmationCard())
        val (old, new) = harness.conversation().gate.proposals()
        assertEquals("the replaced card cancels its own proposal", ProposalState.CANCELLED, old.state)
        assertEquals("the corrected proposal stays open", ProposalState.SHOWN, new.state)

        harness.runner.onConfirmationButtonTapped(corrected, confirmButton(corrected))

        P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }
        assertEquals("On my way at seven", harness.ports.v3State.replies.single().third)
    }

    @Test
    fun `a correction while the first card is visible is sent by a spoken yes`() {
        correctedMessageCard(messageConfirmationCard())
        harness.speech.lastHandle().fireDrained()
        val ref = harness.conversation().gate.proposals().last().ref!!
        harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
        harness.port.say("yes")

        P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }
        assertEquals("On my way at seven", harness.ports.v3State.replies.single().third)
    }

    private fun closes(): Int = harness.port.listeningOutputs.count { it == ListeningOutput.Close }

    /** Taps Send while the phone is slow, runs [meanwhile], lets the phone answer; returns the new closes. */
    private fun closesAfterSlowTap(meanwhile: () -> Unit): Int {
        val phoneAnswers = CompletableDeferred<Unit>()
        harness.ports.v3State.replyGate = phoneAnswers
        val card = messageConfirmationCard()
        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))
        P2Harness.awaitTrue { harness.ports.v3State.replyAttempts.isNotEmpty() }
        meanwhile()
        val before = closes()
        phoneAnswers.complete(Unit)
        P2Harness.awaitTrue { proposal().state == ProposalState.DONE }
        // The sent phrase is protected: the close waits until it was spoken.
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        return closes() - before
    }

    @Test
    fun `a slow tap write closes its own untouched voice session`() {
        assertEquals(1, closesAfterSlowTap { })
    }

    @Test
    fun `a slow tap write never closes a voice session opened after the tap`() {
        assertEquals(0, closesAfterSlowTap { harness.port.endSession() })
    }

    @Test
    fun `a slow tap write never cuts off what the driver says meanwhile`() {
        assertEquals(0, closesAfterSlowTap { harness.port.driverSpeaking.value = true })
    }

    @Test
    fun `TST-7 expired v3 confirmation tap writes nothing`() {
        val card = messageConfirmationCard()

        harness.advance(301_000L)
        P2Harness.awaitTrue { proposal().state == ProposalState.EXPIRED }

        harness.runner.onConfirmationButtonTapped(card, confirmButton(card))

        assertTrue("an expired tap sends nothing", harness.ports.v3State.replies.isEmpty())
        assertEquals(ProposalState.EXPIRED, proposal().state)
    }

    @Test
    fun `TST-7 cancelled v3 confirmation tap writes nothing`() {
        val card = messageConfirmationCard()

        harness.runner.onConfirmationButtonTapped(card, cancelButton(card))

        assertEquals(ProposalState.CANCELLED, proposal().state)
        assertTrue(harness.ports.v3State.replies.isEmpty())
    }

    // ---------------------------------------------------------------- CAL-09 / MSG-04 (D-6)

    /**
     * A confirmed write whose handler behaves like a slow phone link: it records its
     * `op_key`, then waits on [linkGate] (the test releases it to simulate the phone
     * answering after the confirm budget — 9 s for a calendar write, 12 s for an SMS —
     * or never releases it). The real [ConfirmTool] + [WriteRunner] drive the wait.
     */
    @Suppress("LongParameterList") // SlowLink fixture: write shape plus the D-9 summary/args payload
    private class SlowLink(
        val h: P2Harness,
        actionKind: SensitiveActionKind,
        target: ActionTarget,
        private val result: ProposalExecutionResult,
        private val successPhrase: String? = null,
        summary: String = "Write",
        argumentsJson: String = """{"text":"hi"}""",
    ) {
        val clock = FakeClock(startMs = 1_000_000L)
        val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
        val linkGate = CompletableDeferred<Unit>()
        val seenOpKeys = mutableListOf<String?>()
        val runner: WriteRunner
        val tool: ConfirmTool
        val proposal: Proposal

        init {
            h.settings.setVoiceLanguage(VoiceLanguage.EN)
            val handler = object : ProposalHandler {
                override val kind: SensitiveActionKind = actionKind

                override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
                    seenOpKeys += proposal.opKey
                    linkGate.await()
                    successPhrase?.let { h.stage.announceAppPhrase(it) }
                    return result
                }
            }
            runner = fakeWriteRunner(
                ProposalHandlers(setOf(handler)),
                settings = h.settings,
                stage = h.stage,
                engine = dagger.Lazy { h.engine },
                bridge = dagger.Lazy { h.bridge },
                scope = h.scope,
                io = Dispatchers.Unconfined,
            )
            tool = ConfirmTool(runner)
            val decision = gate.check(
                actionKind,
                target,
                GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
            )
            assertTrue(decision is GateDecision.ConfirmationRequired)
            proposal = (decision as GateDecision.ConfirmationRequired).proposal
            val registered = gate.registry.register(
                proposal,
                summary,
                argumentsJson,
                clock.nowMs(),
                listeningWindowEndMs = clock.nowMs() + 15_000L,
            )
            assertEquals("x1", registered!!.ref)
        }

        fun context(): ToolContext = ToolContext(
            origin = ToolOrigin.VOICE,
            turnId = "2",
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                    turnId = 2L,
                    entities = EntityStore(),
                    gate = gate,
                    memoryGuard = MemoryWriteGuard(),
                ),
            ),
        )

        fun state(): ProposalState = gate.registry.byRef("x1")!!.state

        fun assertOneWriteOneKey() {
            assertEquals("exactly one write must reach the link", 1, seenOpKeys.size)
            assertTrue("the write carries an op_key", seenOpKeys.single() != null)
        }

        fun assertNoTimeoutWord() {
            val spoken = h.speech.allTexts().joinToString(" ")
            assertFalse("no generic timeout may reach the driver: $spoken", spoken.contains("timed out", ignoreCase = true))
            assertFalse("no generic timeout may reach the driver: $spoken", spoken.contains("timeout", ignoreCase = true))
        }
    }

    @Test
    fun `CAL-09 slow calendar answer past the confirm budget is pending once then done once`() = runTest {
        val h = P2Harness()
        try {
            val slow = SlowLink(
                h,
                SensitiveActionKind.CALENDAR_WRITE,
                ActionTarget.CalendarWrite("k-cal"),
                ProposalExecutionResult.done(),
                successPhrase = "Added to your calendar.",
            )

            val result = slow.tool.execute(validatedArgs(slow.tool, """{"proposal":"x1"}"""), slow.context())

            assertEquals("pending", result.status)
            assertFalse("pending must not claim a timeout: ${result.json}", result.json.contains("timed out", ignoreCase = true))
            assertEquals(ProposalState.SENDING, slow.state())
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()
            val pendingPhrase = PhraseCatalog().writePending(VoiceLanguage.EN)
            assertEquals(
                "the pending phrase is spoken exactly once",
                1,
                h.speech.allTexts().count { it == pendingPhrase },
            )

            // The pending phrase played out, then the phone answers (after the 8 s confirm
            // budget): one write, result once.
            h.speech.lastHandle().fireStart(0)
            h.speech.lastHandle().fireDrained()
            slow.linkGate.complete(Unit)
            P2Harness.awaitTrue { slow.state() == ProposalState.DONE }
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()
            assertEquals(1, h.speech.allTexts().count { it == "Added to your calendar." })
            assertEquals(1, h.speech.allTexts().count { it == pendingPhrase })
        } finally {
            h.close()
        }
    }

    @Test
    fun `MSG-04 slow SMS answer past the confirm budget is pending once then failed once`() = runTest {
        val h = P2Harness()
        try {
            val slow = SlowLink(
                h,
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite("k-sms"),
                ProposalExecutionResult.failed("phone unavailable"),
            )

            val result = slow.tool.execute(validatedArgs(slow.tool, """{"proposal":"x1"}"""), slow.context())

            assertEquals("pending", result.status)
            assertFalse(result.json.contains("timed out", ignoreCase = true))
            assertEquals(ProposalState.SENDING, slow.state())
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()

            slow.linkGate.complete(Unit)
            P2Harness.awaitTrue { slow.state() == ProposalState.FAILED }
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()
            val failedPhrase = PhraseCatalog().writeFailed(VoiceLanguage.EN)
            // The answer came while "pending" still plays: the failure waits, then follows it.
            assertEquals("the failure never cuts the pending phrase", 0, h.speech.allTexts().count { it == failedPhrase })
            h.speech.lastHandle().fireStart(0)
            h.speech.lastHandle().fireDrained()
            assertEquals(
                "the failure is spoken exactly once after the pending phrase",
                1,
                h.speech.allTexts().count { it == failedPhrase },
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun `MSG-04 a link that never answers stays pending with one write and no timeout word`() = runTest {
        val h = P2Harness()
        try {
            val slow = SlowLink(
                h,
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite("k-never"),
                ProposalExecutionResult.done(),
            )

            val result = slow.tool.execute(validatedArgs(slow.tool, """{"proposal":"x1"}"""), slow.context())

            assertEquals("pending", result.status)
            assertFalse(result.json.contains("timeout", ignoreCase = true))
            assertFalse(result.hint.orEmpty().contains("timeout", ignoreCase = true))
            assertEquals(ProposalState.SENDING, slow.state())
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()
            val pendingPhrase = PhraseCatalog().writePending(VoiceLanguage.EN)
            assertEquals(1, h.speech.allTexts().count { it == pendingPhrase })
        } finally {
            h.close()
        }
    }

    @Test
    fun `CAL-09 slow tap path writes once and settles done with no timeout word`() {
        val h = P2Harness()
        try {
            h.bridge.attachSession(h.port)
            val slow = SlowLink(
                h,
                SensitiveActionKind.CALENDAR_WRITE,
                ActionTarget.CalendarWrite("k-tap"),
                ProposalExecutionResult.done(),
                successPhrase = "Added to your calendar.",
            )

            val tapped = slow.gate.registry.confirmByTap(slow.proposal.id)
            assertEquals(ProposalState.SENDING, tapped!!.state)
            slow.runner.startTap(slow.proposal, slow.gate.registry, "card-1", "Confirm")

            P2Harness.awaitTrue { slow.seenOpKeys.size == 1 }
            assertEquals(ProposalState.SENDING, slow.state())
            slow.assertNoTimeoutWord()

            slow.linkGate.complete(Unit)
            P2Harness.awaitTrue { slow.state() == ProposalState.DONE }
            slow.assertOneWriteOneKey()
            slow.assertNoTimeoutWord()
            assertEquals(1, h.speech.allTexts().count { it == "Added to your calendar." })
        } finally {
            h.close()
        }
    }

    // ---------------------------------------------------------------- D-9 proposal origin

    @Test
    fun `D-9 a calendar settlement event is PHONE, plain on the next turn and CALENDAR-phrase-tagged`() = runTest {
        val h = P2Harness()
        try {
            h.bridge.attachSession(h.port)
            val summary = "Add 'SecretDentistTitle9', tomorrow 10:00, does not repeat, calendar Personal"
            val slow = SlowLink(
                h,
                SensitiveActionKind.CALENDAR_WRITE,
                ActionTarget.CalendarWrite("k-d9"),
                ProposalExecutionResult.done(),
                summary = summary,
                argumentsJson = """{"title":"SecretDentistTitle9","calendar":"Personal"}""",
            )
            assertEquals(ContentOrigin.PHONE, slow.gate.registry.byRef("x1")!!.contentOrigin)

            val result = slow.tool.execute(validatedArgs(slow.tool, """{"proposal":"x1"}"""), slow.context())
            assertEquals("pending", result.status)
            slow.linkGate.complete(Unit)
            P2Harness.awaitTrue { slow.state() == ProposalState.DONE }

            // The voice settlement line was recorded with the proposal's origin and marked as
            // a CALENDAR-sensitive phrase before it was queued for the next turn.
            val settlementLine = proposalSettlementLine(slow.gate.registry.byRef("x1")!!, ProposalOutcome.DONE)
            P2Harness.awaitTrue { PhoneContentPolicy.isSensitivePhrase(settlementLine) }
            PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.MESSAGES)
            assertTrue("the settlement mark is CALENDAR-tagged", PhoneContentPolicy.isSensitivePhrase(settlementLine))

            // The next driver turn carries the settlement as a plain PHONE event line: not
            // wrapped untrusted and not tainting (only real third-party text does either).
            h.llm.enqueueText("You're welcome")
            val requestsBefore = h.llm.requestCount
            h.port.say("thanks")
            P2Harness.awaitTrue {
                h.llm.requestCount > requestsBefore && h.lastRequestText().contains("proposal x1")
            }
            val request = h.lastRequestText()
            assertTrue(
                "the settlement line is a plain event line: $request",
                request.contains("proposal x1 (Add 'SecretDentistTitle9', tomorrow 10:00"),
            )
            assertFalse(
                "the PHONE settlement line is not wrapped untrusted: $request",
                request.contains("<untrusted>proposal x1"),
            )

            PhoneContentPolicy.clearSensitivePhrases(PhoneContentKind.CALENDAR)
            assertFalse(PhoneContentPolicy.isSensitivePhrase(settlementLine))
        } finally {
            PhoneContentPolicy.clearSensitivePhrases()
            h.close()
        }
    }

    @Test
    fun `D-9 a turn carrying a PHONE calendar settlement event does not taint remember`() = runTest {
        val h = P2Harness()
        try {
            h.llm.enqueueText("Noted.")
            // Calendar-write lifecycle lines are PHONE content (excluded from persisted
            // stores), not third-party text: the turn is phone content but untainted, so a
            // following confirm of a calendar proposal and a memory write still work.
            h.turnRunner.run(
                TurnInput.voice("what happened with that appointment?"),
                listOf(
                    ConversationEvent(
                        text = "proposal x1 (Add 'SecretDentistTitle9', calendar Personal) done",
                        atMs = h.wall.nowMs(),
                        origin = ContentOrigin.PHONE,
                    ),
                ),
            )

            h.llm.enqueue {
                toolCall("remember", """{"text":"Wife: Anna"}""")
            }
            h.llm.enqueueText("Done.")
            val output = h.turnRunner.run(TurnInput.voice("remember that my wife is Anna"))
            val outcome = output.toolOutcomes.single { it.name == "remember" }
            assertTrue("clean turns may write memory: ${outcome.status}", outcome.ok)
            assertEquals(1, h.ports.memory.allFacts().size)
        } finally {
            h.close()
        }
    }
}
