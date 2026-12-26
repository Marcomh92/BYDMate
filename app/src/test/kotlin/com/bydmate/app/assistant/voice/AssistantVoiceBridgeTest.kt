package com.bydmate.app.assistant.voice

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.VisibleCard
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.SurfaceEvent
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.testkit.FakeVoiceSessionPort
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.ScriptedResponse
import com.bydmate.app.voice.SpeakerSeat
import com.bydmate.app.assistant.llm.LlmMessage
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P2-U4: [AssistantVoiceBridge] against a fake [VoiceSessionPort] (Section 4.10/4.11,
 * scenarios S17-S21/S25/S29 where applicable).
 *
 * Adversary angles: a stray "yes" confirming a call outside the listening window, a yes bound
 * to the wrong turn, a barge-in leaving the cancelled turn to answer anyway, a tap that does
 * not stop the current speech, and a surface observer deadlocking against the store lock.
 */
@Suppress("LargeClass") // one bridge mapping scenario per input over the shared P2Harness
class AssistantVoiceBridgeTest {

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

    private fun sayAndAwaitReply(text: String, reply: String) {
        harness.llm.enqueueText(reply)
        harness.port.say(text)
        P2Harness.awaitTrue { harness.speech.allTexts().contains(reply) }
    }

    @Test
    fun `the model and its commands know which seat the phrase came from`() {
        harness.port.speaker = SpeakerSeat.PASSENGER
        harness.llm.enqueue { toolCall("vehicle_control", """{"command":"window_own_close"}""") }
        harness.llm.enqueueText("Your window is closing.")
        harness.port.say("Close my window.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Your window is closing.") }

        val messages = harness.llm.lastRequest().messages
        val turn = messages.filterIsInstance<LlmMessage.User>().last().content
        assertTrue(turn, turn.contains(" speaker=\"passenger\""))
        val result = messages.filterIsInstance<LlmMessage.Tool>().last().content
        assertTrue(result, result.contains("window_passenger_close"))

