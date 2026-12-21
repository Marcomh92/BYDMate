package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.LiveContext
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.RouteSummary
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.fakes.Section5Fixtures
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden navigation + context scenarios (plan Section 5): S7, S8, S9 (+ambiguous addresses),
 * S10, S11, S12, S13, S14 and the engine half of S30. Live facts ride a golden-local
 * [LiveContextProvider] because the shared `RunnerFixture` cannot inject one.
 */
class GoldenNavigationContextTest {

    private fun routeContext(): LiveContextProvider = LiveContextProvider {
        LiveContext(
            batteryPercent = 78,
            rangeKm = 312,
            location = "Damrak, Amsterdam",
            route = RouteSummary(destination = "Albert Heijn Damrak", eta = "14:15", distanceKm = 6.1),
        )
    }

    /** User-message texts of one recorded request (context + events + driver block). */
    private fun userTexts(fixture: GoldenFixture, requestIndex: Int): String =
        fixture.llm.requestAt(requestIndex).messages
            .filterIsInstance<com.bydmate.app.assistant.llm.LlmMessage.User>()
            .joinToString("\n") { it.content }

    @Test
    fun `S7 navigate to a named place starts the route with the reply`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("place_details", """{"query":"Albert Heijn Damrak"}""")
        }
        fixture.llm.enqueue {
            text("Route started, six minutes.")
            toolCall("navigate", """{"to":"p1"}""")
        }
        fixture.llm.enqueueText("Route started, six minutes.")

        val output = fixture.runner.run(TurnInput.voice("Take me to Albert Heijn Damrak"))

        val navigate = output.assertStatus("navigate", "started")
        assertTrue(navigate.resultJson.contains("google_maps"))
        assertTrue("ETA comes only from eta_min", navigate.resultJson.contains(""""eta_min":6"""))
        assertEquals(1, fixture.ports.routeLauncher.launches.size)
        assertEquals("Albert Heijn Damrak", fixture.ports.routeLauncher.launches.single().destination.label)
        assertEquals("Route started, six minutes.", output.finalReply)
        fixture.assertHistoryValid("S7")
    }

    @Test
    fun `S8 navigate home unset asks then saves and navigates in one response`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("navigate", """{"to":"home"}""")
        }
        fixture.llm.enqueueText("What is your home address?")

        val turn1 = fixture.runner.run(TurnInput.voice("Navigate home"))
        val unset = turn1.assertStatus("navigate", "home_not_set")
        assertFalse("home_not_set is a failure envelope", unset.ok)
        assertTrue(fixture.ports.routeLauncher.launches.isEmpty())
        assertNull(fixture.ports.memory.slot("home"))
        assertEquals("What is your home address?", turn1.finalReply)

        fixture.llm.enqueue {
            toolCall("set_place", """{"name":"home","address":"Kerkstraat 12, Haarlem"}""")
            toolCall("navigate", """{"to":"home"}""")
        }
        fixture.llm.enqueueText("Saved as home; route started, 24 minutes.")
        val turn2 = fixture.runner.run(TurnInput.voice("Kerkstraat 12, Haarlem"))

        turn2.assertStatus("set_place", "saved")
        turn2.assertStatus("navigate", "started")
        assertEquals(
            "set_place runs before navigate in the same response batch",
            listOf("set_place", "navigate"),
            turn2.toolOutcomes.map { it.name },
        )
        val slot = fixture.ports.memory.slot("home")
        assertNotNull("home slot saved", slot)
        assertTrue(slot!!.address!!.contains("Kerkstraat"))
        assertEquals(1, fixture.ports.routeLauncher.launches.size)
        assertEquals("Saved as home; route started, 24 minutes.", turn2.finalReply)
        fixture.assertHistoryValid("S8")
    }

    @Test
    fun `S9 navigate to a spoken street address starts the route`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("navigate", """{"to":"Kerkstraat 12 in Haarlem"}""")
        }
        fixture.llm.enqueueText("Route started, 24 minutes.")

        val output = fixture.runner.run(TurnInput.voice("Navigate to Kerkstraat 12 in Haarlem"))

        output.assertStatus("navigate", "started")
        assertEquals(1, fixture.ports.routeLauncher.launches.size)
        assertTrue(fixture.ports.routeLauncher.resolveQueries.contains("Kerkstraat 12 in Haarlem"))
        fixture.assertHistoryValid("S9")
    }

    @Test
    fun `S9 ambiguous spoken address lists candidates then the pick navigates`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("navigate", """{"to":"ambiguous Kerkstraat"}""")
        }
        fixture.llm.enqueue {
            text("Kerkstraat 12 or Kerkstraat 20?")
            toolCall("show_list", """{"title":"Which address?","refs":["a1","a2"]}""")
        }

        val turn1 = fixture.runner.run(TurnInput.voice("Navigate to Kerkstraat in Haarlem"))
        val multiple = turn1.assertStatus("navigate", "multiple")
        assertEquals(listOf("a1", "a2"), matchRefs(multiple.resultJson))
        assertTrue("no launch before the pick", fixture.ports.routeLauncher.launches.isEmpty())
        val list = turn1.listCard()
        assertNotNull("list card with the candidates", list)
        assertEquals(
            listOf("a1", "a2"),
            list!!.rows.mapNotNull { (it as? com.bydmate.app.assistant.cards.ListCardRow.Ref)?.ref?.value },
        )

        fixture.llm.enqueue {
            toolCall("navigate", """{"to":"a2"}""")
        }
        fixture.llm.enqueueText("Route started.")
        val turn2 = fixture.runner.run(TurnInput.voice("the second one"))

        turn2.assertStatus("navigate", "started")
        assertEquals(1, fixture.ports.routeLauncher.launches.size)
        fixture.assertHistoryValid("S9 ambiguous")
    }

    @Test
    fun `S10 drive to a contact navigates to the contact address`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("contact_details", """{"query":"Anna"}""")
        }
        fixture.llm.enqueue {
            text("Route started to Anna's address.")
            toolCall("navigate", """{"to":"c1"}""")
        }
        fixture.llm.enqueueText("Route started to Anna's address.")

        val output = fixture.runner.run(TurnInput.voice("Drive to Anna"))

        output.assertStatus("contact_details", "found")
        output.assertStatus("navigate", "started")
        assertEquals(1, fixture.ports.routeLauncher.launches.size)
        // The launch destination is a Text(address, contactName): the label names the contact,
        // the query carries her street address (DestinationResolver.contactDestination).
        val destination = fixture.ports.routeLauncher.launches.single().destination
        assertEquals("Anna de Vries", destination.label)
        assertEquals(
            "Prinsengracht 420, Amsterdam",
            (destination as com.bydmate.app.assistant.ports.RouteDestination.Text).query,
        )
        fixture.assertHistoryValid("S10")
    }

    @Test
    fun `S11 route question answers from the live context with no tool`() = runTest {
        val fixture = GoldenFixture(liveContext = routeContext())
        fixture.llm.enqueueText("We arrive at 14:15, six kilometres to go.")

        val output = fixture.runner.run(TurnInput.voice("When do we arrive?"))

        assertEquals(TurnOutcome.COMPLETED, output.outcome)
        assertTrue("no tool is needed for a context answer", output.toolOutcomes.isEmpty())
        val turnText = userTexts(fixture, 0)
        assertTrue("context block rides the turn message: $turnText", turnText.contains("<context"))
        assertTrue("route eta in context: $turnText", turnText.contains("14:15"))
        assertTrue("route destination in context: $turnText", turnText.contains("Albert Heijn Damrak"))
        assertEquals("We arrive at 14:15, six kilometres to go.", output.finalReply)
        assertTrue(output.surfaces.isEmpty())
        fixture.assertHistoryValid("S11 context")
    }

    @Test
    fun `S11 arrival battery question uses route_status`() = runTest {
        val fixture = GoldenFixture(liveContext = routeContext())
        fixture.ports.routeStatus.showRoute()
        fixture.llm.enqueue {
            toolCall("route_status", """{}""")
        }
        fixture.llm.enqueueText("You arrive with 74 percent.")

        val output = fixture.runner.run(TurnInput.voice("How much battery when we arrive?"))

        val status = output.assertStatus("route_status", "active")
        assertTrue(status.resultJson.contains(""""arrival_battery_pct":74"""))
        assertEquals("You arrive with 74 percent.", output.finalReply)
        fixture.assertHistoryValid("S11 route_status")
    }

    @Test
    fun `S12 range question answers from context with no tool`() = runTest {
        val fixture = GoldenFixture(liveContext = routeContext())
        fixture.llm.enqueueText("About 312 kilometres of range.")

        val output = fixture.runner.run(TurnInput.voice("How much range?"))

        assertTrue(output.toolOutcomes.isEmpty())
        assertTrue(userTexts(fixture, 0).contains("312"))
        assertEquals("About 312 kilometres of range.", output.finalReply)
        assertTrue(output.surfaces.isEmpty())
    }

    @Test
    fun `S12 battery question shows vehicle metrics with a Find charger button`() = runTest {
        val fixture = GoldenFixture(liveContext = routeContext())
        fixture.llm.enqueue {
            toolCall("vehicle_status", """{"topics":["battery"]}""")
        }
        fixture.llm.enqueue {
            text("Battery at 78 percent, range 312 kilometres.")
            toolCall(
                "show_info",
                """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%"}],"buttons":[{"label":"Find charger","say":"Find a charger"}]}""",
            )
        }

        val output = fixture.runner.run(TurnInput.voice("How is the battery doing?"))

        output.assertStatus("vehicle_status", "snapshot")
        output.assertStatus("show_info", "staged")
        val info = output.shows().mapNotNull { it.card as? InfoCard }.single()
        assertEquals("Battery", info.title)
        assertEquals("Find charger", info.buttons.single().label)
        assertEquals("Find a charger", info.buttons.single().say)
        fixture.assertHistoryValid("S12 show_info")
    }

    @Test
    fun `S13 weather reply carries the weather card`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("get_weather", """{}""")
        }
        fixture.llm.enqueue {
            text("Clear in Amsterdam, 18 degrees.")
            toolCall("show_card", """{"ref":"w1"}""")
        }

        val output = fixture.runner.run(TurnInput.voice("What is the weather?"))

        val weather = output.assertStatus("get_weather", "found")
        assertTrue(weather.resultJson.contains("Amsterdam"))
        output.assertStatus("show_card", "staged")
        assertEquals("w1", output.entityCard()!!.ref.value)
        assertEquals("Clear in Amsterdam, 18 degrees.", output.finalReply)
        fixture.assertHistoryValid("S13")
    }

    @Test
    fun `S14 general question needs no tool and shows no card`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueueText("Paris is the capital of France.")

        val output = fixture.runner.run(TurnInput.voice("What is the capital of France?"))

        assertTrue(output.toolOutcomes.isEmpty())
        assertTrue("a general answer shows no card", output.surfaces.isEmpty())
        assertEquals("Paris is the capital of France.", output.finalReply)
    }

    @Test
    fun `S14 web search answers short with no card`() = runTest {
        val fixture = GoldenFixture()
        fixture.llm.enqueue {
            toolCall("web_search", """{"query":"roadworks A10"}""")
        }
        fixture.llm.enqueueText("Roadworks near the A10 until Friday.")

        val output = fixture.runner.run(TurnInput.voice("Any roadworks on the A10?"))

        output.assertStatus("web_search", "results")
        assertEquals("Roadworks near the A10 until Friday.", output.finalReply)
        assertTrue("web answers show no card", output.entityCard() == null && output.listCard() == null)
        fixture.assertHistoryValid("S14 web")
    }

    @Test
    fun `S30 call during an active route leaves navigation untouched and the model silent`() = runTest {
        val fixture = GoldenFixture(liveContext = routeContext())
        fixture.ports.routeStatus.showRoute(Section5Fixtures.activeRoute)
        fixture.llm.enqueue {
            toolCall("call", """{"name":"Anna"}""")
        }
        fixture.llm.enqueueText("Mobile or work?")

        val turn1 = fixture.runner.run(TurnInput.voice("call Anna"))
        val ref = refIn(turn1.assertStatus("call", "choose_number").resultJson)!!
        fixture.store.current()!!.gate.markShown(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(
                com.bydmate.app.assistant.entities.EntityRef.parseOrNull(ref)!!,
            ),
        )

        fixture.llm.enqueue {
            toolCall("call", """{"ref":"$ref","number":"mobile"}""")
        }
        val turn2 = fixture.runner.run(TurnInput.voice("mobile"))

        turn2.assertStatus("call", "calling")
        assertTrue("the model is silent when calling", turn2.finalReply == null && turn2.startedCall)
        assertEquals("+31 6 1234 4821", turn2.pendingDial!!.number)
        assertTrue("navigation untouched: no new launch", fixture.ports.routeLauncher.launches.isEmpty())
        assertEquals(
            "route still active",
            com.bydmate.app.assistant.ports.RouteStatusOutcome.Active(Section5Fixtures.activeRoute),
            fixture.ports.routeStatus.outcome,
        )
        assertTrue(userTexts(fixture, 0).contains("Albert Heijn Damrak"))
        fixture.assertHistoryValid("S30")
    }
}
