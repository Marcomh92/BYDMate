package com.bydmate.app.assistant.capabilities.places

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PortFailure
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `place_details{ref}` refresh contract (D5.5): a summary ref whose re-lookup fails, is ambiguous
 * or times out returns the stored entity in the detail view with its phone and a
 * "could not be refreshed" hint, never a failure that discards the phone already found. A
 * successful refresh still upgrades the summary to a detail entity.
 */
class PlaceDetailsToolTest {

    private fun storedPlace(
        scope: ScopeFixture,
        level: EntityLevel = EntityLevel.SUMMARY,
        phone: String? = "06 12345678",
        providerId: String? = "brave:abc",
    ): Entity.Place {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = Entity.Place(
            ref = ref,
            level = level,
            provenance = Provenance("place_details", "brave", scope.turnId),
            name = "Cafe Central",
            address = "Damrak 1, Amsterdam",
            lat = 52.37,
            lon = 4.89,
            phone = phone,
            providerId = providerId,
        )
        scope.entities.put(entity)
        return entity
    }

    private fun placeJson(result: com.bydmate.app.assistant.tools.ToolResult): JSONObject =
        JSONObject(result.json).getJSONObject("place")

    @Test
    fun `ref refresh failures return the stored summary with its phone and a not-refreshed hint`() = runTest {
        for (failure in listOf(PortFailure.FAILED, PortFailure.NOT_FOUND, PortFailure.TIMEOUT)) {
            val ports = FakePorts()
            ports.places.detailsFailure = failure
            val scope = ScopeFixture()
            val stored = storedPlace(scope)
            val tool = PlaceDetailsTool(ports.places)

            val result = tool.execute(
                validatedArgs(tool, """{"ref":"${stored.ref.value}"}"""),
                scope.context(),
            )

            assertTrue("$failure must not fail the ref call: ${result.json}", result.ok)
            assertEquals("found", result.status)
            assertTrue(
                "hint must say the details could not be refreshed: ${result.hint}",
                result.hint?.contains("could not be refreshed") == true,
            )
            assertEquals("06 12345678", placeJson(result).getString("phone"))
            assertTrue(placeJson(result).getBoolean("has_phone"))
            assertEquals(
                "a failed refresh leaves the summary a summary so a later ref retries",
                EntityLevel.SUMMARY,
                scope.entities.place(stored.ref)?.level,
            )
        }
    }

    @Test
    fun `ref refresh timeout returns the stored summary with its phone and hint`() = runTest {
        val ports = FakePorts()
        ports.places.detailsDelayMs = 10_000L
        val scope = ScopeFixture()
        val stored = storedPlace(scope)
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${stored.ref.value}"}"""),
            scope.context(),
        )

        assertTrue(result.ok)
        assertEquals("found", result.status)
        assertTrue(result.hint?.contains("could not be refreshed") == true)
        assertEquals("06 12345678", placeJson(result).getString("phone"))
        assertEquals(EntityLevel.SUMMARY, scope.entities.place(stored.ref)?.level)
    }

    @Test
    fun `ref refresh success upgrades the summary to a detail entity`() = runTest {
        val ports = FakePorts()
        ports.places.records = listOf(
            PlaceRecord(
                providerId = "brave:abc",
                name = "Cafe Central",
                address = "Damrak 1, Amsterdam",
                lat = 52.37,
                lon = 4.89,
                phone = "+31 20 555 0999",
            ),
        )
        val scope = ScopeFixture()
        val stored = storedPlace(scope)
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${stored.ref.value}"}"""),
            scope.context(),
        )

        assertTrue(result.ok)
        assertEquals("found", result.status)
        assertNull("a successful refresh carries no not-refreshed hint", result.hint)
        assertEquals("+31 20 555 0999", placeJson(result).getString("phone"))
        val upgraded = scope.entities.place(stored.ref)!!
        assertEquals(EntityLevel.DETAIL, upgraded.level)
        assertEquals("+31 20 555 0999", upgraded.phone)
    }

    @Test
    fun `summary ref without a provider id upgrades from the stored fields without a refresh call`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val stored = storedPlace(scope, providerId = null)
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${stored.ref.value}"}"""),
            scope.context(),
        )

        assertTrue(result.ok)
        assertNull(result.hint)
        assertEquals("06 12345678", placeJson(result).getString("phone"))
        assertTrue("no refresh may be attempted without a provider id", ports.places.detailsRequests.isEmpty())
        assertEquals(EntityLevel.DETAIL, scope.entities.place(stored.ref)?.level)
    }

    @Test
    fun `detail ref returns the stored phone without a refresh call`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val stored = storedPlace(scope, level = EntityLevel.DETAIL)
        val tool = PlaceDetailsTool(ports.places)

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${stored.ref.value}"}"""),
            scope.context(),
        )

        assertTrue(result.ok)
        assertEquals("06 12345678", placeJson(result).getString("phone"))
        assertTrue("a detail ref must not re-lookup", ports.places.detailsRequests.isEmpty())
    }
}
