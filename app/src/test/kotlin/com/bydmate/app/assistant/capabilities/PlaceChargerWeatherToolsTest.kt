package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.places.FindChargersTool
import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.capabilities.weather.GetWeatherTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.tools.ToolContext
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** place_details, find_chargers and get_weather against fake ports (Sections 4.7, 4.8). */
class PlaceChargerWeatherToolsTest {

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    @Test
    fun `place_details multiple returns summaries nearest first with closed last`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(validatedArgs(tool, """{"query":"Albert Heijn"}"""), scope.context())

        assertTrue(result.ok)
        val body = json(result)
        assertEquals("multiple", body.getString("status"))
        val matches = body.getJSONArray("matches")
        assertEquals(3, matches.length())
        assertEquals("p1", matches.getJSONObject(0).getString("ref"))
        assertEquals("Albert Heijn Centraal Station", matches.getJSONObject(0).getString("name"))
        assertEquals("p3", matches.getJSONObject(2).getString("ref"))
        assertFalse("closed Rokin reports open_now false", matches.getJSONObject(2).getBoolean("open_now"))
        assertEquals(3, body.getInt("total_found"))
        assertEquals("Ask which one and name the differences in one question.", body.getString("hint"))
        assertEquals(EntityLevel.SUMMARY, scope.entities.place(matches.getJSONObject(0).getString("ref").let { com.bydmate.app.assistant.entities.EntityRef.parseOrNull(it)!! })!!.level)
    }

    @Test
    fun `place_details single match returns found detail with the business phone`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(validatedArgs(tool, """{"query":"Jumbo"}"""), scope.context())

        val place = json(result).getJSONObject("place")
        assertEquals("found", json(result).getString("status"))
        assertEquals("Jumbo Centrum", place.getString("name"))
        assertFalse("model views never leak lat/lon", place.has("lat") || place.has("lon"))
        assertEquals("+31 20 555 0140", place.getString("phone"))
        assertTrue(place.getBoolean("has_phone"))
    }

    @Test
    fun `place_details ref upgrades a summary within the detail budget`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = PlaceDetailsTool(ports.places)
        val search = tool.execute(validatedArgs(tool, """{"query":"Albert Heijn"}"""), scope.context())
        val ref = json(search).getJSONArray("matches").getJSONObject(1).getString("ref")

        val upgraded = tool.execute(validatedArgs(tool, """{"ref":"$ref"}"""), scope.context())

        val place = json(upgraded).getJSONObject("place")
        assertEquals("found", json(upgraded).getString("status"))
        assertEquals("22:00", place.getString("closes_at"))
        val stored = scope.entities.place(com.bydmate.app.assistant.entities.EntityRef.parseOrNull(ref)!!)
        assertEquals(EntityLevel.DETAIL, stored!!.level)
        assertEquals("+31 20 555 0102", stored.phone)
    }

    @Test
    fun `place_details not found and backend failures map to statuses`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = PlaceDetailsTool(ports.places)

        val missing = tool.execute(validatedArgs(tool, """{"query":"Nowhereville"}"""), scope.context())
        assertFalse(missing.ok)
        assertEquals("not_found", missing.status)

        ports.places.failure = PortFailure.TIMEOUT
        val timedOut = tool.execute(validatedArgs(tool, """{"query":"Albert Heijn"}"""), scope.context())
        assertEquals("timeout", timedOut.status)

        ports.places.failure = PortFailure.NO_LOCATION
        val noLocation = tool.execute(validatedArgs(tool, """{"query":"Albert Heijn"}"""), scope.context())
        assertEquals("no_location", noLocation.status)
    }

    @Test
    fun `place_details unknown ref is not found`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = PlaceDetailsTool(ports.places)
        val result = tool.execute(validatedArgs(tool, """{"ref":"p9"}"""), scope.context())
        assertEquals("not_found", result.status)
    }

    @Test
    fun `find_chargers filters by network and minimum power`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = FindChargersTool(ports.chargers)

        val fast = tool.execute(validatedArgs(tool, """{"network":"Fastned"}"""), scope.context())
        assertEquals("found", json(fast).getString("status"))
        assertEquals("Fastned Damrak", json(fast).getJSONObject("place").getString("name"))
        assertEquals(300.0, json(fast).getJSONObject("place").getDouble("power_kw"), 0.0)

        val powerful = tool.execute(validatedArgs(tool, """{"min_kw":300}"""), scope.context())
        assertEquals("multiple", json(powerful).getString("status"))
        assertEquals(2, json(powerful).getJSONArray("matches").length())
    }

    @Test
    fun `find_chargers forwards the fallback hint on found and multiple results`() = runTest {
        // A9: when the service fell back from the route corridor to the destination or
        // the car, its honest hint must reach the model on both success shapes.
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = FindChargersTool(ports.chargers)
        ports.chargers.hint = "No route corridor was available; these stations are near the car."

        val found = tool.execute(validatedArgs(tool, """{"network":"Fastned"}"""), scope.context())
        assertEquals("found", json(found).getString("status"))
        assertEquals(
            "No route corridor was available; these stations are near the car.",
            json(found).getString("hint"),
        )

        val multiple = tool.execute(validatedArgs(tool, """{}"""), scope.context())
        assertEquals("multiple", json(multiple).getString("status"))
        assertEquals(
            "No route corridor was available; these stations are near the car.",
            json(multiple).getString("hint"),
        )
    }

    @Test
    fun `find_chargers without a fallback hint stays hint-free`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = FindChargersTool(ports.chargers)

        val result = tool.execute(validatedArgs(tool, """{"network":"Fastned"}"""), scope.context())

        assertFalse("an honored search must not invent a hint", json(result).has("hint"))
    }

    @Test
    fun `find_chargers registers charger places and never draws`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = FindChargersTool(ports.chargers)
        tool.execute(validatedArgs(tool, """{}"""), scope.context())
        val stored = scope.entities.all().filterIsInstance<Entity.Place>()
        assertEquals(3, stored.size)
        assertTrue(stored.all { it.isCharger })
        assertEquals(EntityKind.PLACE, stored.first().ref.kind)
    }

    @Test
    fun `get_weather registers a weather entity and returns its view`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = GetWeatherTool(ports.weather)

        val result = tool.execute(validatedArgs(tool, """{}"""), scope.context())

        val weather = json(result).getJSONObject("weather")
        assertEquals("found", json(result).getString("status"))
        assertEquals("w1", weather.getString("ref"))
        assertEquals("Amsterdam", weather.getString("where"))
        assertEquals(18.0, weather.getJSONObject("now").getDouble("temp_c"), 0.0)
        val stored = scope.entities.weather(com.bydmate.app.assistant.entities.EntityRef.parseOrNull("w1")!!)
        assertEquals(EntityLevel.DETAIL, stored!!.level)
        assertEquals("Amsterdam", stored.location)
    }

    @Test
    fun `get_weather destination_unknown maps to the typed status with an English hint`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = GetWeatherTool(ports.weather)
        ports.weather.failure = PortFailure.DESTINATION_UNKNOWN

        val result = tool.execute(validatedArgs(tool, """{"where":"destination"}"""), scope.context())

        assertEquals("destination", ports.weather.requests.single().where)
        assertFalse(result.ok)
        assertEquals("destination_unknown", result.status)
        val hint = json(result).getString("hint")
        assertEquals(
            "The active route's destination is hidden by the navigator. " +
                "Ask the driver for a town or use here.",
            hint,
        )
        assertFalse("model-facing hint stays English", hint.any { it in '\u0400'..'\u04FF' })
    }

    @Test
    fun `get_weather other failure mappings are unchanged`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = GetWeatherTool(ports.weather)
        val cases = listOf(
            PortFailure.NOT_FOUND to "not_found",
            PortFailure.NO_LOCATION to "no_location",
            PortFailure.KEY_MISSING to "key_missing",
            PortFailure.TIMEOUT to "timeout",
            PortFailure.UNAVAILABLE to "unavailable",
            // No active route still falls through to the generic failure, unchanged.
            PortFailure.NO_ROUTE to "failed",
        )
        for ((failure, expectedStatus) in cases) {
            ports.weather.failure = failure
            val result = tool.execute(validatedArgs(tool, """{"where":"destination"}"""), scope.context())
            assertEquals("$failure status", expectedStatus, result.status)
            assertFalse("$failure is a failure", result.ok)
        }
        ports.weather.failure = PortFailure.NOT_FOUND
        val notFound = tool.execute(validatedArgs(tool, """{"where":"destination"}"""), scope.context())
        assertEquals(
            "No weather was found for that place. Ask the driver for a town or use here.",
            json(notFound).getString("hint"),
        )
    }

    @Test
    fun `capability tools without a scope fail as internal error`() = runTest {
        val ports = FakePorts()
        val tool = PlaceDetailsTool(ports.places)
        val bare = ToolContext(com.bydmate.app.assistant.tools.ToolOrigin.VOICE)
        val result = tool.execute(validatedArgs(tool, """{"query":"Albert Heijn"}"""), bare)
        assertEquals("internal_error", result.status)
    }
}
