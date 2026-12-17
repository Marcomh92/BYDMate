package com.bydmate.app.agent.cards

import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.call.AndroidCallStarter
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.ContactDialOutcome
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.place.PlaceCandidateStore
import com.bydmate.app.agent.place.PlaceDetails
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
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

    // --- place card Call tap (CardAction.Call -> PlaceCallDispatcher) ---

    private class CountingCallStarter(
        var outcome: CallOutcome =
            CallOutcome.Started,
    ) : CallStarter {
        val calls = mutableListOf<String>()

        override suspend fun start(normalizedNumber: String): CallOutcome {
            calls += normalizedNumber
            return outcome
        }
    }

    private fun placeDispatcher(
        starter: CountingCallStarter,
    ): PlaceCallDispatcher {
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        return PlaceCallDispatcher(
            resolver,
            PlaceCandidateStore(),
        )
    }

    private fun placeWithPhone(
        phone: String? = "+7 (916) 123-45-62",
    ): PlaceDetails = PlaceDetails(
        name = "Аптека Б",
        address = "Мира 2",
        lat = 55.752,
        lon = 37.61,
        hoursToday = null,
        id = "osm:node/2",
        phone = phone,
    )

    @Test
    fun `call tap dials the verified backend phone exactly once`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = placeDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply {
            injectPlaceCalls(dispatcher)
        }
        dispatcher.nowMs = { 0L }
        val ref = dispatcher.registerVerified(placeWithPhone(), atMs = 0L)!!

        val outcome = wired.execute(CardAction.Call(ref))

        assertEquals(CardActionOutcome.Ok(null, "call_started"), outcome)
        assertEquals(listOf("+79161234562"), starter.calls)

        // A second tap on the same card ref is an honest expiry, never a duplicate dial.
        val again = wired.execute(CardAction.Call(ref))
        assertEquals(CardActionOutcome.Failed(null, "call_expired"), again)
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `call tap on an expired or unknown ref dials nothing`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = placeDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply {
            injectPlaceCalls(dispatcher)
        }
        dispatcher.nowMs = { 0L }
        val ref = dispatcher.registerVerified(placeWithPhone(), atMs = 0L)!!

        // Expired between emission and tap: the executor passes no timestamp, so expire the
        // ref by registering-at-0 and checking with the dispatcher clock moved past the TTL.
        dispatcher.nowMs = { 60_000L }
        val outcome = wired.execute(CardAction.Call(ref))

        assertEquals(CardActionOutcome.Failed(null, "call_expired"), outcome)
        assertEquals(
            CardActionOutcome.Failed(null, "call_expired"),
            wired.execute(CardAction.Call("place-call-999")),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `call tap without a dispatcher maps to call_failed`() = runTest {
        val outcome = executor.execute(CardAction.Call("place-call-1"))

        assertEquals(CardActionOutcome.Failed(null, "call_failed"), outcome)
    }

    @Test
    fun `call tap maps needs-user-tap and permission denial honestly`() = runTest {
        val starter = CountingCallStarter(
            CallOutcome.NeedsUserTap("tel:x"),
        )
        val dispatcher = placeDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply {
            injectPlaceCalls(dispatcher)
        }
        dispatcher.nowMs = { 0L }
        val tapRef = dispatcher.registerVerified(placeWithPhone(), atMs = 0L)!!
        assertEquals(
            CardActionOutcome.Ok(null, "call_dial_opened"),
            wired.execute(CardAction.Call(tapRef)),
        )

        starter.outcome = CallOutcome.Failed(
            AndroidCallStarter.REASON_PERMISSION_DENIED,
        )
        val deniedRef = dispatcher.registerVerified(placeWithPhone(), atMs = 0L)!!
        assertEquals(
            CardActionOutcome.Failed(null, "call_permission_denied"),
            wired.execute(CardAction.Call(deniedRef)),
        )
        assertEquals(2, starter.calls.size)
    }

    // `dialByRef` never returns NoPhone/AlreadyConsumed today (those executor arms are
    // future-proofing for the outcome map), so pin the mapping through a stubbed dispatcher.
    @Test
    fun `call tap maps no-phone and already-consumed outcomes honestly`() = runTest {
        // Spy, not a plain mock: the executor calls dialByRef(ref) with the atMs default, whose
        // $default bridge reads the nowMs FIELD directly — null on an Objenesis mock (NPE ->
        // executor maps to call_failed). A spy wraps a real instance so the field exists.
        val dispatcher = spyk(
            PlaceCallDispatcher(mockk<CallStarterResolver>(relaxed = true), PlaceCandidateStore()),
        )
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply {
            injectPlaceCalls(dispatcher)
        }
        coEvery { dispatcher.dialByRef(any(), any()) } returns PlaceDialOutcome.NoPhone
        assertEquals(
            CardActionOutcome.Failed(null, "call_no_phone"),
            wired.execute(CardAction.Call("place-call-1")),
        )

        coEvery { dispatcher.dialByRef(any(), any()) } returns PlaceDialOutcome.AlreadyConsumed
        assertEquals(
            CardActionOutcome.Failed(null, "call_expired"),
            wired.execute(CardAction.Call("place-call-1")),
        )
    }

    // --- contact card CallContact tap (CardAction.CallContact -> ContactCallDispatcher) ---

    private fun contactDispatcher(starter: CountingCallStarter): ContactCallDispatcher {
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        return ContactCallDispatcher(resolver).apply { nowMs = { 0L } }
    }

    private fun contactWithPhones(vararg numbers: String): Contact = Contact(
        id = 7L,
        name = "Маша",
        phones = numbers.map { ContactPhone(it, ContactNormalizer.normalizeNumber(it), 2) },
    )

    @Test
    fun `contact call tap dials the tapped row's verified phone exactly once`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = contactDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply { injectContactCalls(dispatcher) }
        val ref = dispatcher.registerVerified(
            contactWithPhones("+7 916 123-45-61", "+7 916 123-45-62"), atMs = 0L,
        )!!

        assertEquals(
            CardActionOutcome.Ok(null, "call_started"),
            wired.execute(CardAction.CallContact(ref, 2)),
        )
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(
            CardActionOutcome.Failed(null, "contact_call_expired"),
            wired.execute(CardAction.CallContact(ref, 2)),
        )
        assertEquals(1, starter.calls.size)
    }

    @Test
    fun `contact call tap on an expired unknown or undialable row dials nothing`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = contactDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply { injectContactCalls(dispatcher) }
        val ref = dispatcher.registerVerified(contactWithPhones("—", "+79161234562"), atMs = 0L)!!

        // Row 1 is undialable (normalizes empty): honest no-number, never a dial.
        assertEquals(
            CardActionOutcome.Failed(null, "contact_call_no_phone"),
            wired.execute(CardAction.CallContact(ref, 1)),
        )
        dispatcher.nowMs = { 60_000L }
        val fresh = dispatcher.registerVerified(contactWithPhones("+79161234562"), atMs = 60_000L)!!
        dispatcher.nowMs = { 120_000L }
        assertEquals(
            CardActionOutcome.Failed(null, "contact_call_expired"),
            wired.execute(CardAction.CallContact(fresh, 1)),
        )
        assertEquals(
            CardActionOutcome.Failed(null, "contact_call_expired"),
            wired.execute(CardAction.CallContact("contact-call-999", 1)),
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun `contact call tap without a dispatcher and with a denying starter map honestly`() = runTest {
        assertEquals(
            CardActionOutcome.Failed(null, "call_failed"),
            executor.execute(CardAction.CallContact("contact-call-1", 1)),
        )

        val starter = CountingCallStarter(CallOutcome.Failed(AndroidCallStarter.REASON_PERMISSION_DENIED))
        val dispatcher = contactDispatcher(starter)
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply { injectContactCalls(dispatcher) }
        val deniedRef = dispatcher.registerVerified(contactWithPhones("+79161234562"), atMs = 0L)!!
        assertEquals(
            CardActionOutcome.Failed(null, "call_permission_denied"),
            wired.execute(CardAction.CallContact(deniedRef, 1)),
        )

        starter.outcome = CallOutcome.NeedsUserTap("tel:x")
        val tapRef = dispatcher.registerVerified(contactWithPhones("+79161234562"), atMs = 0L)!!
        assertEquals(
            CardActionOutcome.Ok(null, "call_dial_opened"),
            wired.execute(CardAction.CallContact(tapRef, 1)),
        )
    }

    // Spy for the same reason as the place NoPhone test below: $default bridge needs the field.
    @Test
    fun `contact call tap maps already-consumed to the expired feedback tag`() = runTest {
        val dispatcher = spyk(ContactCallDispatcher(mockk<CallStarterResolver>(relaxed = true)))
        val wired = CardActionExecutor(AgentFeatureTools(setOf(nav))).apply { injectContactCalls(dispatcher) }
        coEvery { dispatcher.dialByRef(any(), any()) } returns ContactDialOutcome.AlreadyConsumed

        assertEquals(
            CardActionOutcome.Failed(null, "contact_call_expired"),
            wired.execute(CardAction.CallContact("contact-call-1", 1)),
        )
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
