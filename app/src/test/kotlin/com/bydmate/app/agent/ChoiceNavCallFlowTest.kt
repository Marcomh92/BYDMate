package com.bydmate.app.agent

import com.bydmate.app.agent.cards.testCardEmissionGate
import android.provider.ContactsContract
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.contacts.ContactCallFlow
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceIndexParser
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceOutcome
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelection
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.choice.ChoiceToolContributor
import com.bydmate.app.agent.choice.ParsedChoice
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.ContactsToolContributor
import com.bydmate.app.agent.contacts.DriverMemoryAliasResolver
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProvider
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Choice → navigation/call acceptance flows (U15).
 *
 * Pins the seams the unit suites cannot see in isolation:
 * - A5/A6: `present_options` → selection (overlay tap id and voice ordinal) → `navigation_add_stop`
 *   uses the selected label; the pick reaches the next turn as the `[choice: …]` note prefix, never
 *   as a synthetic tool message.
 * - A3: `navigation_add_stop` on the Google provider reports the
 *   `route_reissued_guidance_restarted` wording, never "stop added".
 * - A4: two-plus contact matches always go through the choice session; a single match goes to
 *   `call_contact`'s confirmation step; `call_contact` never claims `calling` without an `Ok` outcome.
 */
class ChoiceNavCallFlowTest {

    private var clock = 0L
    private val choiceClock = ChoiceClock { clock }

