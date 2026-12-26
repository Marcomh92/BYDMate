package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.safety.ProposalState
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.testkit.P2Harness
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P2-U4: [CardActionRunner] entity/list/info/confirmation taps (Section 4.11).
 *
 * Adversary angles: a canned confirmation silently starting a model turn, a warning being
 * dressed up as success, a second tap racing the first, a late tap double-dialing, a stale
 * confirmation executing after expiry, and a vehicle command running without the gate.
 */
@Suppress("LargeClass") // one tap scenario per card kind over the shared P2Harness
class CardActionRunnerTest {

    private enum class NavStatus { STARTED, STOP_ADDED, MULTIPLE, PREVIEW_SHOWN }

    private enum class ReminderStatus { DONE }

    private enum class PendingStatus { NEEDS_CONFIRMATION }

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
        ref: com.bydmate.app.assistant.entities.EntityRef,
        buttons: List<EntityCardButton>,
    ) = EntityCard(
        id = id,
        subject = EntityCardSubject.PLACE,
        ref = ref,
        title = "Albert Heijn Damrak",
        buttons = buttons,
    )

    /** Drives a by-name `call` turn to a shown two-number confirmation card and returns it. */
    private fun showAnnaConfirmation(): ConfirmationCard {
        harness.llm.enqueue {
            toolCall("call", """{"name":"Anna de Vries"}""")
        }
        harness.llm.enqueueText("Shall I call Anna de Vries?")
        harness.port.say("Call Anna de Vries.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue {
            harness.surface.shownCards.any { it is ConfirmationCard }
        }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        val proposal = harness.conversation().gate.proposals().single()
        assertEquals(ProposalState.SHOWN, proposal.state)
        harness.speech.lastHandle().fireEnd(0)
        return card
    }

    /** Like [showAnnaConfirmation] but drained, so the CARD listening window is open. */
    private fun showAnnaConfirmationDrained(): ConfirmationCard {
        val card = showAnnaConfirmation()
        harness.speech.lastHandle().fireDrained()
        assertTrue(
            "the CARD window is open before the tap",
            harness.port.listeningOutputs.any {
                it is ListeningOutput.Listen && it.mode == com.bydmate.app.assistant.stage.ListeningMode.CARD
            },
        )
        return card
    }

    /** Drives a by-ref `call` turn for a single-number contact to its confirmation card. */
    private fun showSingleNumberConfirmation(name: String, rawNumber: String): ConfirmationCard {
        val ref = harness.seedContact(
            name,
            listOf(com.bydmate.app.assistant.entities.Entity.ContactNumber("mobile", rawNumber)),
        )
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}"}""")
        }
        harness.llm.enqueueText("Shall I call $name?")
        harness.port.say("Call $name.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        return card
    }

    /** Puts [card] on screen without any turn, so no conversation is created by it. */
    private fun putOnScreen(target: P2Harness, card: CardSpec) {
        assertTrue(target.stage.showHeldCard(card))
        assertEquals(card.id, target.stage.visibleCard()?.id)
    }

    @Test
    fun `entity button tap has closed the card when the tool runs, on success and on failure`() {
        listOf(null, RouteLaunchFailure.LAUNCH_FAILED).forEach { failure ->
            val target = P2Harness()
            try {
                target.bridge.attachSession(target.port)
                val ref = target.seedPlace("Albert Heijn Damrak", phone = null)
                val button = EntityCardButton("Navigate", CardAction.Navigate(ref))
                val card = entityCard("k1", ref, listOf(button))
                putOnScreen(target, card)
                var hiddenAtLaunch: List<Pair<String, CardHideReason>>? = null
                target.ports.routeLauncher.failure = failure
                target.ports.routeLauncher.onLaunch = { hiddenAtLaunch = target.surface.hidden.toList() }
                target.llm.enqueueText("I could not start the route.")

                target.runner.onEntityButtonTapped(card, button)

                P2Harness.awaitTrue { hiddenAtLaunch != null }
                assertEquals("failure=$failure", listOf("k1" to CardHideReason.ACTION), hiddenAtLaunch)
            } finally {
                target.close()
            }
        }
    }

    @Test
    fun `entity button tap without a live conversation still closes the card and runs nothing`() {
        val ref = com.bydmate.app.assistant.entities.EntityRef.of(
            com.bydmate.app.assistant.entities.EntityKind.PLACE,
            1,
        )
        val button = EntityCardButton("Navigate", CardAction.Navigate(ref))
        val card = entityCard("k1", ref, listOf(button))
        putOnScreen(harness, card)

        harness.runner.onEntityButtonTapped(card, button)

        assertEquals(listOf("k1" to CardHideReason.ACTION), harness.surface.hidden.toList())
        assertTrue(harness.ports.routeLauncher.launches.isEmpty())
        assertEquals(0, harness.llm.requestCount)
    }

    @Test
    fun `info say button has closed the card when its turn starts`() {
        val card = InfoCard("k1", "Battery", buttons = listOf(InfoCardButton("Details", "Tell me more")))
        putOnScreen(harness, card)
        var hiddenAtRequest: List<Pair<String, CardHideReason>>? = null
        harness.llm.onExhausted = {
            hiddenAtRequest = harness.surface.hidden.toList()
            com.bydmate.app.assistant.testkit.ScriptedResponse.text("OK.")
        }

        harness.runner.onInfoButtonTapped(card, card.buttons.single())

        P2Harness.awaitTrue { hiddenAtRequest != null }
        assertEquals(listOf("k1" to CardHideReason.ACTION), hiddenAtRequest)
    }

    @Test
    fun `pause toggle and image viewer hold the card without interrupting the speaking reply`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        harness.llm.enqueue {
            text("Here is the place.")
            toolCall("show_card", """{"ref":"${ref.value}"}""")
        }
        harness.port.say("Show Albert Heijn.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }
        val card = harness.surface.shownCards.filterIsInstance<EntityCard>().single()
        val stopsBefore = harness.speech.stopCalls

        harness.runner.onPauseToggled(card, true)
        assertTrue(harness.surface.countdowns.last().second.pausedByDriver)
        harness.runner.onImageViewerChanged(card, true)
        harness.runner.onPauseToggled(card, false)

        assertTrue("the open viewer still holds", harness.surface.countdowns.last().second.paused)
        assertEquals(stopsBefore, harness.speech.stopCalls)
        assertTrue(harness.stage.drainEvents().isEmpty())
    }

    @Test
    fun `pause toggle and image viewer are not refused while a tap is in flight`() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowNavigate = fakeTool("navigate", schema = ToolSchema { string("to") }) {
            handler = { _, _ ->
                entered.complete(Unit)
                release.await()
                ToolResult.ok(NavStatus.STARTED)
            }
        }
        val slow = P2Harness(navigateTool = slowNavigate)
        try {
            slow.bridge.attachSession(slow.port)
            val ref = slow.seedPlace("Albert Heijn Damrak", phone = null)
            val button = EntityCardButton("Navigate", CardAction.Navigate(ref))
            slow.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)
            P2Harness.awaitTrue { entered.isCompleted }
            val info = InfoCard("k2", "Battery")
            putOnScreen(slow, info)

            slow.runner.onPauseToggled(info, true)
            assertTrue(slow.surface.countdowns.last().second.pausedByDriver)
            slow.runner.onImageViewerChanged(info, true)

            assertEquals(0, slow.port.tapIgnoredCount)
            release.complete(Unit)
        } finally {
            slow.close()
        }
    }

    @Test
    fun `reminder button success closes the voice session and starts no model turn`() {
        val reminders = fakeTool(
            "reminders",
            schema = ToolSchema {
                string("action")
                string("ref")
            },
        ) {
            handler = { _, _ -> ToolResult.ok(ReminderStatus.DONE) }
        }
        val target = P2Harness(replacedTools = listOf(reminders))
        try {
            target.bridge.attachSession(target.port)
            target.conversation()
            val ref = com.bydmate.app.assistant.entities.EntityRef.of(
                com.bydmate.app.assistant.entities.EntityKind.REMINDER,
                1,
            )
            val button = EntityCardButton("Done", CardAction.Reminder(ref, ReminderAction.DONE))

            target.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

            P2Harness.awaitTrue { target.port.listeningOutputs.any { it is ListeningOutput.Close } }
            assertTrue(reminders.wasExecuted)
            assertEquals(0, target.llm.requestCount)
        } finally {
            target.close()
        }
    }

    @Test
    fun `call returning ok without starting gets a CARD_ACTION turn and no announcement`() {
        val call = fakeTool("call", schema = ToolSchema { string("ref") }) {
            handler = { _, _ -> ToolResult.ok(PendingStatus.NEEDS_CONFIRMATION) }
        }
        val target = P2Harness(replacedTools = listOf(call))
        try {
            target.bridge.attachSession(target.port)
            val ref = target.seedPlace("Albert Heijn Damrak", phone = "+31 20 555 0102")
            val button = EntityCardButton("Call", CardAction.Call(ref))
            target.llm.enqueueText("Please confirm the call.")

            target.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

            P2Harness.awaitTrue { target.llm.requestCount > 0 }
            assertTrue(target.lastRequestText().contains("driver_action"))
            assertTrue(target.lastRequestText().contains("failed: needs_confirmation"))
            assertTrue(target.dialerRequests.isEmpty())
            assertFalse(target.speech.allTexts().any { it.contains("Calling") })
        } finally {
            target.close()
        }
    }

    @Test
    fun `navigate button success speaks canned confirmation, queues event and starts no model turn`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = "+31 20 555 0102")
        val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
        val requestsBefore = harness.llm.requestCount

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Route started") }
        }
        assertEquals("canned success must not start a model turn", requestsBefore, harness.llm.requestCount)
        assertTrue(harness.ports.routeLauncher.launches.isNotEmpty())

        harness.llm.enqueueText("Anything else?")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        assertTrue(
            harness.lastRequestText().contains("""card k1 button "Navigate": started"""),
        )
    }

    @Test
    fun `add stop button success speaks Stop added and queues stop_added event`() {
        harness.ports.routeLauncher.activeRoute = true
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val button = EntityCardButton("Add stop", CardAction.Navigate(ref, addStop = true))

        val requestsBefore = harness.llm.requestCount
        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue { harness.speech.allTexts().any { it.contains("Stop added") } }
        assertEquals("canned success must not start a model turn", requestsBefore, harness.llm.requestCount)
        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains("""card k1 button "Add stop": stop_added"""),
        )
    }

    @Test
    fun `navigate button failure starts a CARD_ACTION turn with driver_action and keeps no canned speech`() {
        harness.ports.routeLauncher.failure = RouteLaunchFailure.LAUNCH_FAILED
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
        harness.llm.enqueueText("I could not start the route.")

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        val text = harness.lastRequestText()
        assertTrue(text.contains("driver_action"))
        assertTrue(text.contains("failed:"))
        assertFalse(
            "a failure must not speak the success canned line",
            harness.speech.allTexts().any { it.contains("Route started") },
        )
        assertTrue(harness.speech.allTexts().contains("I could not start the route."))
    }

    @Test
    fun `navigate warning range_ok false starts a CARD_ACTION turn instead of the canned confirmation`() {
        val warnTool = fakeTool(
            "navigate",
            schema = ToolSchema {
                string("to")
                string("mode")
            },
        ) {
            handler = { _, _ ->
                ToolResult.ok(NavStatus.STARTED, "eta_min" to 6, "range_ok" to false)
            }
        }
        val warnHarness = P2Harness(navigateTool = warnTool)
        try {
            warnHarness.bridge.attachSession(warnHarness.port)
            val ref = warnHarness.seedPlace("Albert Heijn Damrak", phone = null)
            val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
            warnHarness.llm.enqueueText("The route is started, but it is out of range.")

            warnHarness.runner.onEntityButtonTapped(
                EntityCard("k1", EntityCardSubject.PLACE, ref, "Albert Heijn Damrak", buttons = listOf(button)),
                button,
            )

            P2Harness.awaitTrue { warnHarness.llm.requestCount > 0 }
            val text = warnHarness.lastRequestText()
            assertTrue(text.contains("driver_action"))
            assertTrue(text.contains("warnings:"))
            assertTrue(text.contains("range_ok:false"))
            assertFalse(
                warnHarness.speech.allTexts().any { it.contains("Route started") },
            )
        } finally {
            warnHarness.close()
        }
    }

    @Test
    fun `navigate tap returning multiple speaks the multiple-matches feedback and starts no model turn`() {
        val multipleTool = fakeTool(
            "navigate",
            schema = ToolSchema {
                string("to")
                string("mode")
            },
        ) {
            handler = { _, _ -> ToolResult.ok(NavStatus.MULTIPLE) }
        }
        val multipleHarness = P2Harness(navigateTool = multipleTool)
        try {
            multipleHarness.bridge.attachSession(multipleHarness.port)
            val ref = multipleHarness.seedPlace("Albert Heijn Damrak", phone = null)
            val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)

            multipleHarness.runner.onEntityButtonTapped(
                EntityCard("k1", EntityCardSubject.PLACE, ref, "Albert Heijn Damrak", buttons = listOf(button)),
                button,
            )

            P2Harness.awaitTrue {
                multipleHarness.speech.allTexts().any { it.contains("Several places match") }
            }
            assertEquals("canned feedback must not start a model turn", 0, multipleHarness.llm.requestCount)
            assertFalse(
                "multiple is not a started route",
                multipleHarness.speech.allTexts().any { it.contains("Route started") },
            )
        } finally {
            multipleHarness.close()
        }
    }

    @Test
    fun `navigate tap returning preview_shown speaks the preview feedback and starts no model turn`() {
        val previewTool = fakeTool(
            "navigate",
            schema = ToolSchema {
                string("to")
                string("mode")
            },
        ) {
            handler = { _, _ -> ToolResult.ok(NavStatus.PREVIEW_SHOWN) }
        }
        val previewHarness = P2Harness(navigateTool = previewTool)
        try {
            previewHarness.bridge.attachSession(previewHarness.port)
            val ref = previewHarness.seedPlace("Albert Heijn Damrak", phone = null)
            val button = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)

            previewHarness.runner.onEntityButtonTapped(
                EntityCard("k1", EntityCardSubject.PLACE, ref, "Albert Heijn Damrak", buttons = listOf(button)),
                button,
            )

            P2Harness.awaitTrue {
                previewHarness.speech.allTexts().any { it.contains("Route shown on the map") }
            }
            assertEquals("canned feedback must not start a model turn", 0, previewHarness.llm.requestCount)
            assertFalse(
                "preview is not a started route",
                previewHarness.speech.allTexts().any { it.contains("Route started") },
            )
        } finally {
            previewHarness.close()
        }
    }

    @Test
    fun `call button on a place with phone announces, dials at announcement end and starts no model turn`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = "+31 20 555 0102")
        val button = EntityCardButton("Call", CardAction.Call(ref))

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Albert Heijn Damrak") }
        }
        assertEquals(0, harness.llm.requestCount)
        assertTrue("the runner must not dial the port directly", harness.ports.dialer.dialedNumbers.isEmpty())

        harness.speech.lastHandle().fireEnd(0)

        assertEquals(1, harness.dialerRequests.size)
        // The dial request carries the raw stored number; the dialer boundary derives the dial string.
        assertEquals("+31 20 555 0102", harness.dialerRequests.single().number)
        assertEquals("Albert Heijn Damrak", harness.dialerRequests.single().name)
        assertEquals(DialMode.CALL, harness.dialerRequests.single().mode)

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(harness.lastRequestText().contains("""card k1 button "Call": calling"""))
    }

    @Test
    fun `call button on a place without phone starts a failure turn`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val button = EntityCardButton("Call", CardAction.Call(ref))
        harness.llm.enqueueText("That place has no phone number.")

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(harness.lastRequestText().contains("driver_action"))
        assertTrue(harness.lastRequestText().contains("failed:"))
        assertTrue(harness.dialerRequests.isEmpty())
    }

    @Test
    fun `a second tap while one is in flight is ignored with an earcon and runs nothing`() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowNavigate = fakeTool(
            "navigate",
            schema = ToolSchema {
                string("to")
                string("mode")
            },
        ) {
            handler = { _, _ ->
                entered.complete(Unit)
                release.await()
                ToolResult.ok(NavStatus.STARTED, "eta_min" to 6)
            }
        }
        val slowHarness = P2Harness(navigateTool = slowNavigate)
        try {
            slowHarness.bridge.attachSession(slowHarness.port)
            val ref = slowHarness.seedPlace("Albert Heijn Damrak", phone = null)
            val navButton = EntityCardButton("Navigate", CardAction.Navigate(ref), primary = true)
            val card = EntityCard(
                "k1", EntityCardSubject.PLACE, ref, "Albert Heijn Damrak", buttons = listOf(navButton),
            )

            slowHarness.runner.onEntityButtonTapped(card, navButton)
            P2Harness.awaitTrue { entered.isCompleted }

            val info = InfoCard("k2", "Battery", buttons = listOf(InfoCardButton("Details", "Tell me about the battery")))
            slowHarness.runner.onInfoButtonTapped(info, info.buttons.single())

            assertEquals(1, slowHarness.port.tapIgnoredCount)
            assertEquals(0, slowHarness.llm.requestCount)

            release.complete(Unit)
            P2Harness.awaitTrue {
                slowHarness.speech.allTexts().any { it.contains("Route started") }
            }
        } finally {
            slowHarness.close()
        }
    }

    @Test
    fun `list ref row tap hides the list as picked and sends a CARD_TAP pick with ref and label`() {
        val p1 = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val p2 = harness.seedPlace("Albert Heijn Centraal", phone = null)
        harness.llm.enqueue {
            text("Which one?")
            toolCall("show_list", """{"title":"Which one?","refs":["${p1.value}","${p2.value}"]}""")
        }
        harness.port.say("Find an Albert Heijn.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }
        val list = harness.surface.shownCards.filterIsInstance<ListCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        harness.llm.enqueueText("You picked Albert Heijn Damrak.")

        val row = list.rows.filterIsInstance<ListCardRow.Ref>().first { it.ref == p1 }
        val requestsBefore = harness.llm.requestCount
        harness.runner.onListRowTapped(list, row)

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        val text = harness.lastRequestText()
        assertTrue(text.contains("driver_pick"))
        assertTrue(text.contains(p1.value))
        assertTrue(text.contains("Albert Heijn Damrak"))
        assertTrue(
            harness.surface.hidden.any { (id, reason) -> id == list.id && reason == CardHideReason.PICKED },
        )
        // Absence checked on the current user message only: history keeps earlier event lines.
        assertFalse(
            "a pick is the turn itself, no closed-by-driver event",
            harness.llm.lastRequest().messages.last().toString().contains("closed by the driver"),
        )
    }

    @Test
    fun `list option row tap sends a CARD_TAP pick with the option text`() {
        harness.llm.enqueue {
            text("Pick one.")
            toolCall("show_list", """{"title":"Pick one","options":["Alpha","Beta"]}""")
        }
        harness.port.say("Choose something.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ListCard } }
        val list = harness.surface.shownCards.filterIsInstance<ListCard>().single()
        harness.llm.enqueueText("You picked Alpha.")

        val row = list.rows.filterIsInstance<ListCardRow.Option>().first { it.text == "Alpha" }
        val requestsBefore = harness.llm.requestCount
        harness.runner.onListRowTapped(list, row)

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        val text = harness.lastRequestText()
        assertTrue(text.contains("driver_pick"))
        assertTrue(text.contains("Alpha"))
    }

    @Test
    fun `info card say button sends its say text as a CARD_TAP turn`() {
        harness.llm.enqueue {
            toolCall(
                "show_info",
                """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%"}],"buttons":[{"label":"Details","say":"Tell me more about the battery"}]}""",
            )
        }
        harness.llm.enqueueText("Battery at 78 percent.")
        harness.port.say("How is the battery?")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is InfoCard } }
        val info = harness.surface.shownCards.filterIsInstance<InfoCard>().single()
        harness.llm.enqueueText("The battery is at 78 percent.")
        val requestsBefore = harness.llm.requestCount

        harness.runner.onInfoButtonTapped(info, info.buttons.single { it.label == "Details" })

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        assertTrue(harness.lastRequestText().contains("Tell me more about the battery"))
    }

    @Test
    fun `closing an entity card by the driver queues the closed-by-driver event`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = null)
        val card = entityCard("k1", ref, emptyList())
        // Show the card through a TTS-off turn so the runner close targets a visible card.
        harness.speech.enabled = false
        harness.llm.enqueue {
            text("Here is the place.")
            toolCall("show_card", """{"ref":"${ref.value}"}""")
        }
        harness.port.say("Show Albert Heijn.")
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is EntityCard } }
        val shown = harness.surface.shownCards.filterIsInstance<EntityCard>().single()
        harness.llm.enqueueText("OK.")
        val requestsBefore = harness.llm.requestCount

        harness.runner.onCloseTapped(shown)

        assertTrue(
            harness.surface.hidden.any { (id, reason) -> id == shown.id && reason == CardHideReason.CLOSED_BY_DRIVER },
        )
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        assertTrue(harness.lastRequestText().contains("closed by the driver"))
    }

    @Test
    fun `confirmation number tap preflights, announces, dials once at announcement end and confirms the gate`() {
        val card = showAnnaConfirmation()
        val work = card.buttons.single { it.label == "Call work" }

        harness.runner.onConfirmationButtonTapped(card, work)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        // The confirmation hop passes the raw stored number, never a dialableNumber-stripped form.
        assertEquals(listOf("+31 20 555 1170"), harness.ports.dialer.preflightedNumbers.toList())
        assertTrue("the runner schedules the dial through the Stage", harness.ports.dialer.dialedNumbers.isEmpty())

        harness.speech.lastHandle().fireEnd(0)

        assertEquals(1, harness.dialerRequests.size)
        assertEquals("+31 20 555 1170", harness.dialerRequests.single().number)
        assertEquals("work", harness.dialerRequests.single().label)
        assertEquals(DialMode.CALL, harness.dialerRequests.single().mode)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
        assertTrue(
            harness.surface.hidden.any { (id, reason) -> id == card.id && reason == CardHideReason.CLOSED },
        )

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(harness.lastRequestText().contains("""card ${card.id} button "Call work": calling"""))

        // Late tap after confirm: no second preflight, no second dial.
        harness.runner.onConfirmationButtonTapped(card, work)
        // The confirmation hop passes the raw stored number, never a dialableNumber-stripped form.
        assertEquals(listOf("+31 20 555 1170"), harness.ports.dialer.preflightedNumbers.toList())
        assertEquals(1, harness.dialerRequests.size)
    }

    @Test
    fun `confirmation cancel tap cancels the gate proposal and queues the cancelled event without dialing`() {
        val card = showAnnaConfirmation()
        val cancel = card.buttons.single { it.label == "Cancel" }

        harness.runner.onConfirmationButtonTapped(card, cancel)

        assertEquals(
            ProposalState.CANCELLED,
            harness.conversation().gate.proposals().single().state,
        )
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains("confirmation for call Anna de Vries cancelled"),
        )
    }

    @Test
    fun `confirmation expiry expires the gate, queues the expired event and ignores a late tap`() {
        val card = showAnnaConfirmation()
        harness.speech.lastHandle().fireDrained()

        harness.advance(AssistantBudgets.answerWindowMs(AssistantBudgets.CARD_LISTEN_MS, longWait = true) - 1)
        assertTrue("the card may not expire inside its answer window", harness.surface.hidden.isEmpty())
        harness.advance(2)

        assertTrue(
            harness.surface.hidden.any { (id, reason) -> id == card.id && reason == CardHideReason.EXPIRED },
        )
        assertEquals(
            ProposalState.EXPIRED,
            harness.conversation().gate.proposals().single().state,
        )
        assertTrue(
            "expiry of the confirmation closes the CARD-window session",
            harness.port.listeningOutputs.any { it is ListeningOutput.Close },
        )

        val work = card.buttons.single { it.label == "Call work" }
        harness.runner.onConfirmationButtonTapped(card, work)
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains("confirmation for call Anna de Vries expired"),
        )
        assertFalse(harness.lastRequestText().contains("confirmation for call Anna de Vries cancelled"))
    }

    @Test
    fun `confirmation denied preflight reports the spoken failure event and closes the session once`() {
        harness.ports.dialer.preflightResult = DialPreflight.PermissionDenied
        val card = showAnnaConfirmation()
        val mobile = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, mobile)

        assertEquals(listOf("+31 6 1234 4821"), harness.ports.dialer.preflightedNumbers.toList())
        assertTrue(harness.dialerRequests.isEmpty())

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains("call to Anna de Vries failed: permission denied"),
        )
        assertTrue(
            harness.port.listeningOutputs.any { it is com.bydmate.app.assistant.stage.ListeningOutput.Close },
        )
        val closes = harness.port.listeningOutputs.count {
            it is com.bydmate.app.assistant.stage.ListeningOutput.Close
        }
        harness.bridge.closeVoiceSession()
        assertEquals(
            "closeVoiceSession dedupes while the session is already closed",
            closes,
            harness.port.listeningOutputs.count {
                it is com.bydmate.app.assistant.stage.ListeningOutput.Close
            },
        )
    }

    @Test
    fun `confirmation failed preflight reports the dial failed event`() {
        harness.ports.dialer.preflightResult = DialPreflight.Failed
        val card = showAnnaConfirmation()
        val mobile = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, mobile)

        assertEquals(listOf("+31 6 1234 4821"), harness.ports.dialer.preflightedNumbers.toList())
        assertTrue(harness.dialerRequests.isEmpty())

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains("call to Anna de Vries failed: dial failed"),
        )
    }

    @Test
    fun `confirmation close X cancels the gate exactly once and never dials`() {
        val card = showAnnaConfirmation()

        harness.runner.onCloseTapped(card)

        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())

        // A second close on the same card is a no-op: still exactly one cancelled line.
        harness.runner.onCloseTapped(card)
        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        val lastMessage = harness.llm.lastRequest().messages.last().toString()
        assertEquals(
            1,
            lastMessage.split("confirmation for call Anna de Vries cancelled").size - 1,
        )
    }

    @Test
    fun `vehicle confirmation tap runs vehicle_control and confirms the gate`() {
        harness.llm.enqueue {
            toolCall("vehicle_control", """{"command":"doors_unlock"}""")
        }
        harness.llm.enqueueText("Unlock the doors?")
        harness.port.say("Unlock the doors.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals("Confirm doors unlock?", card.title)
        val run = card.buttons.single { it.label == "Run" }

        harness.runner.onConfirmationButtonTapped(card, run)

        P2Harness.awaitTrue { harness.ports.vehicle.executedCommands.isNotEmpty() }
        assertEquals("doors_unlock" to null, harness.ports.vehicle.executedCommands.single())
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `sentry confirmation tap runs system_control through the vehicle path`() {
        harness.llm.enqueue {
            toolCall("system_control", """{"action":"sentry","value":"off"}""")
        }
        harness.llm.enqueueText("Turn Sentry off?")
        harness.port.say("Turn Sentry off.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        val run = card.buttons.single { it.label == "Run" }

        harness.runner.onConfirmationButtonTapped(card, run)

        P2Harness.awaitTrue { harness.ports.system.requests.isNotEmpty() }
        val request = harness.ports.system.requests.single()
        assertEquals("sentry", request.action)
        assertEquals("off", request.value)
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `forget-all confirmation tap erases memory and confirms the gate`() {
        harness.ports.memory.seedFact("m1", "Likes green tea.")
        harness.llm.enqueue {
            toolCall("forget", """{"all":true}""")
        }
        harness.llm.enqueueText("Erase all memory?")
        harness.port.say("Forget everything.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        assertEquals("Erase all memory?", card.title)
        val erase = card.buttons.single { it.label == "Erase" }

        harness.runner.onConfirmationButtonTapped(card, erase)

        P2Harness.awaitTrue { harness.ports.memory.factIds().isEmpty() }
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `confirmed vehicle command that fails in the retry starts a CARD_ACTION explanation turn`() {
        harness.llm.enqueue {
            toolCall("vehicle_control", """{"command":"doors_unlock"}""")
        }
        harness.llm.enqueueText("Unlock the doors?")
        harness.port.say("Unlock the doors.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        val run = card.buttons.single { it.label == "Run" }
        val requestsBefore = harness.llm.requestCount

        harness.ports.vehicle.executeFailure = PortFailure.TIMEOUT
        harness.llm.enqueueText("The doors did not unlock.")
        harness.runner.onConfirmationButtonTapped(card, run)

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        val text = harness.lastRequestText()
        assertTrue("CARD_ACTION explanation turn, was: $text", text.contains("driver_action"))
        assertTrue("failure reason reaches the model, was: $text", text.contains("failed:"))
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `confirm tap in the CARD window cancels without a tap-time Close, announces intact and closes once after the dial`() {
        val card = showAnnaConfirmationDrained()
        val mobile = card.buttons.single { it.label == "Call mobile" }
        val snapshot = harness.port.listeningOutputs.size

        harness.runner.onConfirmationButtonTapped(card, mobile)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Anna de Vries") }
        }
        val sinceTap = harness.port.listeningOutputs.drop(snapshot)
        assertEquals("the tap cancels the window and nothing else: $sinceTap", listOf(ListeningOutput.Cancel), sinceTap)
        assertTrue("no dial before the announcement ends", harness.dialerRequests.isEmpty())
        // The announcement must reach audio start intact: a tap-time Close would tear the
        // session (and its TTS) down before the phrase could start.
        harness.speech.lastHandle().fireStart(0)
        assertTrue(
            "the announcement reached audio start and its transcript row",
            harness.transcript.replyLines.any { it.contains("Calling Anna de Vries") },
        )
        assertTrue(
            "no false announcement-failed event may be queued",
            harness.stage.drainEvents().map { it.text }.none { it.contains("call announcement") },
        )

        harness.speech.lastHandle().fireEnd(0)

        assertEquals("the dial follows the announcement end at once", 1, harness.dialerRequests.size)
        // Production's call dialer closes the session through the bridge after dialing
        // (AssistantModule.provideCallDialer); the harness dialer only records the dial.
        // The Cancel must not have consumed that one close.
        harness.bridge.closeVoiceSession()
        harness.bridge.closeVoiceSession()
        val afterDial = harness.port.listeningOutputs.drop(snapshot)
        assertEquals(1, afterDial.count { it is ListeningOutput.Close })
        assertTrue(afterDial.indexOfFirst { it is ListeningOutput.Cancel } < afterDial.indexOfFirst { it is ListeningOutput.Close })
    }

    @Test
    fun `failed confirmed vehicle action in the CARD window keeps the session and opens a live Listen window`() {
        harness.llm.enqueue {
            toolCall("vehicle_control", """{"command":"doors_unlock"}""")
        }
        harness.llm.enqueueText("Unlock the doors?")
        harness.port.say("Unlock the doors.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()
        val snapshot = harness.port.listeningOutputs.size
        val run = card.buttons.single { it.label == "Run" }
        val requestsBefore = harness.llm.requestCount

        harness.ports.vehicle.executeFailure = PortFailure.TIMEOUT
        harness.llm.enqueueText("The doors did not unlock.")
        harness.runner.onConfirmationButtonTapped(card, run)

        P2Harness.awaitTrue { harness.llm.requestCount > requestsBefore }
        val sinceTap = harness.port.listeningOutputs.drop(snapshot)
        assertTrue("the tap cancels the CARD window: $sinceTap", sinceTap.any { it is ListeningOutput.Cancel })
        assertFalse("no Close may end the session before the explanation turn: $sinceTap", sinceTap.any { it is ListeningOutput.Close })

        P2Harness.awaitTrue { harness.speech.allTexts().contains("The doors did not unlock.") }
        harness.speech.lastHandle().fireStart(0)
        harness.speech.lastHandle().fireEnd(0)
        harness.speech.lastHandle().fireDrained()

        P2Harness.awaitTrue {
            harness.port.listeningOutputs.drop(snapshot).any { it is ListeningOutput.Listen }
        }
        assertFalse(
            "the reply opened a live window on the still-open session",
            harness.port.listeningOutputs.drop(snapshot).any { it is ListeningOutput.Close },
        )
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )
    }

    @Test
    fun `confirmation Cancel tap in the CARD window emits Close through the card-hide rule`() {
        val card = showAnnaConfirmationDrained()
        val snapshot = harness.port.listeningOutputs.size

        harness.runner.onConfirmationButtonTapped(card, card.buttons.single { it.label == "Cancel" })

        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        assertEquals(
            listOf(ListeningOutput.Close),
            harness.port.listeningOutputs.drop(snapshot),
        )
        assertTrue(harness.dialerRequests.isEmpty())
    }

    @Test
    fun `confirmation close X in the CARD window emits Close and cancels the gate`() {
        val card = showAnnaConfirmationDrained()
        val snapshot = harness.port.listeningOutputs.size

        harness.runner.onCloseTapped(card)

        P2Harness.awaitTrue {
            harness.conversation().gate.proposals().single().state == ProposalState.CANCELLED
        }
        assertEquals(
            listOf(ListeningOutput.Close),
            harness.port.listeningOutputs.drop(snapshot),
        )
        assertTrue(harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())
    }

    @Test
    fun `confirmed call whose number is not dialable fails confirmed without preflight`() {
        val ref = harness.seedContact(
            "Blank Number",
            listOf(com.bydmate.app.assistant.entities.Entity.ContactNumber("mobile", "")),
        )
        harness.llm.enqueue {
            toolCall("call", """{"ref":"${ref.value}"}""")
        }
        harness.llm.enqueueText("Shall I call Blank Number?")
        harness.port.say("Call Blank Number.")
        P2Harness.awaitTrue { harness.speech.handles.isNotEmpty() }
        harness.speech.lastHandle().fireStart(0)
        P2Harness.awaitTrue { harness.surface.shownCards.any { it is ConfirmationCard } }
        val card = harness.surface.shownCards.filterIsInstance<ConfirmationCard>().single()
        val confirm = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, confirm)

        assertTrue("no preflight for a non-dialable number", harness.ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(harness.dialerRequests.isEmpty())
        assertEquals(
            ProposalState.CONFIRMED,
            harness.conversation().gate.proposals().single().state,
        )

        harness.llm.enqueueText("OK.")
        harness.port.say("thanks")
        P2Harness.awaitTrue { harness.llm.requestCount > 0 }
        assertTrue(
            harness.lastRequestText().contains(
                "card ${card.id} button \"Call mobile\": failed: no_number",
            ),
        )
    }

    @Test
    fun `call button on a place passes the raw stored national number to preflight and the dial request`() {
        val ref = harness.seedPlace("Albert Heijn Damrak", phone = "06-12345678")
        val button = EntityCardButton("Call", CardAction.Call(ref))

        harness.runner.onEntityButtonTapped(entityCard("k1", ref, listOf(button)), button)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Albert Heijn Damrak") }
        }
        assertEquals(listOf("06-12345678"), harness.ports.dialer.preflightedNumbers.toList())

        harness.speech.lastHandle().fireEnd(0)

        assertEquals("06-12345678", harness.dialerRequests.single().number)
    }

    @Test
    fun `confirmation tap on a national number passes the raw stored number to preflight and the dial request`() {
        val card = showSingleNumberConfirmation("Dutch Mobile", "06-12345678")
        val confirm = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, confirm)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Dutch Mobile") }
        }
        assertEquals(listOf("06-12345678"), harness.ports.dialer.preflightedNumbers.toList())

        harness.speech.lastHandle().fireEnd(0)

        assertEquals("06-12345678", harness.dialerRequests.single().number)
    }

    @Test
    fun `confirmation tap on a dial code passes the raw stored code to preflight and the dial request`() {
        val card = showSingleNumberConfirmation("Service Code", "*123#")
        val confirm = card.buttons.single { it.label == "Call mobile" }

        harness.runner.onConfirmationButtonTapped(card, confirm)

        P2Harness.awaitTrue {
            harness.speech.allTexts().any { it.contains("Calling Service Code") }
        }
        assertEquals(listOf("*123#"), harness.ports.dialer.preflightedNumbers.toList())

        harness.speech.lastHandle().fireEnd(0)

        assertEquals("*123#", harness.dialerRequests.single().number)
    }
}
