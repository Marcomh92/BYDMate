package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `call` by ref and by name through the AV-04 gate (Sections 4.7, 4.9; scenarios S3-S6, S27). */
class CallToolTest {

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun putContact(scope: ScopeFixture, providerId: String, name: String, numbers: List<com.bydmate.app.assistant.entities.Entity.ContactNumber>): EntityRef {
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        scope.entities.put(
            com.bydmate.app.assistant.entities.Entity.Contact(
                ref = ref,
                level = com.bydmate.app.assistant.entities.EntityLevel.DETAIL,
                provenance = com.bydmate.app.assistant.entities.Provenance("contact_details", "fake-contacts", scope.turnId),
                name = name,
                lookupKey = providerId,
                numbers = numbers,
            ),
        )
        return ref
    }

    private fun putPlace(scope: ScopeFixture, phone: String?): EntityRef {
        val ref = scope.entities.allocate(EntityKind.PLACE)
        scope.entities.put(
            com.bydmate.app.assistant.entities.Entity.Place(
                ref = ref,
                level = com.bydmate.app.assistant.entities.EntityLevel.DETAIL,
                provenance = com.bydmate.app.assistant.entities.Provenance("place_details", "fake-places", scope.turnId),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = phone,
                openNow = true,
                closesAt = "22:00",
            ),
        )
        return ref
    }