    private class FakeChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
        val shown = mutableListOf<ChoiceSession>()
        val hidden = mutableListOf<String>()
        override fun isAvailable(): Boolean = true
        override fun show(session: ChoiceSession): Boolean {
            shown += session
            return showResult
        }
        override fun hide(choiceId: String) {
            hidden += choiceId
        }
    }

    private class FakeNavProvider(override val id: String = "test") : NavigationProvider {
        override val capabilities = NavigationCapabilities(
            canStart = true,
            canAddStop = true,
            canManageRoute = true,
            canObserveGuidance = true,
        )
        var lastCommand: NavigationCommand? = null
        var result: NavigationResult = NavigationResult.Ok("guidance_started")
        override suspend fun execute(command: NavigationCommand): NavigationResult {
            lastCommand = command
            return result
        }
    }

    private class FakeContactsProvider : ContactsProvider {
        var contacts: List<Contact> = emptyList()
        val queries = mutableListOf<String>()
        override suspend fun search(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
        ): Result<List<Contact>> {
            queries += query
            return Result.success(ContactNormalizer.rank(contacts, query).take(limit.coerceAtLeast(1)))
        }

        override suspend fun details(contactId: Long): Result<Contact?> =
            Result.success(contacts.firstOrNull { it.id == contactId })
    }

    private class FakeCallStarter(var outcome: CallOutcome = CallOutcome.Started) : CallStarter {
        var received: String? = null
        override suspend fun start(normalizedNumber: String): CallOutcome {
            received = normalizedNumber
            return outcome
        }
    }

    private fun presentArgs(kind: String, labels: List<String>): JSONObject {
        val options = JSONArray()
        labels.forEachIndexed { index, label ->
            options.put(JSONObject().put("id", "o${index + 1}").put("label", label))
        }
        return JSONObject().put("kind", kind).put("options", options)
    }

    private fun phone(number: String): ContactPhone = ContactPhone(
        number = number,
        normalized = ContactNormalizer.normalizeNumber(number),
        type = ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE,
    )

    private suspend fun addStop(nav: NavigationToolContributor, label: String): JSONObject =
        JSONObject(
            nav.execute(
                AgentToolCall("2", "navigation_add_stop", "{}"),
                JSONObject().put("destination", label),
            )!!,
        )

    // ------------------------------------------------- A5/A6: choice flow --

    @Test
    fun `A5_present_options_tap_id_flows_into_navigation_add_stop`() = runTest {
        val presenter = FakeChoicePresenter(showResult = true)
        val bridge = ChoiceSelectionBridge(choiceClock)
        val sessions = ChoiceSessionManager(presenter, choiceClock, bridge)
        val choices = ChoiceToolContributor(sessions)
        val labels = listOf("Лукойл, Ленина 12", "Роснефть, Мира 5", "Татнефть, Заречная 1")

        val presented = JSONObject(
            choices.execute(AgentToolCall("1", "present_options", "{}"), presentArgs("poi", labels))!!,
        )
        assertEquals("awaiting_selection", presented.getString("status"))
        assertEquals("shown", presented.getString("surface"))

        // Overlay tap on the second row resolves by id; the overlay handler stores the pick.
        val selection = (sessions.resolveOptionId("o2") as ChoiceOutcome.Selected).selection
        assertEquals("Роснефть, Мира 5", selection.label)
        bridge.put(selection)

        val provider = FakeNavProvider()
        val resolver = mockk<NavigationProviderResolver>()
        every { resolver.resolve() } returns provider
        val state = NavigationStateStore()
        state.set(NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()))
        val nav = NavigationToolContributor(resolver, state)

        // The model passes the selected label straight to navigation_add_stop — never an invention.
        val result = addStop(nav, bridge.take()!!.label)
        assertTrue(result.getBoolean("ok"))
        val command = provider.lastCommand as NavigationCommand.AddStop
        assertEquals("Казань", command.destination)
        assertEquals(listOf("Роснефть, Мира 5"), command.waypoints)
    }

    @Test
    fun `A6_voice_ordinal_selects_the_second_option_for_add_stop`() = runTest {
        val presenter = FakeChoicePresenter(showResult = false)
        val bridge = ChoiceSelectionBridge(choiceClock)
        val sessions = ChoiceSessionManager(presenter, choiceClock, bridge)
        val choices = ChoiceToolContributor(sessions)
        val labels = listOf("Лукойл, Ленина 12", "Роснефть, Мира 5", "Татнефть, Заречная 1")

        // Screen unavailable: the model speaks the options, the driver answers "второй".
        val presented = JSONObject(
            choices.execute(AgentToolCall("1", "present_options", "{}"), presentArgs("poi", labels))!!,
        )
        assertEquals("spoken_only", presented.getString("status"))
        assertEquals("unavailable", presented.getString("surface"))

        val live = sessions.current()!!
        val parsed = ChoiceIndexParser.parse("второй", live.options)
        assertTrue("ordinal answer must map to the second option", parsed is ParsedChoice.Ordinal)
        assertEquals(2, (parsed as ParsedChoice.Ordinal).index)
        val selection = (sessions.resolveIndex(2) as ChoiceOutcome.Selected).selection
        assertEquals("Роснефть, Мира 5", selection.label)
        bridge.put(selection)

        val provider = FakeNavProvider()
        val resolver = mockk<NavigationProviderResolver>()
        every { resolver.resolve() } returns provider
        val state = NavigationStateStore()
        state.set(NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()))
        val nav = NavigationToolContributor(resolver, state)

        val result = addStop(nav, bridge.take()!!.label)
        assertTrue(result.getBoolean("ok"))
        val command = provider.lastCommand as NavigationCommand.AddStop
        assertEquals(listOf("Роснефть, Мира 5"), command.waypoints)
    }

    @Test
    fun `A6_pick_returns_as_vybor_note_prefix_never_a_tool_message`() = runTest {
        val backend = ChoiceFlowBackend(ArrayDeque(listOf(Result.success(AgentReply("Добавляю остановку", emptyList())))))
        val tools = mockk<AgentTools>()
        val repo = mockk<SettingsRepository>()
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { repo.sessionResumeWindowSec() } returns 45
        coEvery { tools.schemas() } returns JSONArray()
        val orch = AgentOrchestrator(backend, tools, repo).also { it.nowMs = { 1_000_000L } }
        val bridge = ChoiceSelectionBridge(ChoiceClock { 1_000_000L })
        bridge.put(ChoiceSelection("c1", 2, "o2", "Роснефть, Мира 5", "poi"))
        orch.injectChoiceSelections(bridge)

        orch.ask("второй")

        val msgs = backend.requests.single()
        val user = msgs.last() as AgentMessage.User
        assertTrue(
            "pick must ride the next user line, was: ${user.content}",
            user.content.startsWith("[choice: poi, option 2, Роснефть, Мира 5] "),
        )
        // A tool message without a matching tool_calls entry is rejected by every provider.
        assertTrue(msgs.none { it is AgentMessage.Tool })
    }

    private class ChoiceFlowBackend(val replies: ArrayDeque<Result<AgentReply>>) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages.toList()
            return replies.removeFirstOrNull() ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    // ------------------------------------------------- A3: Google wording --

    @Test
    fun `A3_google_add_stop_reports_restarted_guidance_never_stop_added`() = runTest {
        // The machine tag is GoogleMapsNavigationProvider's reissue contract (OK_REISSUED): Maps
        // exposes no append-to-live-route API, so adding a stop re-issues the whole route and
        // guidance restarts. The contributor owns the driver-facing sentence for that tag.
        val provider = FakeNavProvider(id = "google")
        provider.result = NavigationResult.Ok("route_reissued_guidance_restarted")
        val resolver = mockk<NavigationProviderResolver>()
        every { resolver.resolve() } returns provider
        val state = NavigationStateStore()
        state.set(NavigationStateStore.Route("google", "Казань", emptyList(), System.currentTimeMillis()))
        val nav = NavigationToolContributor(resolver, state)

        val result = addStop(nav, "Роснефть, Мира 5")

        assertTrue(result.getBoolean("ok"))
        assertEquals(
            "Route rebuilt with the new stop; navigation restarted.",
            result.getString("message"),
        )
        assertEquals("route_reissued_guidance_restarted", result.getString("reason"))
        assertFalse(
            "must not claim a plain stop insertion",
            result.getString("message").contains("stop added", ignoreCase = true),
        )
    }

    // ------------------------------------------------- A4: contacts/call --

    private fun contactsStack(): Triple<FakeContactsProvider, ChoiceSessionManager, ContactsToolContributor> {
        val provider = FakeContactsProvider()
        val sessions = ChoiceSessionManager(FakeChoicePresenter(), choiceClock, ChoiceSelectionBridge(choiceClock))
        return Triple(provider, sessions, ContactsToolContributor(provider, DriverMemoryAliasResolver(), sessions))
    }

    private class CallStack(
        val starter: FakeCallStarter,
        val contributor: CallToolContributor,
        val turnGate: AgentTurnGate,
        val sessions: ChoiceSessionManager,
    )

    private fun callStack(provider: FakeContactsProvider): CallStack {
        val starter = FakeCallStarter()
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        val gate = testCardEmissionGate()
        val turnGate = AgentTurnGate(gate).also { it.beginTurn(true) }
        val sessions = ChoiceSessionManager(FakeChoicePresenter(), choiceClock, ChoiceSelectionBridge(choiceClock))
        val dispatcher = ContactCallDispatcher(resolver).apply { nowMs = { clock } }
        val flow = ContactCallFlow(
            provider,
            DriverMemoryAliasResolver(),
            sessions,
            dispatcher,
            gate,
            turnGate,
            // Relaxed AppStrings is intentional here: the A4 cases never read card labels,
            // and real label strings (incl. standard phone types) are pinned in
            // ContactCallFlowTest with a real AppStrings.
            mockk(relaxed = true),
        ).apply {
            nowMs = { clock }
            injectCardPresenter(FakeCardPresenter())
        }
        val contributor = CallToolContributor().apply { injectContactCallFlow(flow) }
        return CallStack(starter, contributor, turnGate, sessions)
    }

    @Test
    fun `A4_two_contact_matches_always_go_through_the_choice_session`() = runTest {
        val (provider, sessions, contacts) = contactsStack()
        provider.contacts = listOf(
            Contact(1L, "Маша Иванова", listOf(phone("+79161234561"))),
            Contact(2L, "Маша Петрова", listOf(phone("+79161234562"))),
        )
        sessions.present("probe", null, listOf(ChoiceOption("x", "y")))

        val result = JSONObject(
            contacts.execute(
                AgentToolCall("1", "search_contacts", "{}"),
                JSONObject().put("query", "маша"),
            )!!,
        )

        // Presenting again replaces the probe: the search owns the live session now.
        assertEquals("contact", sessions.current()?.kind)
        assertTrue(result.getBoolean("ok"))
        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("shown", result.getString("surface"))
        val options = result.getJSONArray("options")
        assertEquals(2, options.length())
        assertTrue(options.getString(0).endsWith("+79161234561"))
        assertTrue(options.getString(1).endsWith("+79161234562"))
    }

    @Test
    fun `A4_single_contact_match_goes_to_call_contact_confirmation_then_dials`() = runTest {
        val (provider, _, contacts) = contactsStack()
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))

        val found = JSONObject(
            contacts.execute(
                AgentToolCall("1", "search_contacts", "{}"),
                JSONObject().put("query", "маша"),
            )!!,
        )
        assertTrue(found.getBoolean("ok"))
        assertEquals("found", found.getString("status"))
        assertEquals("+79161234567", found.getString("number"))

        val stack = callStack(provider)
        val first = JSONObject(
            stack.contributor.execute(
                AgentToolCall("2", "call_contact", "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )
        // Two-step contract: the resolving turn shows the card and dials nothing.
        assertTrue(first.getBoolean("ok"))
        assertEquals("confirmation_requested", first.getString("status"))
        assertEquals("shown", first.getString("surface"))
        assertNull(stack.starter.received)

        stack.turnGate.beginTurn(true)
        val confirmed = JSONObject(
            stack.contributor.execute(
                AgentToolCall("3", "call_contact", "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )
        assertTrue(confirmed.getBoolean("ok"))
        assertEquals("calling", confirmed.getString("status"))
        assertEquals("+79161234567", stack.starter.received)
    }

    @Test
    fun `A4_call_contact_name_only_with_two_matches_presents_contact_choices`() = runTest {
        val provider = FakeContactsProvider()
        provider.contacts = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234561"))),
            Contact(2L, "Маша", listOf(phone("+79161234562"))),
        )
        val stack = callStack(provider)

        val result = JSONObject(
            stack.contributor.execute(
                AgentToolCall("1", "call_contact", "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )

        // Two-plus matches never dial blind: the contact choice overlay asks first.
        assertTrue(result.getBoolean("ok"))
        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("contact", stack.sessions.current()?.kind)
        assertNull(stack.starter.received)
    }

    @Test
    fun `A4_call_contact_failure_never_claims_calling`() = runTest {
        val provider = FakeContactsProvider()
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))
        val stack = callStack(provider)
        callContactOnce(stack)
        stack.starter.outcome = CallOutcome.Failed("boom")
        stack.turnGate.beginTurn(true)

        val result = JSONObject(
            stack.contributor.execute(
                AgentToolCall("2", "call_contact", "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )

        assertFalse(result.getBoolean("ok"))
        assertEquals("call_failed", result.getString("status"))
        assertFalse(result.toString().contains("\"calling\""))
        assertEquals("+79161234567", stack.starter.received)
    }

    // ------------------------------------------------- U2 §6: queued hints --

    @Test
    fun `U2_contact_confirmation_behind_a_choice_carries_the_queued_surface_and_hint`() = runTest {
        val provider = FakeContactsProvider()
        provider.contacts = listOf(Contact(1L, "Маша", listOf(phone("+79161234567"))))
        val starter = FakeCallStarter()
        val starterResolver = mockk<CallStarterResolver>()
        every { starterResolver.resolve() } returns starter
        val lease = com.bydmate.app.agent.SessionSurfaceLease(choiceClock)
        val arbiter = com.bydmate.app.agent.cards.testCardSurfaceArbiter(lease)
        arbiter.beginChoicePresentation("blocker-choice")
        val gate = CardEmissionGate(arbiter).also { it.beginTurn(true) }
        val turnGate = AgentTurnGate(gate)
        val sessions = ChoiceSessionManager(FakeChoicePresenter(), choiceClock, ChoiceSelectionBridge(choiceClock))
        val dispatcher = ContactCallDispatcher(starterResolver).apply { nowMs = { clock } }
        val flow = ContactCallFlow(
            provider,
            DriverMemoryAliasResolver(),
            sessions,
            dispatcher,
            gate,
            turnGate,
            mockk(relaxed = true),
        ).apply {
            nowMs = { clock }
            injectCardPresenter(FakeCardPresenter())
        }
        val contributor = CallToolContributor().apply { injectContactCallFlow(flow) }

        // A live choice list owns the screen: the contact card queues behind it and the
        // result must say so honestly instead of claiming the card is on screen.
        val result = JSONObject(
            contributor.execute(
                AgentToolCall("1", "call_contact", "{}"),
                JSONObject().put("contact", "Маша"),
            )!!,
        )

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(
            com.bydmate.app.agent.cards.CardSurfaceHints.QUEUED,
            result.getString("hint"),
        )
        assertNull(starter.received)
    }

    @Test
    fun `U2_place_confirmation_behind_a_choice_carries_the_queued_surface_and_hint`() = runTest {
        val place = com.bydmate.app.agent.place.PlaceDetails(
            name = "Аптека Б",
            address = "Мира 2",
            lat = 55.752,
            lon = 37.61,
            hoursToday = null,
            id = "osm:node/2",
            phone = "+79161234562",
        )
        val resolver = mockk<com.bydmate.app.agent.place.PlaceDetailsResolver>()
        coEvery { resolver.lookup(any(), any(), any(), any()) } returns
            com.bydmate.app.agent.place.PlaceLookupResult.Found("osm", listOf(place))
        val store = com.bydmate.app.agent.place.PlaceCandidateStore(choiceClock)
        val starterResolver = mockk<CallStarterResolver>()
        every { starterResolver.resolve() } returns FakeCallStarter()
        val dispatcher = com.bydmate.app.agent.call.PlaceCallDispatcher(starterResolver, store)
            .apply { nowMs = { clock } }
        val mockPresenter = mockk<com.bydmate.app.agent.place.PlaceDetailsToolContributor>(relaxed = true)
        coEvery { mockPresenter.presentResolved(any(), any(), any()) } answers {
            val target = firstArg<com.bydmate.app.agent.place.PlaceCardTarget>()
            val beforePublish = thirdArg<(String?) -> Unit>()
            val ref = dispatcher.registerVerified(target.place, clock)
            beforePublish(ref)
            com.bydmate.app.agent.place.PlaceDetailsToolContributor.PlacePresentation(
                place = target.place,
                source = target.source,
                destination = "dest",
                estimate = com.bydmate.app.agent.place.TravelEstimate(
                    300,
                    1500,
                    com.bydmate.app.agent.cards.TravelBasis.TRAFFIC_AWARE,
                ),
                disposition = com.bydmate.app.agent.cards.CardDisposition.QUEUED,
                callRef = ref,
            )
        }
        val gate = testCardEmissionGate().also { it.beginTurn(true) }
        val flow = com.bydmate.app.agent.place.PlaceCallFlow(
            resolver,
            object : com.bydmate.app.agent.place.CurrentLocationSource {
                override fun current() = com.bydmate.app.agent.poi.RouteAnchor(55.75, 37.61)
            },
            mockk<SettingsRepository>(relaxed = true),
            store,
            dispatcher,
            mockPresenter,
            gate,
            AgentTurnGate(gate),
        ).apply { nowMs = { clock } }

        val result = JSONObject(flow.execute(JSONObject().put("query", "Аптека Б")))

        assertEquals("confirmation_requested", result.getString("status"))
        assertEquals("queued", result.getString("surface"))
        assertEquals(
            com.bydmate.app.agent.cards.CardSurfaceHints.QUEUED,
            result.getString("hint"),
        )
    }

    private suspend fun callContactOnce(stack: CallStack) {
        stack.contributor.execute(
            AgentToolCall("1", "call_contact", "{}"),
            JSONObject().put("contact", "Маша"),
        )
    }
}

/*
 * Logic Verified:
 * - A5: present_options (tap id o2) → resolveOptionId → navigation_add_stop carries the selected
 *   label as the appended waypoint.
 * - A6: spoken "второй" → ChoiceIndexParser.Ordinal(2) → resolveIndex → same label reaches
 *   navigation_add_stop; the consumed pick rides the next user line as "[choice: …]" with no
 *   synthetic Tool message in the provider request.
 * - A3: the Google reissue tag route_reissued_guidance_restarted maps to the restarted-guidance
 *   sentence, never a "stop added" claim.
 * - A4: 2+ matches present a "contact" choice session carrying the numbers; a single match
 *   returns the number and call_contact confirms first, then dials in a later turn (calling only
 *   on Started); name-only with 2+ matches presents choices without dialling; a failed starter
 *   never reports calling.
 * Bugs Documented: none found while writing these tests.
 * Fakes Updated: none (local private fakes only: presenters, providers, starter, backend).
 * Review Status: not yet reviewed.
 */
