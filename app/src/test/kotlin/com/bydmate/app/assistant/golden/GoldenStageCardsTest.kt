package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.SurfaceAnchor
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.ScriptedResponse
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Golden Stage/card-timeline scenarios (plan Section 5, SC-1/SC-2): S4b, S4c, S4d, S17, S18,
 * S19, S20, S21, S29 plus the cards-on voice-yes lifecycle, over the real Stage + bridge +
 * card runner on virtual time (`P2Harness`). No card may become visible before its anchor
 * reply's audio start; a started call is announced by the app and dialed once at announcement
 * end, with the model silent.
 */
class GoldenStageCardsTest {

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

    private fun entityCard(
        id: String,
        ref: EntityRef,
        buttons: List<EntityCardButton>,
    ) = EntityCard(
        id = id,
        subject = EntityCardSubject.PLACE,
        ref = ref,
        title = "Albert Heijn Damrak",
        buttons = buttons,
    )

    private fun seedAnna() = harness.seedContact(
        "Anna de Vries",
        listOf(
            Entity.ContactNumber("mobile", "+31 6 1234 4821"),
            Entity.ContactNumber("work", "+31 20 555 1170"),
        ),
    )

    /** The ref the staged proposal targets (the by-name lookup allocates its own entity). */
    private fun questionRef(): EntityRef =
        (harness.conversation().gate.proposals().single().target as ActionTarget.Entity).ref

    /** Drives a by-name `call` turn to a shown two-number confirmation card (S4 setup). */
    private fun showAnnaConfirmation(): ConfirmationCard {
        seedAnna()
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals(ProposalState.SHOWN, harness.conversation().gate.proposals().single().state)
        harness.speech.lastHandle().fireEnd(0)
        return card
    }

    /** Cards-on voice "yes, mobile": announcement spoken, dial placed once at its end. */
    private fun voiceConfirmCardsOn() {
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${questionRef().value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Anna de Vries") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
    }

    private fun sayThanksAndAwaitRequest() {
        val before = harness.llm.requestCount
        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > before }
    }

    @Test
    fun `S4 voice yes confirms the gate, closes the card silently and dials once`() {
        val card = showAnnaConfirmation()
        voiceConfirmCardsOn()

        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        assertEquals(ProposalState.CONFIRMED, harness.conversation().gate.proposals().single().state)
        assertEquals(
            listOf(card.id to CardHideReason.CLOSED),
            harness.surface.hidden.filter { it.first == card.id },
        )
        assertEquals(listOf("+31 6 1234 4821"), harness.ports.dialer.preflightedNumbers.toList())

        harness.port.endSession()
        harness.advance(60_001)
        sayThanksAndAwaitRequest()
        val lastMessage = harness.llm.lastRequest().messages.last().toString()
        assertFalse(lastMessage.contains("confirmation for call Anna de Vries cancelled"))
        assertFalse(lastMessage.contains("confirmation for call Anna de Vries expired"))
    }

    @Test
    fun `S4b tap Call announces, dials once at announcement end, no model turn, event queued`() {
        val card = showAnnaConfirmation()
        val requestsBefore = harness.llm.requestCount
        val mobile = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, mobile)

        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Anna de Vries") } }
        assertEquals("a tap Call starts no model turn", requestsBefore, harness.llm.requestCount)
        assertEquals(listOf("+31 6 1234 4821"), harness.ports.dialer.preflightedNumbers.toList())
        assertTrue("the runner dials through the Stage, never the port", harness.ports.dialer.dialedNumbers.isEmpty())

        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        assertEquals(ProposalState.CONFIRMED, harness.conversation().gate.proposals().single().state)

