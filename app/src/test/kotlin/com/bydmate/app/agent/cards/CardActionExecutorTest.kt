package com.bydmate.app.agent.cards

import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationToolContributor
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Card buttons only reach the two allow-listed nav tools with a
 * destination-only argument; every contributor outcome maps to a UI outcome
 * and only cooperative cancellation escapes.
 */
class CardActionExecutorTest {

    private lateinit var nav: FakeNavContributor
    private lateinit var executor: CardActionExecutor

    @Before
    fun setup() {
        nav = FakeNavContributor()
        executor = CardActionExecutor(AgentFeatureTools(setOf(nav)))
    }

    @Test
    fun `start route dispatches navigation_start`() = runTest {
        nav.result = okJson("Route started.")

        executor.execute(CardAction.StartRoute("Depot, Riga"))

        assertEquals(listOf("navigation_start"), nav.calls.map { it.first.name })
    }

    @Test
    fun `add stop dispatches navigation_add_stop`() = runTest {
        nav.result = okJson("Stop added.")

        executor.execute(CardAction.AddStop("Depot, Riga"))

        assertEquals(listOf("navigation_add_stop"), nav.calls.map { it.first.name })
    }

    @Test
    fun `both actions send destination only trimmed arguments`() = runTest {
        nav.result = okJson("Done.")

        executor.execute(CardAction.StartRoute("  Depot  "))
        executor.execute(CardAction.AddStop("  Depot  "))

        assertEquals(2, nav.calls.size)
        for ((_, args) in nav.calls) {
            assertEquals(1, args.length())
            assertEquals("Depot", args.getString("destination"))
        }
    }

    @Test
    fun `blank destination never reaches the tools for either action`() = runTest {
        assertEquals(CardActionOutcome.Failed(null), executor.execute(CardAction.StartRoute("   ")))
        assertEquals(CardActionOutcome.Failed(null), executor.execute(CardAction.AddStop("")))

        assertTrue(nav.calls.isEmpty())
    }

    @Test
    fun `ok result maps to Ok with the message`() = runTest {
        nav.result = okJson("Route started.")

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Ok("Route started."), outcome)
    }

    @Test
    fun `ok result without a message maps to Ok null`() = runTest {
        nav.result = JSONObject().put("ok", true).toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Ok(null), outcome)
    }

    @Test
    fun `degraded result joins message and manual`() = runTest {
        nav.result = JSONObject()
            .put("ok", true)
            .put("status", "degraded")
            .put("message", "Route started.")
            .put("manual", "Add the stop by hand.")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Ok("Route started. Add the stop by hand."), outcome)
    }

    @Test
    fun `failed result maps to Failed with the message`() = runTest {
        nav.result = JSONObject().put("ok", false).put("message", "No route.").toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Failed("No route."), outcome)
    }

    @Test
    fun `ok result copies the reason tag and leaves the manual tag null`() = runTest {
        nav.result = JSONObject()
            .put("ok", true)
            .put("message", "Навигация запущена.")
            .put("reason", "guidance_started")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(
            CardActionOutcome.Ok("Навигация запущена.", "guidance_started", null),
            outcome,
        )
    }

    @Test
    fun `degraded result copies both reason and manual tags`() = runTest {
        nav.result = JSONObject()
            .put("ok", true)
            .put("status", "degraded")
            .put("message", "Часть остановок.")
            .put("manual", "Добавьте вручную.")
            .put("reason", "waypoints_dropped_2")
            .put("manual_reason", "stops_dropped_add_them_in_maps")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(
            CardActionOutcome.Ok(
                "Часть остановок. Добавьте вручную.",
                "waypoints_dropped_2",
                "stops_dropped_add_them_in_maps",
            ),
            outcome,
        )
    }

    @Test
    fun `failed result copies the reason tag`() = runTest {
        nav.result = JSONObject()
            .put("ok", false)
            .put("message", "Больше 5 остановок не добавлю.")
            .put("reason", "too_many_stops")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(
            CardActionOutcome.Failed("Больше 5 остановок не добавлю.", "too_many_stops", null),
            outcome,
        )
    }

    @Test
    fun `blank tags are treated as absent`() = runTest {
        nav.result = JSONObject()
            .put("ok", true)
            .put("message", "Done.")
            .put("reason", "   ")
            .put("manual_reason", "")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Ok("Done.", null, null), outcome)
    }

    @Test
    fun `explicit null tags are treated as absent`() = runTest {
        nav.result = JSONObject()
            .put("ok", false)
            .put("message", "Nope.")
            .put("reason", JSONObject.NULL)
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Failed("Nope.", null, null), outcome)
    }

    @Test
    fun `padded non-empty tags are trimmed when copied`() = runTest {
        nav.result = JSONObject()
            .put("ok", true)
            .put("message", "Done.")
            .put("reason", "  guidance_started  ")
            .put("manual_reason", "  tap_the_start_button  ")
            .toString()

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(
            CardActionOutcome.Ok("Done.", "guidance_started", "tap_the_start_button"),
            outcome,
        )
    }

    @Test
    fun `unhandled call maps to Failed null`() = runTest {
        executor = CardActionExecutor(AgentFeatureTools(emptySet()))

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Failed(null), outcome)
    }

    @Test
    fun `garbage result maps to Failed null`() = runTest {
        nav.result = "not-json{"

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Failed(null), outcome)
    }

    @Test
    fun `throwing contributor maps to Failed null without escaping`() = runTest {
        nav.thrown = IllegalStateException("provider down")

        val outcome = executor.execute(CardAction.StartRoute("Depot"))

        assertEquals(CardActionOutcome.Failed(null), outcome)
    }

    @Test
    fun `cancellation is never swallowed`() = runTest {
        nav.thrown = CancellationException("scope cancelled")

        try {
            executor.execute(CardAction.StartRoute("Depot"))
            fail("expected the CancellationException to propagate")
        } catch (e: CancellationException) {
            assertEquals("scope cancelled", e.message)
        }
    }

    @Test
    fun `the real nav pack claims both dispatched tool names`() {
        val contributor = NavigationToolContributor(
            mockk<NavigationProviderResolver>(relaxed = true),
            mockk<NavigationStateStore>(relaxed = true),
        )

        assertTrue(contributor.supports("navigation_start"))
        assertTrue(contributor.supports("navigation_add_stop"))
    }

    private fun okJson(message: String): String =
        JSONObject().put("ok", true).put("message", message).toString()

    private class FakeNavContributor : AgentToolContributor {
        override val key = "navigation"

        val calls = mutableListOf<Pair<AgentToolCall, JSONObject>>()
        var result: String? = null
        var thrown: Throwable? = null

        override fun schemas(): List<JSONObject> = emptyList()

        override fun supports(name: String): Boolean =
            name == "navigation_start" || name == "navigation_add_stop"

        override suspend fun execute(call: AgentToolCall, args: JSONObject): String? {
            thrown?.let { throw it }
            calls += call to args
            return result
        }
    }
}