        harness.port.speaker = null
        harness.llm.enqueueText("Hello.")
        harness.port.say("Hi there.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Hello.") }
        val next = harness.llm.lastRequest().messages.filterIsInstance<LlmMessage.User>().last().content
        assertFalse(next, next.contains("speaker="))
    }

    /**
     * The ref the staged proposal targets: the by-name lookup creates its own entity, so the
     * model's confirmation retry must echo THIS ref (from the tool result), not the seeded one.
     */
    private fun questionRef(): EntityRef =
        (harness.conversation().gate.proposals().single().target as ActionTarget.Entity).ref

    /** Cards-off by-name call turn: proposal staged voice-only, question spoken, window open. */
    private fun cardsOffCallQuestion(): EntityRef {
        harness.settings.setCardsEnabled(false)
        val ref = harness.seedContact(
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
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        return ref
    }

    /** Cards-on by-name call turn: confirmation card shown at the question, drained. */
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

    /** Cards-on question answered by voice "yes": spoken announcement done, dial placed once. */
    private fun voiceConfirmCardsOn() {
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
    }

    @Test
    fun `utterance starts a VOICE turn, lands on the transcript and speaks the reply`() {
        sayAndAwaitReply("How is the battery?", "The battery is fine.")

        assertEquals(listOf("How is the battery?"), harness.transcript.userLines.toList())
        assertTrue(harness.lastRequestText().contains("How is the battery?"))
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
    }

    @Test
    fun `blank utterance is ignored and starts no turn`() {
        harness.port.say("   ")

        // The harness scope is Unconfined: a buggy turn would have started inline on
        // emit, so the counts below are already final — no settling sleep needed.
        assertEquals(0, harness.llm.requestCount)
        assertTrue(harness.speech.handles.isEmpty())
    }

    @Test
    fun `barge-in during thinking cancels the turn and the next turn carries the interrupted event`() {
        val gate = CompletableDeferred<Unit>()
        harness.llm.enqueue(
            ScriptedResponse(textDeltas = listOf("a late answer"), gateBeforeFirstEvent = gate),
        )
        harness.port.say("First question.")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }

        harness.port.bargeIn()

        harness.llm.enqueueText("Second answer.")
        harness.port.say("Second question.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Second answer.") }

        assertFalse(
            "the cancelled turn must never answer",
            harness.speech.allTexts().contains("a late answer"),
        )
        assertTrue(harness.lastRequestText().contains("your reply was interrupted after:"))
    }

    @Test
    fun `tap interrupt stops current speech and the tap turn carries the interrupted event`() {
        sayAndAwaitReply("How is the battery?", "The battery is at 78 percent.")
        harness.speech.lastHandle().fireStart(0)
        val info = InfoCard(
            "k9", "Battery", buttons = listOf(InfoCardButton("Details", "Tell me more about the battery")),
        )
        harness.llm.enqueueText("The battery charges to 80 then holds.")
        val requestsBefore = harness.llm.requestCount
        val stopsBefore = harness.speech.stopCalls

        harness.runner.onInfoButtonTapped(info, info.buttons.single())

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        assertTrue("a tap must stop the speaking reply", harness.speech.stopCalls > stopsBefore)
        assertTrue(harness.lastRequestText().contains("your reply was interrupted after:"))
        assertTrue(harness.lastRequestText().contains("Tell me more about the battery"))
    }

    @Test
    fun `listening after a question is forwarded with the longer card window and after a statement as FOLLOW_UP 8s`() {
        // Statement: plain final reply.
        sayAndAwaitReply("How is the battery?", "The battery is fine.")
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.FOLLOW_UP && it.windowMs == 8_000L
            }
        }

        // Question: the call-name confirmation question (cards on, no card shown yet).
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Shall I call Anna de Vries?")
        }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        // The confirmation card is visible now, so the window is the CARD window.
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.CARD &&
                    it.windowMs == AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true)
            }
        }
    }

    @Test
    fun `driver speaking pauses the visible card countdown`() {
        harness.speech.enabled = false
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        harness.llm.enqueue {
            text("Here is the place.")
            toolCall("show_card", """{"ref":"${ref.value}"}""")
        }
        harness.port.say("Show Albert Heijn.")
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }

        harness.port.driverSpeaking.value = true

        P2Harness.awaitTrue {
            harness.surface.countdowns.any { (_, countdown) -> countdown.paused }
        }
    }

    @Test
    fun `session end closes a visible confirmation with the session-ended event and no confirmation line`() {
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue {
            harness.surface.shownCards.any {
                it is com.bydmate.app.assistant.cards.ConfirmationCard
            }
        }
        val card = harness.surface.shownCards.single()

        harness.port.endSession()

        assertTrue(
            harness.surface.hidden.any {
                (id, reason) -> id == card.id && reason == CardHideReason.SESSION_ENDED
            },
        )
        assertEquals(
            ProposalState.CANCELLED,
            harness.conversation().gate.proposals().single().state,
        )

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        val text = harness.lastRequestText()
        assertTrue(text.contains("closed: voice session ended"))
        assertFalse(
            "session end cancels silently, no confirmation cancelled/expired line",
            text.contains("confirmation for call Anna de Vries cancelled") ||
                text.contains("confirmation for call Anna de Vries expired"),
        )
    }

    @Test
    fun `cards-off voice yes inside the post-question window confirms and dials`() {
        cardsOffCallQuestion()
        val ref = questionRef()
        assertTrue("no confirmation card with cards off", harness.surface.shownCards.isEmpty())
        assertEquals(
            ProposalState.STAGED,
            harness.conversation().gate.proposals().single().state,
        )
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.QUESTION
            }
        }

        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        harness.speech.lastHandle().fireEnd(0)
        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `cards-off voice yes late in the longer window still confirms and dials`() {
        cardsOffCallQuestion()
        val ref = questionRef()
        awaitQuestionWindow(ListeningMode.QUESTION)

        harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, longWait = true) - 1_000)
        sayYes(ref)

        assertEquals(1, harness.dialerRequests.size)
    }

    @Test
    fun `voice yes late in the card window still confirms and dials`() {
        harness.seedContact(
            "Anna de Vries",
            listOf(Entity.ContactNumber("mobile", "+31 6 1234 4821")),
        )
        harness.llm.enqueue { toolCall("call", """{"name":"Anna de Vries"}""") }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Anna de Vries?") }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        awaitQuestionWindow(ListeningMode.CARD)

        // Past the spoken-question window: the card must still be up for this answer.
        harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true) - 1_000)
        assertTrue("the confirmation card is still up", harness.surface.hidden.isEmpty())
        sayYes(questionRef())

        assertEquals(1, harness.dialerRequests.size)
    }

    private fun awaitQuestionWindow(mode: ListeningMode) {
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any { it is ListeningOutput.Listen && it.mode == mode }
        }
    }

    private fun sayYes(ref: EntityRef) {
        harness.llm.enqueue { toolCall("call", """{"ref":"${ref.value}","number":"mobile"}""") }
        harness.port.say("yes, mobile")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Anna de Vries") } }
        harness.speech.lastHandle().fireEnd(0)
    }

    @Test
    fun `cards-off voice yes after the window closed does not confirm and does not dial`() {
        cardsOffCallQuestion()
        val ref = questionRef()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.QUESTION
            }
        }

        harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, longWait = true) + 1)

        assertTrue(
            harness.port.listeningOutputs.any { it is ListeningOutput.Close },
        )

        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("yes call her")

        P2Harness.awaitTrue {
            harness.speech.allTexts().count { it.contains("Shall I call Anna de Vries?") } >= 2
        }
        assertTrue("a stray yes outside the window must never dial", harness.dialerRequests.isEmpty())
        assertTrue(
            harness.conversation().gate.proposals().none { it.state == ProposalState.CONFIRMED },
        )
    }

    @Test
    fun `cards-off voice yes is armed only for the last forwarded turn, not an unrelated turn`() {
        cardsOffCallQuestion()
        val ref = questionRef()

        // Unrelated turn moves lastForwardedTurnId on; the window now belongs to it.
        sayAndAwaitReply("How is the weather?", "It is dry and 18 degrees.")
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("yes please")

        P2Harness.awaitTrue {
            harness.speech.allTexts().count { it.contains("Shall I call Anna de Vries?") } >= 2
        }
        assertTrue("a yes bound to the wrong turn must never dial", harness.dialerRequests.isEmpty())
        assertTrue(
            harness.conversation().gate.proposals().none { it.state == ProposalState.CONFIRMED },
        )
    }

    @Test
    fun `cards-on voice yes confirms the gate, closes the card silently and dials once`() {
        val card = cardsOnCallQuestion()
        assertEquals(
            ProposalState.SHOWN,
            harness.conversation().gate.proposals().single().state,
        )

        voiceConfirmCardsOn()

        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
        assertEquals(
            listOf(card.id to CardHideReason.CLOSED),
            harness.surface.hidden.filter { it.first == card.id },
        )
        assertEquals(
            "the voice-confirmed call preflights exactly once (in CallTool)",
            listOf("+31 6 1234 4821"),
            harness.ports.dialer.preflightedNumbers.toList(),
        )

        // No cancellation/expiry/session-end line may follow for this card.
        harness.port.endSession()
        harness.advance(60_001)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
        assertEquals(1, harness.surface.hidden.count { it.first == card.id })

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        val lastMessage = harness.llm.lastRequest().messages.last().toString()
        assertFalse(lastMessage.contains("confirmation for call Anna de Vries cancelled"))
        assertFalse(lastMessage.contains("confirmation for call Anna de Vries expired"))
        assertFalse(lastMessage.contains("closed: voice session ended"))
    }

    @Test
    fun `S21 PTT during the call question keeps the card, then yes still confirms and dials`() {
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
        // Question audio is now playing and the confirmation card is showing;
        // deliberately do NOT end/drain — the PTT lands mid-question (S21).
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals(
            ProposalState.SHOWN,
            harness.conversation().gate.proposals().single().state,
        )

        val stopCallsBefore = harness.speech.stopCalls
        harness.port.bargeIn()
        P2Harness.awaitTrue { harness.speech.stopCalls > stopCallsBefore }
        assertEquals("confirmation card stays visible through the barge-in", card.id, harness.stage.visibleCard()?.id)
        assertTrue(harness.surface.hidden.none { it.first == card.id })

        voiceConfirmCardsOn()

        assertEquals(1, harness.dialerRequests.size)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
        assertEquals(
            listOf(card.id to CardHideReason.CLOSED),
            harness.surface.hidden.filter { it.first == card.id },
        )
    }

    @Test
    fun `surface dismissal silently cancels the shown confirmation so a later yes cannot dial`() {
        val card = cardsOnCallQuestion()
        assertEquals(
            ProposalState.SHOWN,
            harness.conversation().gate.proposals().single().state,
        )

        harness.surface.fireDismissed(card.id)

        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        assertEquals(
            listOf(card.id to CardHideReason.SURFACE_DISMISSED),
            harness.surface.hidden.filter { it.first == card.id },
        )
        assertNull(harness.stage.visibleCard())

        // A later spoken "yes" is ordinary conversation now: it must not dial, and no
        // confirmation-cancelled event line may have been queued for the model.
        harness.llm.enqueueText("OK.")
        val requestsBefore = harness.llm.requestCount
        harness.port.say("yes")
        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        P2Harness.awaitTrue { harness.speech.allTexts().contains("OK.") }

        assertTrue("the silently cancelled confirmation allows no call", harness.dialerRequests.isEmpty())
        val lastRequest = harness.lastRequestText()
        assertFalse(lastRequest.contains("confirmation for call Anna de Vries cancelled"))
        assertFalse(lastRequest.contains("confirmation for call Anna de Vries expired"))
    }

    @Test
    fun `a late tap after a voice confirmation does not dial a second time`() {
        val card = cardsOnCallQuestion()
        voiceConfirmCardsOn()
        assertEquals(1, harness.dialerRequests.size)

        val mobile = card.buttons.single { it.label == "Call mobile" }
        harness.runner.onConfirmationButtonTapped(card, mobile)

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }

        assertEquals("still exactly one dial", 1, harness.dialerRequests.size)
        assertEquals(
            "the late tap never reached preflight a second time",
            listOf("+31 6 1234 4821"),
            harness.ports.dialer.preflightedNumbers.toList(),
        )
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `a shown entity card is recorded in the presentation log`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        harness.llm.enqueue {
            text("Here is Albert Heijn Damrak.")
            toolCall("show_card", """{"ref":"${ref.value}"}""")
        }
        harness.port.say("Show Albert Heijn.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)

        P2Harness.awaitTrue {
            harness.conversation().presentationLog.presentations(ref).isNotEmpty()
        }
    }

    @Test
    fun `detach stops collection and re-attach resumes it on the new port`() {
        sayAndAwaitReply("Hello.", "Hi there.")
        val requests = harness.llm.requestCount

        harness.bridge.detachSession()
        repeat(50) { harness.port.say("anyone there") }
        assertEquals("detached port must start no turns", requests, harness.llm.requestCount)

        val port2 = FakeVoiceSessionPort()
        harness.bridge.attachSession(port2)
        harness.llm.enqueueText("I am here.")
        port2.say("are you there")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("I am here.") }
    }

    @Test
    fun `startTapTurn starts a pick turn with no user line`() {
        harness.llm.enqueueText("Chosen.")

        harness.bridge.startTapTurn(TurnInput.pick("k9", 0, "Alpha", null))

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Chosen.") }
        assertTrue(harness.lastRequestText().contains("driver_pick"))
        assertTrue("a tap turn adds no user transcript line", harness.transcript.userLines.isEmpty())
    }

    // --- A5/A6 follow-up pins ---

    @Test
    fun `barge-in reports Cancel for the open CARD window through the port and never Close`() {
        cardsOnCallQuestion()
        val snapshot = harness.port.listeningOutputs.size

        harness.port.bargeIn()

        P2Harness.awaitTrue {
            harness.port.listeningOutputs.drop(snapshot).any { it is ListeningOutput.Cancel }
        }
        val since = harness.port.listeningOutputs.drop(snapshot)
        assertFalse("a barge-in cancels the window, it does not close the session: $since", since.any { it is ListeningOutput.Close })
        assertFalse(harness.stage.isListeningWindowOpen())
    }

    @Test
    fun `a new turn reports Cancel for the previous window through the port`() {
        sayAndAwaitReply("How is the battery?", "The battery is fine.")
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.FOLLOW_UP
            }
        }
        val snapshot = harness.port.listeningOutputs.size
        harness.llm.enqueueText("Second answer.")
        harness.port.say("And the range?")

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Second answer.") }
        val since = harness.port.listeningOutputs.drop(snapshot)
        assertTrue("turn start must forward Cancel to the voice port: $since", since.any { it is ListeningOutput.Cancel })
        assertFalse(since.any { it is ListeningOutput.Close })
    }

    @Test
    fun `tap interrupt retains the window and the close tap then closes it through the card-hide rule`() {
        val card = cardsOnCallQuestion()
        val snapshot = harness.port.listeningOutputs.size

        harness.bridge.interruptForTap()

        assertTrue("a tap interrupt keeps the card-linked window open", harness.stage.isListeningWindowOpen())
        assertEquals("no Cancel or Close from the tap interrupt itself", snapshot, harness.port.listeningOutputs.size)

        harness.runner.onCloseTapped(card)

        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        val since = harness.port.listeningOutputs.drop(snapshot)
        assertEquals("the card-hide rule closes the retained window exactly once: $since", 1, since.count { it is ListeningOutput.Close })
        assertTrue(since.none { it is ListeningOutput.Cancel })
    }

    @Test
    fun `session end resets the listening bookkeeping so the next session close is not skipped`() {
        sayAndAwaitReply("How is the battery?", "The battery is fine.")
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any { it is ListeningOutput.Listen }
        }

        harness.bridge.closeVoiceSession()
        harness.bridge.closeVoiceSession()
        assertEquals(
            "closeVoiceSession dedupes within one session",
            1,
            harness.port.listeningOutputs.count { it is ListeningOutput.Close },
        )

        harness.port.endSession()
        // The session-end handler reaching the Stage cancels its still-open window: proof
        // the bridge processed the end before we close again.
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any { it is ListeningOutput.Cancel }
        }
        assertFalse(harness.stage.isListeningWindowOpen())

        harness.bridge.closeVoiceSession()
        assertEquals(
            "after session end the reset flag lets the next close through exactly once",
            2,
            harness.port.listeningOutputs.count { it is ListeningOutput.Close },
        )
        harness.bridge.closeVoiceSession()
        assertEquals(2, harness.port.listeningOutputs.count { it is ListeningOutput.Close })
    }

    @Test
    fun `a forwarded Cancel leaves the session close available exactly once`() {
        sayAndAwaitReply("How is the battery?", "The battery is fine.")
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any { it is ListeningOutput.Listen }
        }
        val closesBefore = harness.port.listeningOutputs.count { it is ListeningOutput.Close }

        harness.bridge.applyListening(ListeningOutput.Cancel)
        assertTrue(harness.port.listeningOutputs.any { it is ListeningOutput.Cancel })

        harness.bridge.closeVoiceSession()
        harness.bridge.closeVoiceSession()
        assertEquals(
            "Cancel drops the window without consuming the one session close",
            closesBefore + 1,
            harness.port.listeningOutputs.count { it is ListeningOutput.Close },
        )
    }

    @Test
    fun `a dropped confirmation card stays staged and the spoken yes still confirms and dials`() {
        harness.surface.showResult = false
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
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Anna de Vries?") }
        harness.speech.lastHandle().fireStart(0)

        P2Harness.awaitTrue { harness.surface.showAttempts.any { it is ConfirmationCard } }
        assertTrue("the refused card never became visible", harness.surface.shownCards.isEmpty())
        assertEquals(null, harness.stage.visibleCard())
        assertEquals(
            "a dropped confirmation must not satisfy the gate as shown",
            ProposalState.STAGED,
            harness.conversation().gate.proposals().single().state,
        )

        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.QUESTION
            }
        }

        val ref = questionRef()
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        harness.speech.lastHandle().fireEnd(0)
        assertEquals(1, harness.dialerRequests.size)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `a dropped entity card is not presented and never enters the context screen`() {
        harness.surface.showResult = false
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        harness.llm.enqueue {
            text("Here is Albert Heijn Damrak.")
            toolCall("show_card", """{"ref":"${ref.value}"}""")
        }
        harness.port.say("Show Albert Heijn.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.showAttempts.any { it is EntityCard } }

        assertTrue(harness.surface.shownCards.isEmpty())
        assertEquals(null, harness.stage.visibleCard())
        assertTrue(
            "a card that never rendered records no presentation",
            harness.conversation().presentationLog.presentations(ref).isEmpty(),
        )

        val requestsBefore = harness.llm.requestCount
        harness.llm.enqueueText("Anything else?")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        assertFalse(
            "no screen attribute may name the dropped card",
            harness.lastRequestText().contains("screen=\""),
        )
    }

    @Test(timeout = 60_000)
    fun `surface observer and conversation store do not deadlock under concurrent load`() {
        // A real turn first: runTurn captures the presentation log and registers the
        // confirmation binding, so the observer below really executes its
        // surfaceLock/gate/presentationLog paths instead of returning early.
        val placeRef = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val confCard = cardsOnCallQuestion()
        assertEquals(
            ProposalState.SHOWN,
            harness.conversation().gate.proposals().single().state,
        )

        val entityCard = EntityCard(
            id = "k77",
            subject = EntityCardSubject.PLACE,
            ref = placeRef,
            title = "Albert Heijn Damrak",
        )
        val confShown = SurfaceEvent.Shown(
            card = confCard,
            visible = VisibleCard(
                id = confCard.id, kind = confCard.kind, title = confCard.title,
                ref = questionRef(),
            ),
            turnId = 1L,
            atMs = harness.mono.nowMs(),
        )
        val entityShown = SurfaceEvent.Shown(
            card = entityCard,
            visible = VisibleCard(
                id = entityCard.id, kind = entityCard.kind, title = entityCard.title, ref = placeRef,
            ),
            turnId = 1L,
            atMs = harness.mono.nowMs(),
        )

        val workerA = Thread {
            repeat(200) {
                harness.bridge.onSurfaceEvent(confShown)
                harness.bridge.onSurfaceEvent(entityShown)
            }
        }.apply { isDaemon = true }
        val workerB = Thread {
            repeat(200) {
                // acquire() runs under the store monitor and drains Stage events
                // (the Stage lock) — the opposite lock order to the observer path.
                harness.store.acquire(harness.mono.nowMs())
                harness.stage.visibleCard()
            }
        }.apply { isDaemon = true }
        workerA.start()
        workerB.start()
        workerA.join(20_000)
        workerB.join(20_000)

        assertFalse("observer worker deadlocked", workerA.isAlive)
        assertFalse("store worker deadlocked", workerB.isAlive)
        assertTrue(
            "observer really recorded the entity presentation",
            harness.conversation().presentationLog.presentations(placeRef).isNotEmpty(),
        )
    }
}
