package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchFailure
import com.bydmate.app.assistant.ports.RouteLauncherPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** C-4 at the tool boundary: blocked address lookups and the two time-limit statuses. */
@OptIn(ExperimentalCoroutinesApi::class)
class NavigateDeadlineTest {

    private val settings = AssistantSettings(FakeSharedPreferences())

    private fun tool(ports: FakePorts, launcher: RouteLauncherPort = ports.routeLauncher) =
        NavigateTool(launcher, ports.memory, ports.savedPlaces, ports.contacts, settings)

    @Test
    fun `an address lookup that never answers leaves time to route the text`() = runTest {
        val ports = FakePorts()
        val blocked = object : RouteLauncherPort by ports.routeLauncher {
            override suspend fun resolveAddress(query: String): AddressResolveOutcome = awaitCancellation()
        }
        val tool = tool(ports, blocked)
        val beforeMs = System.currentTimeMillis()

        val result = tool.execute(validatedArgs(tool, """{"to":"Dorpsweg 5"}"""), ScopeFixture().context())

        assertEquals("started", JSONObject(result.json).getString("status"))
        val request = ports.routeLauncher.launches.single()
        assertEquals("Dorpsweg 5", (request.destination as RouteDestination.Text).query)
        // 10 s limit, 0.5 s safety, 4 s left for the launch.
        assertTrue("lookup abandoned at ${testScheduler.currentTime}", testScheduler.currentTime in 4_500L..5_500L)
        val deadlineMs = request.postLaunchDeadlineMs!!
        assertTrue(deadlineMs in beforeMs + 9_500L..System.currentTimeMillis() + 9_500L)
    }

    @Test
    fun `a time limit with nothing sent answers timeout`() = runTest {
        val body = failedAddStop(RouteLaunchFailure.TIMEOUT)

        assertEquals("timeout", body.getString("status"))
        assertTrue(body.getString("hint").contains("Nothing was sent"))
    }

    @Test
    fun `a time limit after sending answers outcome_unknown and points to route_status`() = runTest {
        val body = failedAddStop(RouteLaunchFailure.OUTCOME_UNKNOWN)

        assertEquals("outcome_unknown", body.getString("status"))
        assertTrue(body.getString("hint").contains("route_status"))
        assertTrue(body.getString("hint").contains("Do not say it failed"))
    }

    private suspend fun failedAddStop(failure: RouteLaunchFailure): JSONObject {
        val ports = FakePorts()
        ports.routeLauncher.failure = failure
        val tool = tool(ports)
        val result = tool.execute(
            validatedArgs(tool, """{"to":"52.4,5.4","mode":"add_stop"}"""),
            ScopeFixture().context(),
        )
        assertFalse(result.ok)
        return JSONObject(result.json)
    }
}