    @Test
    fun `call by presented ref dials through pendingDial and ends the turn`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = putPlace(scope, phone = "+31 20 555 0102")
        scope.presentOnCard(ref)
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())

        assertEquals("calling", result.status)
        assertTrue("calling ends the turn", result.endsTurn)
        assertEquals("Albert Heijn Damrak", json(result).getString("name"))
        val pending = next.scope.pendingDial()
        assertNotNull("harness side channel carries the dial", pending)
        assertEquals("+31205550102", pending!!.number)
        assertEquals(DialMode.CALL, pending.mode)
        assertTrue("the tool itself never dials", ports.dialer.dialedNumbers.isEmpty())
        assertEquals(listOf("+31205550102"), ports.dialer.preflightedNumbers)
    }

    @Test
    fun `call by unpresented ref needs confirmation and stages a proposal`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = putPlace(scope, phone = "+31 20 555 0102")
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), scope.context())

        assertEquals("needs_confirmation", result.status)
        assertFalse(result.endsTurn)
        assertTrue(json(result).getString("hint").contains("Call Albert Heijn Damrak?"))
        val proposal = scope.gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        assertNotNull(proposal)
        assertNull(scope.scope.pendingDial())
        assertTrue(ports.dialer.dialedNumbers.isEmpty())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
    }

    @Test
    fun `call by name with several numbers asks choose_number`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Anna"}"""), scope.context())

        assertEquals("choose_number", result.status)
        val body = json(result)
        assertEquals("Anna de Vries", body.getString("name"))
        val numbers = body.getJSONArray("numbers")
        assertEquals(2, numbers.length())
        assertEquals("4821", numbers.getJSONObject(0).getString("last4"))
        assertFalse("masked payload must not leak raw numbers", body.toString().contains("1234 4821"))
        val ref = EntityRef.parseOrNull(body.getString("ref"))!!
        val proposal = scope.gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        assertNotNull("choose_number gate regression: proposal must be open", proposal)
        assertEquals(SensitiveActionKind.CALL, proposal!!.action)
        assertEquals(ActionTarget.Entity(ref), proposal.target)
        assertEquals(com.bydmate.app.assistant.safety.ProposalState.STAGED, proposal.state)
    }

    @Test
    fun `call by name then by ref with a number label completes the dial`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val asked = tool.execute(validatedArgs(tool, """{"name":"Anna"}"""), scope.context())
        val ref = json(asked).getString("ref")
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(EntityRef.parseOrNull(ref)!!))
        val next = scope.nextTurn()

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"$ref","number":"mobile"}"""),
            next.context(),
        )

        assertEquals("calling", result.status)
        assertTrue(result.endsTurn)
        assertEquals("Anna de Vries", json(result).getString("name"))
        assertEquals("mobile", json(result).getString("number"))
        assertEquals("+31612344821", next.scope.pendingDial()!!.number)
        assertEquals("mobile", next.scope.pendingDial()!!.label)
    }

    @Test
    fun `call by name with several contacts returns multiple`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context())

        assertEquals("multiple", result.status)
        val matches = json(result).getJSONArray("matches")
        assertEquals(3, matches.length())
        assertEquals("Jan de Vries", matches.getJSONObject(0).getString("name"))
        assertEquals("Jan Bakker", matches.getJSONObject(1).getString("name"))
        assertEquals("Jan Smit", matches.getJSONObject(2).getString("name"))
    }

    @Test
    fun `call picked contact after multiple dials without another confirmation`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val multiple = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context())
        val bakkerRef = json(multiple).getJSONArray("matches").getJSONObject(1).getString("ref")
        val next = scope.nextTurn()
        next.presentByPick(EntityRef.parseOrNull(bakkerRef)!!)

        val result = tool.execute(validatedArgs(tool, """{"ref":"$bakkerRef"}"""), next.nextTurn().context())

        assertEquals("calling", result.status)
        assertEquals("Jan Bakker", json(result).getString("name"))
    }

    @Test
    fun `spoken multiple without a list still needs confirmation`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val multiple = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context())
        val bakkerRef = json(multiple).getJSONArray("matches").getJSONObject(1).getString("ref")
        val next = scope.nextTurn()
        // The model named the three Jans in its reply but showed no list: no presentation recorded.
        val result = tool.execute(validatedArgs(tool, """{"ref":"$bakkerRef"}"""), next.context())

        assertEquals("needs_confirmation", result.status)
        assertNull(next.scope.pendingDial())
    }

    @Test
    fun `call by place name resolves through places when no contact matches`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak","kind":"place"}"""),
            scope.context(),
        )

        assertEquals("needs_confirmation", result.status)
        assertEquals("Albert Heijn Damrak", json(result).getString("name"))
        assertTrue(ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `call with unknown name is not_found and with no number is no_number`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val missing = tool.execute(validatedArgs(tool, """{"name":"Zzz Nobody"}"""), scope.context())
        assertEquals("not_found", missing.status)

        val eveRef = putContact(scope, "eve-no-number", "Eve NoNumber", emptyList())
        scope.presentOnCard(eveRef)
        val noNumber = tool.execute(validatedArgs(tool, """{"ref":"${eveRef.value}"}"""), scope.nextTurn().context())
        assertEquals("no_number", noNumber.status)
    }

    @Test
    fun `call rejects a number for a place and unknown refs`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val ref = putPlace(scope, phone = "+31 20 555 0102")

        val withNumber = tool.execute(
            validatedArgs(tool, """{"ref":"${ref.value}","number":"mobile"}"""),
            scope.context(),
        )
        assertEquals("invalid_args", withNumber.status)

        val unknown = tool.execute(validatedArgs(tool, """{"ref":"p99"}"""), scope.context())
        assertEquals("unknown_ref", unknown.status)
    }

    @Test
    fun `preflight failures keep the turn alive instead of calling`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val ref = putPlace(scope, phone = "+31 20 555 0102")
        scope.presentOnCard(ref)
        val next = scope.nextTurn()

        ports.dialer.preflightResult = DialPreflight.PermissionDenied
        val denied = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())
        assertEquals("permission_denied", denied.status)
        assertFalse(denied.endsTurn)
        assertNull(next.scope.pendingDial())

        ports.dialer.preflightResult = DialPreflight.Failed
        val failed = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())
        assertEquals("call_failed", failed.status)
        assertFalse(failed.endsTurn)
    }

    @Test
    fun `dial screen only preflight returns dial opened with the dial screen mode`() = runTest {
        val ports = FakePorts()
        ports.dialer.preflightResult = DialPreflight.DialScreenOnly
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val ref = putPlace(scope, phone = "+31 20 555 0102")
        scope.presentOnCard(ref)
        val next = scope.nextTurn()

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())

        assertEquals("dial_opened", result.status)
        assertTrue(result.endsTurn)
        assertEquals(DialMode.DIAL_SCREEN, next.scope.pendingDial()!!.mode)
    }

    @Test
    fun `a second call in the same turn is already called`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val first = putPlace(scope, phone = "+31 20 555 0102")
        val secondRef = scope.entities.allocate(EntityKind.PLACE)
        scope.entities.put(
            com.bydmate.app.assistant.entities.Entity.Place(
                ref = secondRef,
                level = com.bydmate.app.assistant.entities.EntityLevel.DETAIL,
                provenance = com.bydmate.app.assistant.entities.Provenance("place_details", "fake-places", scope.turnId),
                name = "Jumbo Centrum",
                phone = "+31 20 555 0140",
            ),
        )
        scope.presentOnCard(first)
        scope.presentOnCard(secondRef)
        val next = scope.nextTurn()

        val placed = tool.execute(validatedArgs(tool, """{"ref":"${first.value}"}"""), next.context())
        assertEquals("calling", placed.status)
        val again = tool.execute(validatedArgs(tool, """{"ref":"${secondRef.value}"}"""), next.context())
        assertEquals("already_called", again.status)
    }

    @Test
    fun `always confirm calls setting forces confirmation after presentation`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture(confirmAllCalls = true)
        val ref = putPlace(scope, phone = "+31 20 555 0102")
        scope.presentOnCard(ref)
        val next = scope.nextTurn().copyScope(confirmAllCalls = true)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())
        assertEquals("needs_confirmation", result.status)
    }

    @Test
    fun `contact details found masks numbers and multiple carries summaries`() = runTest {
        val ports = FakePorts()
        val tool = ContactDetailsTool(ports.contacts)
        val scope = ScopeFixture()

        val found = tool.execute(validatedArgs(tool, """{"query":"Anna"}"""), scope.context())
        val contact = json(found).getJSONObject("contact")
        assertEquals("found", json(found).getString("status"))
        assertEquals("Anna de Vries", contact.getString("name"))
        assertTrue(contact.getBoolean("has_address"))
        assertFalse(contact.toString().contains("1234 4821"))

        val many = tool.execute(validatedArgs(tool, """{"query":"Jan"}"""), scope.context())
        assertEquals("multiple", json(many).getString("status"))
        assertEquals(3, json(many).getJSONArray("matches").length())
    }

    @Test
    fun `call by summary ref forwards the stored coordinates to the details lookup`() = runTest {
        val ports = FakePorts()
        ports.places.records = listOf(
            PlaceRecord(
                providerId = "ah-centraal",
                name = "Albert Heijn Centraal Station",
                address = "Stationsplein 1, Amsterdam",
                lat = 52.3741,
                lon = 4.8992,
                phone = "+31 20 555 0102",
            ),
        )
        val scope = ScopeFixture()
        val ref = scope.entities.allocate(EntityKind.PLACE)
        scope.entities.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.SUMMARY,
                provenance = Provenance(
                    "place_details",
                    "fake-places",
                    scope.turnId,
                ),
                name = "Albert Heijn Centraal Station",
                address = "Stationsplein 1, Amsterdam",
                lat = 52.3741,
                lon = 4.8992,
                phone = null,
                providerId = "ah-centraal",
            ),
        )
        scope.presentOnCard(ref)
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())

        assertEquals("calling", result.status)
        val request = ports.places.detailsRequests.single()
        assertEquals("ah-centraal", request.providerId)
        assertEquals(52.3741, request.lat!!, 1e-9)
        assertEquals(4.8992, request.lon!!, 1e-9)
    }

    private fun ScopeFixture.copyScope(confirmAllCalls: Boolean): ScopeFixture = ScopeFixture(
        turnId = turnId,
        driverSource = driverSource,
        confirmAllCalls = confirmAllCalls,
        entities = entities,
        clock = clock,
        presentationLog = presentationLog,
        gate = gate,
        memoryGuard = memoryGuard,
    )

}