        sayThanksAndAwaitRequest()
        assertTrue(harness.lastRequestText().contains("""card ${card.id} button "Call mobile": calling"""))
        assertEquals(requestsBefore + 1, harness.llm.requestCount)
    }

    @Test
    fun `S4b tap Call with TTS off dials at once, displays the phrase and queues no speech`() {
        // A4 at golden level (full bridge + Stage + runner): with speech off there is no
        // announcement queue to wait for — the tap dials immediately, the "Calling ..." phrase
        // is displayed as text, and no false "call announcement failed" event is queued.
        val card = showAnnaConfirmation()
        harness.speech.enabled = false
        val mobile = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, mobile)

        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        // No handle-count assertion: FakeStageSpeech.start returns null before recording while
        // disabled, so a handles comparison could never fail. The falsifiable TTS-off checks
        // are the immediate dial, the displayed phrase, and the absent failure event below.
        assertEquals(ProposalState.CONFIRMED, harness.conversation().gate.proposals().single().state)
        assertTrue(
            "the announcement phrase is displayed, was: ${harness.transcript.replyLines}",
            harness.transcript.replyLines.any { it.contains("Calling Anna de Vries") },
        )
        assertTrue(
            "no false announcement-failure event is queued",
            harness.conversation().drainEvents().none { it.text.contains("call announcement") },
        )
    }

    @Test
    fun `S4c tap Cancel cancels the gate and the next turn says so without calling`() {
        val card = showAnnaConfirmation()
        val cancel = card.buttons.single { it.label == "Cancel" }

        harness.runner.onConfirmationButtonTapped(card, cancel)

        assertEquals(ProposalState.CANCELLED, harness.conversation().gate.proposals().single().state)
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())

        sayThanksAndAwaitRequest()
        assertTrue(
            harness.lastRequestText().contains("confirmation for call Anna de Vries cancelled"),
        )
        assertTrue("the model never called", harness.dialerRequests.isEmpty())
    }

    @Test
    fun `S4c close X cancels the gate exactly once and never dials`() {
        val card = showAnnaConfirmation()

        harness.runner.onCloseTapped(card)
        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        harness.runner.onCloseTapped(card)
        assertTrue(harness.dialerRequests.isEmpty())

        sayThanksAndAwaitRequest()
        val lastMessage = harness.llm.lastRequest().messages.last().toString()
        assertEquals(
            1,
            lastMessage.split("confirmation for call Anna de Vries cancelled").size - 1,
        )
    }

    @Test
    fun `S4d confirmation expiry queues the expired event and a later ok-call-them still dials`() {
        // Plan form (single-number place): the retry needs no number pick, so the only gate
        // question is the AV-04 presentation rule - the expired card was presented.
        harness.seedPlace("Albert Heijn Damrak", phone = "+31 20 555 0102")
        harness.llm.enqueue {
            toolCall("call", """{"name":"Albert Heijn Damrak","kind":"place"}""")
        }
        harness.llm.enqueueText("Call Albert Heijn Damrak?")
        harness.port.say("Call Albert Heijn Damrak")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals(ProposalState.SHOWN, harness.conversation().gate.proposals().single().state)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true) + 1)

        assertTrue(
            harness.surface.hidden.any { (id, reason) -> id == card.id && reason == CardHideReason.EXPIRED },
        )
        assertEquals(ProposalState.EXPIRED, harness.conversation().gate.proposals().single().state)
        val callButton = card.buttons.single { it.label == "Call" }
        harness.runner.onConfirmationButtonTapped(card, callButton)
        assertTrue("a late tap after expiry dials nothing", harness.dialerRequests.isEmpty())
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())

        // The card was presented (CONFIRM_CARD), so a fresh "ok call them" is allowed by the
        // gate without a new confirmation (AV-04 presentation rule) and dials directly. The
        // trailing text round is a settle guard: `calling` ends the turn without consuming it,
        // but if the gate ever re-stages, the round is consumed as the reply instead of
        // exhausting ScriptedLlm inside the bridge's fire-and-forget coroutine (leak fix).
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${questionRef().value}"}""")
        }
        // Distinct settle-guard wording: if the gate ever re-stages instead of dialing, this
        // round is consumed as its reply (never an unscripted-round leak); if dialing works,
        // the thanks turn below consumes it.
        harness.llm.enqueueText("Sure.")
        harness.port.say("ok call them")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Calling Albert Heijn Damrak.") }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)

        // The retry turn saw the queued expiry events (Appendix B): both the bridge
        // confirmation line and the Stage card line ride its newest user message.
        val retryTurn = harness.llm.lastRequest().messages.last().toString()
        assertTrue(
            "expiry event queued for the next turn: $retryTurn",
            retryTurn.contains("confirmation for call Albert Heijn Damrak expired"),
        )
        assertTrue(
            "expired card line queued for the next turn: $retryTurn",
            retryTurn.contains("card ${card.id} (confirmation) expired unanswered"),
        )

        // Settle before exit: drain the announcement and run one answered turn on the guard
        // round so no bridge coroutine or unscripted round outlives the test into the next
        // class in the fork. `sayThanksAndAwaitRequest` enqueues its own OK round, so say
        // thanks directly and let the guard round answer it.
        harness.speech.lastHandle().fireDrained()
        val before = harness.llm.requestCount
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > before }
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Sure.") }
        assertEquals("Sure.", harness.speech.allTexts().last())
        harness.llm.verifyExhausted()
    }

    @Test
    fun `S17 place card Navigate tap speaks the canned route confirmation and queues the event`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = "+31 20 555 0102")
        val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
        val requestsBefore = harness.llm.requestCount

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Route started") } }
        assertEquals("a canned success must not start a model turn", requestsBefore, harness.llm.requestCount)
        assertEquals(1, harness.ports.routeLauncher.launches.size)

        sayThanksAndAwaitRequest()
        assertTrue(harness.lastRequestText().contains("""card k1 button "Navigate": started"""))
    }

    @Test
    fun `S17 place card Navigate failure starts a CARD_ACTION explanation turn`() {
        harness.ports.routeLauncher.failure = RouteLaunchFailure.NAVIGATOR_NOT_INSTALLED
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
        harness.llm.enqueueText("I could not start the route because no navigator is installed.")

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        val text = harness.lastRequestText()
        assertTrue("failure rides as a driver_action turn: $text", text.contains("driver_action"))
        assertTrue("exact Appendix B failure token: $text", text.contains("failed: navigator_not_installed"))
        assertTrue("card id rides the event: $text", text.contains("""card="k1""""))
        assertTrue("button label rides the event: $text", text.contains("""button="Navigate""""))
        assertFalse(
            "no canned success speech on failure",
            harness.speech.allTexts().any { it.contains("Route started") },
        )
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("I could not start the route because no navigator is installed.")
        }
    }

    @Test
    fun `S18 composed info button sends its say text as a driver turn that finds chargers`() {
        harness.llm.enqueue {
            toolCall(
                "show_info",
                """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%"}],"buttons":[{"label":"Find charger","say":"Find a charger"}]}""",
            )
        }
        harness.llm.enqueueText("Battery at 78 percent.")
        harness.port.say("How is the battery?")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is InfoCard } }
        val info = harness.surface.shownCards.filterIsInstance<InfoCard>().single()

        harness.llm.enqueue {
            toolCall("find_chargers", """{}""")
        }
        harness.llm.enqueueText("Fastned Damrak has two free connectors.")
        val requestsBefore = harness.llm.requestCount
        harness.runner.onInfoButtonTapped(info, info.buttons.single { it.label == "Find charger" })

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        // Assert on the newest USER message only: the whole-request text also contains turn
        // 1's history, whose show_info args already say "Find a charger"; and by the time
        // the poll fires, the turn's second round (after the find_chargers result) may be
        // the last recorded request, whose newest user message is still the driver block.
        val driverTurn = harness.llm.lastRequest().messages.filterIsInstance<LlmMessage.User>().last().toString()
        assertTrue(
            "the tapped button's say text rides as a driver-turn block: $driverTurn",
            driverTurn.contains("""<driver via="button" card="${info.id}">Find a charger</driver>"""),
        )
        P2Harness.awaitTrue { harness.ports.chargers.queries.isNotEmpty() }
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains("Fastned Damrak has two free connectors.")
        }
    }

    @Test
    fun `S19 lead-in text is not spoken and the card waits for the reply audio start`() {
        harness.llm.enqueue {
            text("Let me check.")
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        harness.llm.enqueue {
            text("Yes, until ten, six minutes away.")
            toolCall("show_card", """{"ref":"p1"}""")
        }
        harness.port.say("Is the Albert Heijn on Damrak open?")

        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        assertFalse(
            "lead-in before a tool call must never be spoken",
            harness.speech.allTexts().any { it.contains("Let me check") },
        )
        assertTrue(
            "no card before its anchor audio starts (SC-1)",
            harness.surface.shownCards.none { it is EntityCard },
        )

        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }
        assertEquals("p1", harness.surface.shownCards.filterIsInstance<EntityCard>().single().ref.value)
        assertTrue(
            "the final reply itself is spoken, exactly as scripted",
            harness.speech.allTexts().any { it.contains("Yes, until ten, six minutes away.") },
        )
    }

    @Test
    fun `S19 nothing audible by 2_5s plays the wait cue exactly once`() {
        val gate = CompletableDeferred<Unit>()
        harness.llm.enqueue(
            ScriptedResponse(textDeltas = listOf("Late answer."), gateBeforeFirstEvent = gate),
        )
        harness.port.say("Is the Jumbo open?")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }

        harness.advance(2_499)
        assertTrue("silent before 2.5s", harness.speech.handles.isEmpty())
        harness.advance(1)
        P2Harness.awaitTrue {
            harness.speech.allTexts().contains(VoiceOverlayText.stageWaitCue(VoiceLanguage.EN))
        }
        harness.advance(20_000)
        assertEquals(
            "at most one wait cue per turn",
            1,
            harness.speech.allTexts().count { it == VoiceOverlayText.stageWaitCue(VoiceLanguage.EN) },
        )

        gate.complete(Unit)
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Late answer.") }
    }

    @Test
    fun `S20 barge-in cancels turn one and turn two carries the interrupted event to Lidl`() {
        val gate = CompletableDeferred<Unit>()
        harness.llm.enqueue(
            ScriptedResponse(textDeltas = listOf("a late answer"), gateBeforeFirstEvent = gate),
        )
        harness.port.say("Navigate to Jumbo.")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }

        harness.port.bargeIn()

        harness.llm.enqueue {
            toolCall("place_details", """{"query":"Lidl"}""")
        }
        harness.llm.enqueue {
            text("Route started to Lidl Noord.")
            toolCall("navigate", """{"to":"p1"}""")
        }
        harness.llm.enqueueText("Route started to Lidl Noord.")
        harness.port.say("to Lidl instead")

        P2Harness.awaitTrue { harness.speech.allTexts().contains("Route started to Lidl Noord.") }
        assertFalse(
            "the cancelled turn must never answer",
            harness.speech.allTexts().contains("a late answer"),
        )
        assertTrue(
            "turn two carries the interrupted event",
            harness.lastRequestText().contains("your reply was interrupted after:"),
        )
        assertEquals(1, harness.ports.routeLauncher.launches.size)
        assertTrue(harness.ports.routeLauncher.launches.single().destination.label.contains("Lidl"))
        // The cancelled turn's own commit validity (AV-07) is covered engine-side by
        // TurnRunnerTest/HistoryValidityTest; the golden contract here is the interrupted
        // event reaching turn two and the late reply never being spoken.
    }

    @Test
    fun `S21 PTT during the call question keeps the card then yes still confirms and dials`() {
        seedAnna()
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Anna de Vries?") }
        // Question audio is playing and the confirmation card is showing; do NOT end/drain.
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals(ProposalState.SHOWN, harness.conversation().gate.proposals().single().state)

        val stopsBefore = harness.speech.stopCalls
        harness.port.bargeIn()
        P2Harness.awaitTrue { harness.speech.stopCalls > stopsBefore }
        assertEquals("confirmation card stays visible through the barge-in", card.id, harness.stage.visibleCard()?.id)
        assertTrue(harness.surface.hidden.none { it.first == card.id })

        voiceConfirmCardsOn()
        assertEquals(1, harness.dialerRequests.size)
        assertEquals(ProposalState.CONFIRMED, harness.conversation().gate.proposals().single().state)
        assertEquals(
            listOf(card.id to CardHideReason.CLOSED),
            harness.surface.hidden.filter { it.first == card.id },
        )
    }

    @Test
    fun `S6 tap pick on the contact list dials the picked Jan with no confirmation`() {
        harness.llm.enqueue {
            toolCall("call", """{"name":"Jan"}""")
        }
        harness.llm.enqueue {
            text("De Vries, Bakker or Smit?")
            toolCall("show_list", """{"title":"Which Jan?","refs":["c1","c2","c3"]}""")
        }
        harness.port.say("Call Jan")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("De Vries, Bakker or Smit?") }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }
        val list = harness.surface.shownCards.filterIsInstance<ListCard>().single()
        val bakkerRow = list.rows.filterIsInstance<ListCardRow.Ref>()[1]
        assertEquals("c2", bakkerRow.ref.value)
        // The listed SUMMARY contact carries no numbers yet; the call upgrades it and
        // dials Jan Bakker's fixture mobile as stored (raw number, D6).
        val expectedNumber = "+31 6 5555 3302"

        // The tap is the pick (no voice turn): the runner starts the pick turn, the model
        // calls the picked ref, and the LIST_ITEM presentation lets it dial directly.
        harness.llm.enqueue {
            toolCall("call", """{"ref":"c2"}""")
        }
        harness.runner.onListRowTapped(list, bakkerRow)

        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Bakker") && it.contains("Calling") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        P2Harness.awaitTrue { harness.dialerRequests.isNotEmpty() }
        assertEquals(1, harness.dialerRequests.size)
        assertEquals(expectedNumber, harness.dialerRequests.single().number)
        assertTrue(
            "a tap pick must not stage a confirmation proposal",
            harness.conversation().gate.proposals().isEmpty(),
        )
    }

    @Test
    fun `S29 cards off runs the ambiguous place by voice only with a real ref pick`() {
        harness.settings.setCardsEnabled(false)
        harness.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn"}""")
        }
        harness.llm.enqueueText("Centraal, Damrak or Rokin?")

        harness.port.say("Find an Albert Heijn")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Centraal, Damrak or Rokin?") }
        assertTrue("no surface event at all with cards off", harness.surface.shown.isEmpty())
        assertTrue(
            "no card tool is advertised with cards off",
            harness.llm.lastRequest().toolNames.none { it == "show_list" || it == "show_card" },
        )

        // Voice pick resolves through the stored ref (p1 = Centraal from the multiple
        // lookup), not a bare text reply: place_details by ref, then the answer.
        harness.llm.enqueue {
            toolCall("place_details", """{"ref":"p1"}""")
        }
        harness.llm.enqueueText("Centraal Station, three minutes away.")
        harness.port.say("the one at the station")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Centraal Station, three minutes away.") }
        assertTrue("the pick shows no default card either", harness.surface.shown.isEmpty())
    }

    @Test
    fun `S29 cards off Stage speaks at most three list options and shows nothing`() {
        harness.settings.setCardsEnabled(false)
        val list = ListCard(
            id = "k29",
            title = "Which one?",
            rows = listOf("Alpha", "Beta", "Gamma", "Delta").mapIndexed { index, name ->
                ListCardRow.Option(index + 1, name)
            },
        )
        val trace = TurnTrace(TurnOrigin.VOICE.toActionOrigin(), 1L).apply { turnStarted() }
        val output = TurnOutput(
            origin = TurnOrigin.VOICE,
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = "Which one?",
            failure = null,
            surfaces = listOf(SurfaceRequest.Show(list, SurfaceAnchor.FINAL_REPLY)),
            cardStager = null,
            confirmationProposals = emptyList(),
            toolOutcomes = emptyList(),
            events = emptyList(),
            suggestedEvents = emptyList(),
            endsTurn = false,
            startedCall = false,
            callAnnouncement = null,
            pendingDial = null,
            endConversation = false,
            listening = ListeningHint.QUESTION,
            capabilityScope = null,
            trace = trace,
        )

        val token = harness.stage.onTurnStarted(TurnOrigin.VOICE)
        harness.stage.onTurnOutput(output, turnToken = token)

        assertTrue("a list surface never reaches the window with cards off", harness.surface.shown.isEmpty())
        val spoken = harness.speech.allTexts().joinToString(" ")
        assertTrue("the first three options are spoken: $spoken", spoken.contains("Alpha"))
        assertTrue(spoken.contains("Gamma"))
        assertFalse("the fourth option is cut by the three-option cap: $spoken", spoken.contains("Delta"))
    }

    @Test
    fun `S29 cards off confirmation is voice only and yes dials with no card shown`() {
        harness.settings.setCardsEnabled(false)
        seedAnna()
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.allTexts().contains("Shall I call Anna de Vries?") }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        assertTrue("no confirmation window with cards off", harness.surface.shownCards.isEmpty())
        assertEquals(ProposalState.STAGED, harness.conversation().gate.proposals().single().state)
        P2Harness.awaitTrue {
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == ListeningMode.QUESTION
            }
        }

        harness.llm.enqueue {
            toolCall("call", """{"ref":"${questionRef().value}","number":"mobile"}""")
        }
        harness.port.say("yes, mobile")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Calling Anna de Vries") } }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        assertEquals("+31 6 1234 4821", harness.dialerRequests.single().number)
        assertEquals(ProposalState.CONFIRMED, harness.conversation().gate.proposals().single().state)
        assertTrue(harness.surface.shownCards.isEmpty())
    }
}
