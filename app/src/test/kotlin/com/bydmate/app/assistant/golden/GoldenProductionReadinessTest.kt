package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.messages.MessageProposalHandler
import com.bydmate.app.assistant.capabilities.session.ConfirmTool
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.fakes.evalWhatsAppSavedRoute
import com.bydmate.app.assistant.fakes.fakeWriteRunner
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.AppOfferResult
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.services.RunningLateMonitor
import com.bydmate.app.assistant.signals.CarSignalEvent
import com.bydmate.app.assistant.signals.NavSignals
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.P13LinkContactsHandle
import com.bydmate.app.assistant.testkit.P13LinkMessagesHandle
import com.bydmate.app.assistant.testkit.P13TravelTimePort
import com.bydmate.app.assistant.testkit.P13FeedHandle
import com.bydmate.app.assistant.testkit.P13_T0
import com.bydmate.app.assistant.testkit.P13_ZONE
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.services.eventKey
import com.bydmate.app.assistant.testkit.p13Tick
import com.bydmate.app.assistant.testkit.p13At
import com.bydmate.app.assistant.testkit.p13CalendarService
import com.bydmate.app.assistant.testkit.p13Contact
import com.bydmate.app.assistant.testkit.p13Event
import com.bydmate.app.assistant.testkit.p13Settings
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.PhoneRoute
import com.bydmate.app.phonelink.PhoneRouteKind
import com.bydmate.app.phonelink.PhoneRouteMatch
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * W-19b golden scenarios through the real bridge, Stage and engine (P2Harness): the Dutch
 * calendar/reminder/message/call/navigation/confirmation cases (TST-3), the D-5 answer
 * window from question-speech end, the D-6 pending write phrase, the D-8 unpresented app
 * proposal, S71 with the link down, and TST-12's running-late confirmation executed by the
 * real `MessageProposalHandler` (S62's recording handler replaced). The canned model is
 * scripted; every app phrase, proposal, write and speech line asserted here is production.
 *
 * Logic verified: bridge utterance routing, Stage question windows, `ConfirmTool` +
 * `WriteRunner` pending reporting, proposal supersede rules, and the running-late
 * monitor-to-handler chain end to end.
 */
@Suppress("LargeClass") // one golden suite of named scenarios over the shared P2Harness
class GoldenProductionReadinessTest {

    private fun P2Harness.dutch(): P2Harness = apply {
        settings.setVoiceLanguage(VoiceLanguage.NL)
        settings.setCalendarWriteId("cal-personal")
        bridge.attachSession(port)
    }

    private fun P2Harness.english(): P2Harness = apply {
        settings.setCalendarWriteId("cal-personal")
        bridge.attachSession(port)
    }

    private fun P2Harness.openProposalRef(): String =
        conversation().gate.proposals().single().ref ?: error("proposal without ref")

    @Test
    fun `NL calendar create answered with ja speaks the Dutch added phrase`() {
        val harness = P2Harness().dutch()
        try {
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch met Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Lunch met Jan toevoegen op dinsdag om twaalf uur?")
            harness.port.say("Zet een lunch met Jan erin voor dinsdag om twaalf uur")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("twaalf uur") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }

            val draft = harness.ports.calendarPort.createdDrafts.single().second
            assertEquals("Lunch met Jan", draft.title)
            assertTrue(
                "the Dutch calendar-added phrase is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().contains("Toegevoegd aan je agenda."),
            )
            assertTrue(
                "no English added phrase leaks into a Dutch turn",
                harness.speech.allTexts().none { it.contains("Added to your calendar") },
            )
            assertTrue("the Dutch driver words reached the model", harness.requestText().contains("Zet een lunch met Jan"))
        } finally {
            harness.close()
        }
    }

    @Test
    fun `NL correction nee toch elf uur makes a new proposal at eleven`() {
        val harness = P2Harness().dutch()
        try {
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch met Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Lunch met Jan toevoegen om twaalf uur?")
            harness.port.say("Zet een lunch met Jan erin voor dinsdag om twaalf uur")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("twaalf uur") } }

            awaitQuestionWindow(harness)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch met Jan","start":"2026-12-22T11:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Lunch met Jan toevoegen om elf uur?")
            harness.port.say("nee, toch elf uur")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("elf uur") } }
            val ref = harness.conversation().gate.proposals().last().ref ?: error("no proposal ref")

            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }

            val expectedBegin = ZonedDateTime.of(2026, 12, 22, 11, 0, 0, 0, ZoneId.of("Europe/Amsterdam"))
                .toInstant().toEpochMilli()
            assertEquals(
                expectedBegin,
                harness.ports.calendarPort.createdDrafts.single().second.beginMs,
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `NL reminder create answered with ja stores the tandarts reminder`() {
        val harness = P2Harness().dutch()
        try {
            harness.llm.enqueue {
                toolCall("reminders", """{"action":"create","text":"tandarts","at":"2026-12-22T09:30"}""")
            }
            harness.llm.enqueueText("Herinnering aan de tandarts zetten op dinsdag half tien?")
            harness.port.say("Herinner me aan de tandarts, dinsdag om half tien")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("tandarts") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.v3State.reminderCreates.isNotEmpty() }

            assertEquals("tandarts", harness.ports.v3State.reminderCreates.single().second.title)
            val rows = runBlocking { harness.ports.v3State.reminderDao.all() }
            assertTrue("the reminder row is stored: $rows", rows.any { it.text == "tandarts" })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `NL message answered with stuur maar sends the Dutch text and speaks Sent in Dutch`() {
        val harness = P2Harness().dutch()
        try {
            harness.ports.v3State.linkRoutes = listOf(evalWhatsAppSavedRoute("route-th1"))
            harness.llm.enqueue {
                toolCall("send_message", """{"to":"Anna","text":"Ik ben vijf minuten te laat"}""")
            }
            harness.llm.enqueueText("Bericht naar Anna sturen?")
            harness.port.say("Stuur Anna dat ik vijf minuten te laat ben")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Bericht naar Anna") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("stuur maar")
            P2Harness.awaitTrue { harness.ports.v3State.replies.isNotEmpty() }

            assertEquals(
                "Ik ben vijf minuten te laat",
                harness.ports.v3State.replies.single().third,
            )
            assertTrue(
                "the Dutch sent phrase is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().contains("Verzonden."),
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `NL call history returns this morning missed calls to the model`() {
        val harness = P2Harness().dutch()
        try {
            harness.llm.enqueue { toolCall("call_history", """{"filter":"missed","limit":5}""") }
            harness.llm.enqueueText("Anna de Vries belde je vanochtend twee keer.")
            harness.port.say("Wie belde me vanochtend?")

            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Anna de Vries belde") } }
            assertTrue(
                "the missed-call result reached the model: ${harness.requestText()}",
                harness.requestText().contains("Anna de Vries"),
            )
            assertTrue(harness.requestText().contains("Wie belde me vanochtend?"))
        } finally {
            harness.close()
        }
    }

    @Test
    fun `NL navigate home starts the route`() {
        val harness = P2Harness().dutch()
        try {
            harness.ports.seedHome()
            harness.llm.enqueue { toolCall("navigate", """{"to":"home"}""") }
            harness.llm.enqueueText("Navigeren naar huis.")
            harness.port.say("Navigeer naar huis")

            P2Harness.awaitTrue { harness.ports.routeLauncher.launches.isNotEmpty() }
            assertTrue(harness.speech.allTexts().any { it.contains("Navigeren naar huis") })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `D5 answer inside the window from speech end confirms with cards off`() {
        val harness = P2Harness().english()
        try {
            harness.settings.setCardsEnabled(false)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.advance(10_000)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
            assertEquals("Lunch with Jan", harness.ports.calendarPort.createdDrafts.single().second.title)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `D5 answer started after the window closed does not confirm`() {
        val harness = P2Harness().english()
        try {
            harness.settings.setCardsEnabled(false)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, longWait = true) + 1_000)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.llm.enqueueText("That question has expired.")
            harness.port.say("ja")
            // Deterministic completion signal: the late turn must actually run and speak
            // the scripted expiry reply. A fixed sleep could pass vacuously under load if
            // the turn had not run yet; this await cannot (it times out instead).
            P2Harness.awaitTrue {
                harness.speech.allTexts().contains("That question has expired.")
            }

            assertTrue(
                "an answer started after the window must not write: ${harness.ports.calendarPort.createdDrafts}",
                harness.ports.calendarPort.createdDrafts.isEmpty(),
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `D5 answer started late in the longer window still confirms`() {
        val harness = P2Harness().english()
        try {
            harness.settings.setCardsEnabled(false)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val ref = harness.openProposalRef()

            awaitQuestionWindow(harness)
            harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.QUESTION_LISTEN_MS, longWait = true) - 1_000)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("yes")

            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
        } finally {
            harness.close()
        }
    }

    @Test
    fun `D5 yes late in the confirmation card window confirms the write`() {
        val harness = P2Harness().english()
        try {
            val ref = askLunchWithCard(harness)

            harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true) - 1_000)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("yes")

            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
        } finally {
            harness.close()
        }
    }

    // Noise restarts the card window: the proposal must stay answerable as long as the window.
    @Test
    fun `D5 yes inside a card window restarted by noise confirms the write`() {
        val harness = P2Harness().english()
        try {
            val ref = askLunchWithCard(harness)

            harness.advance(40_000)
            harness.port.driverSpeaking.value = true
            P2Harness.awaitTrue { harness.surface.countdowns.lastOrNull()?.second?.paused == true }
            harness.port.driverSpeaking.value = false
            P2Harness.awaitTrue { harness.surface.countdowns.last().second.paused.not() }
            harness.advance(30_000)
            assertTrue("the restarted window keeps the card up", harness.surface.hidden.isEmpty())
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.llm.enqueueText("That question has expired.")
            harness.port.say("yes")
            P2Harness.awaitTrue {
                harness.ports.calendarPort.createdDrafts.isNotEmpty() ||
                    harness.speech.allTexts().contains("That question has expired.")
            }

            assertEquals(1, harness.ports.calendarPort.createdDrafts.size)
        } finally {
            harness.close()
        }
    }

    /** Cards on: asks to add a lunch and opens the CARD window; returns the proposal ref. */
    private fun askLunchWithCard(harness: P2Harness): String {
        harness.llm.enqueue {
            toolCall(
                "calendar_change",
                """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
            )
        }
        harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
        harness.port.say("Add a lunch with Jan on Tuesday at twelve")
        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
        val ref = harness.openProposalRef()
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.isNotEmpty() }
        awaitQuestionWindow(harness)
        return ref
    }

    // HAR-02 literal timeline in Dutch (F9): cards off; 5 s model, 8 s question speech,
    // 5 s pause, 3 s model — then "ja" still confirms (the window runs from speech end).
    @Test
    fun `HAR-02 NL cards-off 5s 8s 5s 3s timeline ja inside the window confirms`() {
        val harness = P2Harness().dutch()
        try {
            harness.settings.setCardsEnabled(false)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch met Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Lunch met Jan toevoegen op dinsdag om twaalf uur?")
            harness.port.say("Zet een lunch met Jan erin voor dinsdag om twaalf uur")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("twaalf uur") } }
            val ref = harness.openProposalRef()

            harness.advance(5_000) // model time
            harness.advance(8_000) // question speech playing (the handle has not ended yet)
            awaitQuestionWindow(harness) // speech ends and drains here: the window anchors
            harness.advance(5_000) // pause
            harness.advance(3_000) // model time for the answer turn

            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
            assertEquals(
                "Lunch met Jan",
                harness.ports.calendarPort.createdDrafts.single().second.title,
            )
        } finally {
            harness.close()
        }
    }

    // HAR-02 barge-in: the driver answers while the question is still being spoken.
    // The barge-in finishes the pending question at that instant (D-5), so the answer
    // started inside the anchored window confirms even though speech never drained.
    @Test
    fun `HAR-02 ja barged in during the question speech confirms`() {
        val harness = P2Harness().english()
        try {
            harness.settings.setCardsEnabled(false)
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val ref = harness.openProposalRef()

            // No fireEnd/fireDrained: the question is still playing when "ja" lands.
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$ref"}""") }
            harness.port.say("yes")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
            assertEquals(
                "Lunch with Jan",
                harness.ports.calendarPort.createdDrafts.single().second.title,
            )
        } finally {
            harness.close()
        }
    }

    @Suppress("LongMethod") // D6 slow-write scenario: gate, proposal, tool and both settlement checks in one drive
    @Test
    fun `D6 slow write answers pending in Dutch once then reports the failure once`() = runTest {
        val harness = P2Harness().dutch()
        try {
            val clock = FakeClock(startMs = 1_000_000L)
            val gate = SensitiveActionGate(PresentationLog(clock::nowMs), clock::nowMs)
            val handlerGate = CompletableDeferred<ProposalExecutionResult>()
            val handler = object : ProposalHandler {
                override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE

                override suspend fun execute(
                    proposal: com.bydmate.app.assistant.safety.Proposal,
                ): ProposalExecutionResult = handlerGate.await()
            }
            val tool = ConfirmTool(
                fakeWriteRunner(
                    ProposalHandlers(setOf(handler)),
                    settings = harness.settings,
                    stage = harness.stage,
                    engine = dagger.Lazy { harness.engine },
                    bridge = dagger.Lazy { harness.bridge },
                    scope = harness.scope,
                    io = Dispatchers.Unconfined,
                ),
            )
            val decision = gate.check(
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite("k1"),
                GateContext(origin = ActionOrigin.VOICE, turnId = 1L),
            )
            assertTrue(decision is GateDecision.ConfirmationRequired)
            val proposal = (decision as GateDecision.ConfirmationRequired).proposal
            gate.registry.register(
                proposal,
                "Send to Anna",
                """{"text":"hi"}""",
                clock.nowMs(),
                listeningWindowEndMs = clock.nowMs() + 15_000L,
            )
            val context = ToolContext(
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

            val result = tool.execute(validatedArgs(tool, """{"proposal":"x1"}"""), context)

            assertEquals("pending", result.status)
            assertEquals(ProposalState.SENDING, gate.registry.byRef("x1")!!.state)
            val pendingPhrase = com.bydmate.app.assistant.stage.PhraseCatalog().writePending(VoiceLanguage.NL)
            assertEquals(
                "the pending phrase is spoken exactly once: ${harness.speech.allTexts()}",
                1,
                harness.speech.allTexts().count { it == pendingPhrase },
            )
            // The pending phrase played out before the phone answers.
            harness.speech.lastHandle().fireStart(0)
            harness.speech.lastHandle().fireDrained()

            handlerGate.complete(ProposalExecutionResult.failed("phone unavailable"))
            val failedPhrase = com.bydmate.app.assistant.stage.PhraseCatalog().writeFailed(VoiceLanguage.NL)
            P2Harness.awaitTrue { harness.speech.allTexts().any { it == failedPhrase } }
            assertEquals(ProposalState.FAILED, gate.registry.byRef("x1")!!.state)
            assertEquals("the failure is spoken once", 1, harness.speech.allTexts().count { it == failedPhrase })
            assertEquals(
                "the pending phrase is never repeated after settlement",
                1,
                harness.speech.allTexts().count { it == pendingPhrase },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `D8 offering an app proposal does not supersede the open driver question`() {
        val harness = P2Harness().english()
        try {
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val gate = harness.conversation().gate
            val driverProposal = gate.proposals().single()
            val driverRef = driverProposal.ref ?: error("no driver proposal ref")

            // The production app-offer path (RunningLateMonitor.registerMessageProposal: staged
            // with CARD_ACTION for the upcoming turn, then offerFromApp). gate.check(SYSTEM) is
            // denied by design. While the driver's question is waiting, offerFromApp queues the
            // offer and registers nothing (D-8) — a direct registry.register here would make the
            // app proposal the latest unresolved one, and the driver's later confirm would then
            // be refused as superseded (AV-17 (c)) even though its state stayed SHOWN.
            val decision = gate.check(
                SensitiveActionKind.MESSAGE_WRITE,
                ActionTarget.MessageWrite("app-k"),
                GateContext(origin = ActionOrigin.CARD_ACTION, turnId = driverProposal.turnId + 1),
            )
            assertTrue(decision is GateDecision.ConfirmationRequired)
            val appProposal = (decision as GateDecision.ConfirmationRequired).proposal
            val offer = gate.registry.offerFromApp(
                appProposal,
                "Send the running-late message to Jan",
                """{"text":"running late"}""",
                harness.mono.nowMs(),
                listeningWindowEndMs = harness.mono.nowMs() + 60_000L,
            )
            assertEquals(
                "the app offer waits behind the open driver question and registers nothing",
                AppOfferResult.Queued,
                offer,
            )

            assertEquals(
                "the driver proposal stays open and shown",
                ProposalState.SHOWN,
                gate.registry.byRef(driverRef)!!.state,
            )

            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$driverRef"}""") }
            harness.port.say("ja")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }

            val appRecord = gate.proposals().single { it.id == appProposal.id }
            assertTrue(
                "the unpresented app proposal is neither done nor cancelled: ${appRecord.state}",
                appRecord.state == ProposalState.STAGED || appRecord.state == ProposalState.SHOWN,
            )
            assertEquals(
                "the app proposal was never presented over the driver's question",
                null,
                appRecord.ref,
            )
        } finally {
            harness.close()
        }
    }

    // HAR-07 monitor-level (F6): a driver proposal is open, the real RunningLateMonitor
    // ticks with a running-late condition, its offer must queue behind the driver's
    // question (no late speech, no presented app proposal, attempt released); the
    // driver's spoken "ja" executes the driver's calendar proposal; the next tick then
    // offers the running-late message.
    @Suppress("LongMethod") // monitor-level HAR-07 drive: driver proposal, monitor ticks, confirm, re-offer
    @Test
    fun `HAR-07 running-late monitor queues behind the open driver proposal then offers after ja`() = runTest {
        val harness = P2Harness().english()
        try {
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveLate(true)
                setProactiveLateMin(5)
            }
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val conversation = harness.conversation()
            p13Contact(conversation.entityStore, "Jan", listOf("+31612345678"))
            val event = p13Event(
                store = conversation.entityStore,
                startMs = p13At(9, 30),
                endMs = p13At(10, 30),
                organizerName = "Jan",
                organizerIsDriver = false,
            )
            val navStore = NavigationStateStore()
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = "Dentist Practice 1",
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    destinationLat = event.lat,
                    destinationLon = event.lon,
                    sourceRef = eventKey(event),
                ),
            )
            val linkMessages = P13LinkMessagesHandle().apply {
                routesResult = LinkResult.Ok(
                    listOf(
                        PhoneRoute(
                            threadId = "thread-9",
                            app = "whatsapp",
                            appLabel = "WhatsApp",
                            kind = PhoneRouteKind.SAVED,
                            match = PhoneRouteMatch.NAME,
                            ageMin = 12,
                        ),
                    ),
                )
            }
            val initiativeEngine = voiceInitiativeEngine(harness, signals)
            val monitor = RunningLateMonitor(
                settings = settings,
                initiativeEngine = initiativeEngine,
                feed = P13FeedHandle().feed,
                signals = signals,
                calendarService = p13CalendarService(events = { listOf(event) }),
                navStore = navStore,
                travelTime = P13TravelTimePort(),
                conversationStore = harness.store,
                linkMessages = linkMessages.source,
                linkContacts = P13LinkContactsHandle().source,
                clock = { P13_T0 },
                phrases = com.bydmate.app.assistant.stage.PhraseCatalog(),
                zone = { P13_ZONE },
                navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
            )
            initiativeEngine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
            monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))

            // The driver opens a calendar confirmation question first.
            harness.llm.enqueue {
                toolCall(
                    "calendar_change",
                    """{"action":"create","title":"Lunch with Jan","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}""",
                )
            }
            harness.llm.enqueueText("Add lunch with Jan on Tuesday at twelve?")
            harness.port.say("Add a lunch with Jan on Tuesday at twelve")
            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Add lunch with Jan") } }
            val gate = conversation.gate
            val driverProposal = gate.proposals().single()
            val driverRef = driverProposal.ref ?: error("no driver proposal ref")
            assertEquals(ProposalState.SHOWN, driverProposal.state)

            // The monitor ticks with a running-late condition: its offer must queue.
            monitor.onTick(
                p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)),
            )
            pumpEngine(initiativeEngine)
            assertTrue(
                "the monitor must not speak over the open driver question: ${harness.speech.allTexts()}",
                harness.speech.allTexts().none { it.contains("running late") },
            )
            assertEquals(
                "the driver proposal stays open and shown",
                ProposalState.SHOWN,
                gate.registry.byRef(driverRef)!!.state,
            )
            assertTrue(
                "no app message proposal may be presented over the driver question",
                gate.proposals().none { it.action == SensitiveActionKind.MESSAGE_WRITE && it.ref != null },
            )

            // The driver's "ja" executes the driver's proposal, not the monitor's message.
            awaitQuestionWindow(harness)
            harness.llm.enqueue { toolCall("confirm", """{"proposal":"$driverRef"}""") }
            harness.port.say("yes")
            P2Harness.awaitTrue { harness.ports.calendarPort.createdDrafts.isNotEmpty() }
            assertTrue("no running-late message was sent", linkMessages.replies.isEmpty())

            // The next tick (attempt was released, not consumed) offers the late message.
            monitor.onTick(
                p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)),
            )
            pumpEngine(initiativeEngine)
            assertTrue(
                "the running-late offer is spoken on the next tick: ${harness.speech.allTexts()}",
                harness.speech.allTexts().any { it.contains("Send Jan a message that you're running late?") },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `S71 link down message send writes nothing and names the failure`() {
        val harness = P2Harness().english()
        try {
            harness.ports.v3State.linkConnected = false
            harness.llm.enqueue { toolCall("send_message", """{"to":"Anna","text":"On my way"}""") }
            harness.llm.enqueueText("The phone isn't connected.")
            harness.port.say("Message Anna that I'm on my way")

            P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("isn't connected") } }
            assertTrue("no reply was written", harness.ports.v3State.replies.isEmpty())
            assertTrue("no SMS was written", harness.ports.v3State.smsSends.isEmpty())
            val request = harness.lastRequestText()
            assertTrue(
                "the failure reached the model (not a bare timeout): $request",
                request.contains("phone_unavailable") || request.contains("PHONE_UNAVAILABLE") ||
                    request.contains("unavailable"),
            )
        } finally {
            harness.close()
        }
    }

    @Suppress("LongMethod") // TST-12 golden wiring: monitor, engine, bridge and real handler in one drive
    @Test
    fun `TST12 S62 running late yes sends through the real message proposal handler`() = runTest {
        val harness = P2Harness()
        harness.bridge.attachSession(harness.port)
        try {
            val settings = p13Settings().apply {
                setVoiceLanguage(VoiceLanguage.EN)
                setProactiveLate(true)
                setProactiveLateMin(5)
            }
            val signals = FakeCarSignals().apply { powered(P13_T0) }
            val conversation = harness.conversation()
            p13Contact(conversation.entityStore, "Jan", listOf("+31612345678"))
            val event = p13Event(
                store = conversation.entityStore,
                startMs = p13At(9, 30),
                endMs = p13At(10, 30),
                organizerName = "Jan",
                organizerIsDriver = false,
            )
            val navStore = NavigationStateStore()
            navStore.set(
                NavigationStateStore.Route(
                    providerId = "assistant",
                    destination = "Dentist Practice 1",
                    waypoints = emptyList(),
                    startedAtMs = P13_T0,
                    destinationLat = event.lat,
                    destinationLon = event.lon,
                    sourceRef = eventKey(event),
                ),
            )
            val linkMessages = P13LinkMessagesHandle().apply {
                routesResult = LinkResult.Ok(
                    listOf(
                        PhoneRoute(
                            threadId = "thread-9",
                            app = "whatsapp",
                            appLabel = "WhatsApp",
                            kind = PhoneRouteKind.SAVED,
                            match = PhoneRouteMatch.NAME,
                            ageMin = 12,
                        ),
                    ),
                )
            }
            val initiativeEngine = voiceInitiativeEngine(harness, signals)
            val monitor = RunningLateMonitor(
                settings = settings,
                initiativeEngine = initiativeEngine,
                feed = P13FeedHandle().feed,
                signals = signals,
                calendarService = p13CalendarService(events = { listOf(event) }),
                navStore = navStore,
                travelTime = P13TravelTimePort(),
                conversationStore = harness.store,
                linkMessages = linkMessages.source,
                linkContacts = P13LinkContactsHandle().source,
                clock = { P13_T0 },
                phrases = com.bydmate.app.assistant.stage.PhraseCatalog(),
                zone = { P13_ZONE },
                navSnapshot = { com.bydmate.app.navdata.NavGuidanceHub.Snapshot() },
            )
            initiativeEngine.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))
            monitor.onSignalEvent(CarSignalEvent.Start(P13_T0, firstDriveOfDay = false))

            monitor.onTick(
                p13Tick(nav = NavSignals(guidanceActive = true, destination = "Dentist Practice 1", etaSeconds = 2400)),
            )
            pumpEngine(initiativeEngine)
            assertTrue(
                "the late offer is spoken: ${harness.speech.allTexts()}",
                harness.speech.allTexts().any { it.contains("Send Jan a message that you're running late?") },
            )
            awaitQuestionWindow(harness)

            val proposal = conversation.gate.proposals().single { it.ref == "x1" }
            val presentedTurnId = proposal.presentedTurnId!!
            val realHandler = MessageProposalHandler(
                messages = mockk<MessagesPort>(relaxed = true),
                linkMessages = linkMessages.source,
                linkSms = mockk<LinkSmsSource>(relaxed = true),
                settings = harness.settings,
                stage = harness.stage,
                engine = Provider { harness.engine },
            )
            val tool = ConfirmTool(
                fakeWriteRunner(
                    ProposalHandlers(setOf(realHandler)),
                    settings = harness.settings,
                    stage = harness.stage,
                    engine = dagger.Lazy { harness.engine },
                    bridge = dagger.Lazy { harness.bridge },
                    scope = harness.scope,
                ),
            )
            // The driver's "yes" starts the turn that runs confirm: it ends the answer window,
            // so the handler's phrase has no question to wait behind.
            harness.stage.onUserUtterance("yes")
            harness.stage.onTurnStarted(com.bydmate.app.assistant.core.TurnOrigin.VOICE)
            val result = tool.execute(
                validatedArgs(tool, """{"proposal":"x1"}"""),
                ToolContext(
                    origin = ToolOrigin.VOICE,
                    turnId = (presentedTurnId + 1).toString(),
                    attachments = mapOf(
                        CapabilityScope.ATTACHMENT_KEY to CapabilityScope(
                            turnId = presentedTurnId + 1,
                            entities = EntityStore(),
                            gate = conversation.gate,
                            memoryGuard = MemoryWriteGuard(),
                        ),
                    ),
                ),
            )
            assertTrue("confirm after yes succeeds through the real handler: $result", result.ok)
            assertEquals("done", result.status)
            val reply = linkMessages.replies.single()
            assertEquals("thread-9", reply.second)
            val expectedText = JSONObject(proposal.normalizedArguments.orEmpty()).optString("text")
            assertTrue("the registered late text was sent: ${reply.third}", reply.third == expectedText || reply.third.contains("late"))
            assertTrue(
                "the real handler spoke Sent.: ${harness.speech.allTexts()}",
                harness.speech.allTexts().contains("Sent."),
            )
        } finally {
            harness.close()
        }
    }
}
