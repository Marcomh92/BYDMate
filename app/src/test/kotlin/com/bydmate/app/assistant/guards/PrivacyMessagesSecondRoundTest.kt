package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.llm.LlmError
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.Compactor
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.services.NavigationEventSink
import com.bydmate.app.assistant.services.RangeAssessor
import com.bydmate.app.assistant.services.RouteStatusService
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.navdata.NavManeuverCodes
import com.bydmate.app.navdata.NavRouteFacts
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Take-over second round, messages-core M2 and M3 through the real classes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PrivacyMessagesSecondRoundTest {

    // --- M2 ---

    @Test
    fun `M2 a turn cancelled while messages are available is left out of the digest`() = runTest {
        val fixture = RunnerFixture(listOf(fakeTool("probe_read")))
        fixture.registry.updateAvailability(CapabilityAvailability(messages = true))
        fixture.llm.enqueue {
            text("Draft reply")
            holdBeforeFinish()
        }
        val job = async { fixture.runner.run(TurnInput.voice("Tell Anna SecretDictation")) }
        runCurrent()
        job.cancel()
        runCatching { job.await() }

        val conversation = fixture.store.current()!!
        val dictated = conversation.history.filterIsInstance<LlmMessage.User>()
            .single { it.content.contains("SecretDictation") }
        assertTrue(dictated.contentOrigin.isPhoneContent)
        val digest = Compactor().digest(conversation)
        assertFalse(digest, digest.contains("SecretDictation"))
    }

    @Test
    fun `M2 a turn whose model call failed while messages are available is left out of the digest`() = runTest {
        val fixture = RunnerFixture(listOf(fakeTool("probe_read")))
        fixture.registry.updateAvailability(CapabilityAvailability(messages = true))
        fixture.llm.enqueueError(LlmError.Network())

        val output = fixture.runner.run(TurnInput.voice("Tell Anna SecretDictation"))

        assertEquals(TurnOutcome.FAILED, output.outcome)
        assertTrue(output.contentOrigin.isPhoneContent)
        val digest = Compactor().digest(fixture.store.current()!!)
        assertFalse(digest, digest.contains("SecretDictation"))
    }

    // --- M3 ---

    @Test
    fun `M3 the route ended event carries the origin of the tracked destination label`() = runTest {
        NavGuidanceHub.reset()
        try {
            val origins = listOf(ContentOrigin.CAR, ContentOrigin.PHONE, ContentOrigin.THIRD_PARTY)
            val seen = origins.map { origin ->
                val state = NavigationStateStore()
                state.set(
                    NavigationStateStore.Route(
                        providerId = GoogleMapsNavigationProvider.ID,
                        destination = "Home street",
                        waypoints = emptyList(),
                        startedAtMs = NOW_MS,
                        origin = origin,
                    ),
                )
                NavGuidanceHub.updateGoogle(
                    NavGuidance(
                        maneuverGaode = NavManeuverCodes.GAODE_ARRIVE,
                        etaSeconds = 600,
                        totalDistMeters = 5_000,
                        routeFacts = NavRouteFacts(destination = ""),
                    ),
                    nowMs = NOW_MS,
                )
                val events = mutableListOf<ConversationEvent>()
                val assessor = mockk<RangeAssessor>()
                coEvery { assessor.forDistance(any()) } returns null
                RouteStatusService(state, assessor, NavigationEventSink { events += it }, backgroundScope).apply {
                    nowMs = { NOW_MS }
                    carParkedProbe = { null }
                    carMovingProbe = { false }
                }
                advanceTimeBy(RouteStatusService.WATCH_INTERVAL_MS + 1)
                NavGuidanceHub.reset()
                events.single().also { assertTrue(it.text, it.text.contains("Home street")) }.origin
            }

            assertEquals(origins, seen)
        } finally {
            NavGuidanceHub.reset()
        }
    }

    @Test
    fun `M3 a contact destination is third party and a contact stop is capped at phone`() = runTest {
        suspend fun originOf(args: String): ContentOrigin {
            val ports = FakePorts()
            ports.routeLauncher.activeRoute = true
            val scope = ScopeFixture()
            val ref = scope.entities.allocate(EntityKind.CONTACT)
            assertEquals("c1", ref.value)
            scope.entities.put(
                Entity.Contact(
                    ref = ref,
                    level = EntityLevel.DETAIL,
                    provenance = Provenance("contacts", "fake", scope.turnId),
                    name = "Anna de Vries",
                    addresses = listOf("Kerkstraat 1, Amsterdam"),
                ),
            )
            val tool = NavigateTool(
                ports.routeLauncher,
                ports.memory,
                ports.savedPlaces,
                ports.contacts,
                AssistantSettings(FakeSharedPreferences()),
            )
            val result = tool.execute(validatedArgs(tool, args), scope.context())
            assertTrue(result.json, result.ok)
            return ports.routeLauncher.launches.single().contentOrigin
        }

        assertEquals(ContentOrigin.THIRD_PARTY, originOf("""{"to":"c1"}"""))
        assertEquals(ContentOrigin.PHONE, originOf("""{"to":"Damrak 70","via":["c1"]}"""))
        assertEquals(ContentOrigin.PHONE, originOf("""{"to":"c1","mode":"add_stop"}"""))
    }

    private companion object {
        const val NOW_MS = 1_800_000_000_000L
    }
}
