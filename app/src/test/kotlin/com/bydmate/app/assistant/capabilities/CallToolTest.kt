package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.contacts.ContactDetailsTool
import com.bydmate.app.assistant.capabilities.phone.CallTool
import com.bydmate.app.assistant.capabilities.places.PlaceDetailsTool
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PortFailure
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

/** `call` by ref and by name through the AV-04 gate (Sections 4.7, 4.8, 4.9; scenarios S3-S6, S27). */
@Suppress("LargeClass") // one call decision tree (ref/name, gate, fall-through, reuse) over shared FakePorts/ScopeFixture wiring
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
        assertEquals("+31 20 555 0102", pending!!.number)
        assertEquals(DialMode.CALL, pending.mode)
        assertTrue("the tool itself never dials", ports.dialer.dialedNumbers.isEmpty())
        assertEquals(listOf("+31 20 555 0102"), ports.dialer.preflightedNumbers)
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
        assertEquals("+31 6 1234 4821", next.scope.pendingDial()!!.number)
        assertEquals("mobile", next.scope.pendingDial()!!.label)
    }

    @Test
    fun `call by name with several contacts returns multiple`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context())

        assertEquals("multiple", result.status)
        assertEquals(
            "$clearContactRule Ask which one and name the differences in one question, or show_list with these refs; " +
                "then call again with the chosen ref.",
            json(result).getString("hint"),
        )
        val matches = json(result).getJSONArray("matches")
        assertEquals(3, matches.length())
        assertEquals("Jan de Vries", matches.getJSONObject(0).getString("name"))
        assertEquals("Jan Bakker", matches.getJSONObject(1).getString("name"))
        assertEquals("Jan Smit", matches.getJSONObject(2).getString("name"))
    }

    @Test
    fun `call multiple with cards off asks aloud naming the differences`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context(cardsEnabled = false))

        assertEquals("multiple", result.status)
        assertEquals(
            "$clearContactRule Ask which one aloud and name the differences in one question, " +
                "then call again with the chosen ref.",
            json(result).getString("hint"),
        )
    }

    private val clearContactRule =
        "Judge who is meant from all you know: the driver's words, this conversation, what you " +
            "remember about their people. If clear, call again with that ref right away without asking. " +
            "A contact named exactly as asked is usually meant over one only mentioning that word, " +
            "unless context points elsewhere. If the driver then says it is someone else, use another " +
            "of these refs. If unclear:"

    private fun namedContact(providerId: String, name: String) = ContactDetailsRecord(
        providerId = providerId,
        name = name,
        numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 1000 0001")),
    )

    @Test
    fun `an exact name does not narrow the matches and each picked ref is confirmed on its own`() = runTest {
        val ports = FakePorts()
        ports.contacts.contacts = listOf(
            namedContact("mum", "Mother"),
            namedContact("john", "John Smith - friend mother"),
            namedContact("anna", "Anna - friend mother"),
        )
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Mother"}"""), scope.context())

        assertEquals("multiple", result.status)
        val matches = json(result).getJSONArray("matches")
        assertEquals(
            listOf("Mother", "John Smith - friend mother", "Anna - friend mother"),
            (0 until matches.length()).map { matches.getJSONObject(it).getString("name") },
        )
        assertEquals(3, json(result).getInt("total_found"))
        assertTrue("the app must not pick a contact itself", ports.contacts.detailsRequests.isEmpty())
        assertNull(scope.scope.pendingDial())

        val mumRef = matches.getJSONObject(0).getString("ref")
        val picked = tool.execute(validatedArgs(tool, """{"ref":"$mumRef"}"""), scope.context())

        assertEquals("needs_confirmation", picked.status)
        assertEquals("Mother", json(picked).getString("name"))
        assertNull(scope.scope.pendingDial())

        // The question about Mother was on screen; that must not allow a call to anyone else.
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(EntityRef.parseOrNull(mumRef)!!))
        val next = scope.nextTurn()
        val johnRef = matches.getJSONObject(1).getString("ref")
        val corrected = tool.execute(validatedArgs(tool, """{"ref":"$johnRef"}"""), next.context())

        assertEquals("needs_confirmation", corrected.status)
        assertEquals("John Smith - friend mother", json(corrected).getString("name"))
        assertNull(next.scope.pendingDial())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(ports.dialer.dialedNumbers.isEmpty())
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

    @Test
    fun `call by name reuses the same contact ref on a confirmation retry and dials`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val asked = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), scope.context())

        assertEquals("needs_confirmation", asked.status)
        val ref = EntityRef.parseOrNull(json(asked).getString("ref"))!!
        assertFalse("masked payload must not leak the raw number", asked.json.contains("5555 3302"))
        assertFalse("masked payload must not leak the lookup key", asked.json.contains("jan-bakker"))
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        val next = scope.nextTurn()

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), next.context())

        assertEquals("calling", result.status)
        assertTrue(result.endsTurn)
        assertEquals("Jan Bakker", json(result).getString("name"))
        assertEquals("+31 6 5555 3302", next.scope.pendingDial()!!.number)
        val contacts = scope.entities.all().filterIsInstance<Entity.Contact>()
        assertEquals(1, contacts.size)
        assertEquals(ref, contacts.single().ref)
        // The tool preflights the dial but never dials itself; the harness side channel carries it.
        assertEquals(listOf("+31 6 5555 3302"), ports.dialer.preflightedNumbers)
        assertTrue("the tool itself never dials", ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `repeated contact multiple reuses refs and a narrowed by-name call dials the listed ref`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val first = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), scope.context())
        assertEquals("multiple", first.status)
        val firstRefs = (0 until 3).map { json(first).getJSONArray("matches").getJSONObject(it).getString("ref") }
        assertFalse("multiple payload must not leak raw numbers", first.json.contains("5555 330"))
        assertFalse("multiple payload must not leak lookup keys", first.json.contains("jan-bakker"))

        val repeatTurn = scope.nextTurn()
        val repeated = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), repeatTurn.context())
        assertEquals("multiple", repeated.status)
        val repeatedRefs = (0 until 3).map { json(repeated).getJSONArray("matches").getJSONObject(it).getString("ref") }
        assertEquals(firstRefs, repeatedRefs)
        assertEquals(3, scope.entities.all().filterIsInstance<Entity.Contact>().size)

        val narrowed = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), repeatTurn.context())
        assertEquals("needs_confirmation", narrowed.status)
        assertEquals(firstRefs[1], json(narrowed).getString("ref"))
        val bakkerRef = EntityRef.parseOrNull(firstRefs[1])!!
        repeatTurn.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(bakkerRef))
        val dialTurn = repeatTurn.nextTurn()

        val dialed = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), dialTurn.context())

        assertEquals("calling", dialed.status)
        assertEquals("+31 6 5555 3302", dialTurn.scope.pendingDial()!!.number)
        assertEquals(3, scope.entities.all().filterIsInstance<Entity.Contact>().size)
    }

    @Test
    fun `call by name reuses a contact stored by contact_details and dials after presentation`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = ContactDetailsTool(ports.contacts)
        val found = detailsTool.execute(validatedArgs(detailsTool, """{"query":"Jan Bakker"}"""), scope.context())
        assertEquals("found", found.status)
        val contactJson = json(found).getJSONObject("contact")
        assertEquals("3302", contactJson.getJSONArray("numbers").getJSONObject(0).getString("last4"))
        assertFalse("contact_details must mask raw numbers", found.json.contains("5555 3302"))
        val ref = EntityRef.parseOrNull(contactJson.getString("ref"))!!
        scope.presentOnCard(ref)
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), next.context())

        assertEquals("calling", result.status)
        assertEquals("Jan Bakker", json(result).getString("name"))
        assertEquals("+31 6 5555 3302", next.scope.pendingDial()!!.number)
        val contacts = scope.entities.all().filterIsInstance<Entity.Contact>()
        assertEquals(1, contacts.size)
        assertEquals(ref, contacts.single().ref)
    }

    @Test
    fun `call by name reuses a place stored by place_details without allocating a new ref`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = PlaceDetailsTool(ports.places)
        val found = detailsTool.execute(
            validatedArgs(detailsTool, """{"query":"Albert Heijn Damrak"}"""),
            scope.context(),
        )
        assertEquals("found", found.status)
        val placeJson = json(found).getJSONObject("place")
        assertEquals("+31 20 555 0102", placeJson.getString("phone"))
        assertFalse("place_details must not leak the provider id", found.json.contains("ah-damrak"))
        val ref = EntityRef.parseOrNull(placeJson.getString("ref"))!!
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak","kind":"place"}"""),
            next.context(),
        )

        assertEquals("needs_confirmation", result.status)
        assertEquals(ref.value, json(result).getString("ref"))
        val places = scope.entities.all().filterIsInstance<Entity.Place>()
        assertEquals(1, places.size)
        assertEquals(ref, places.single().ref)
        assertEquals(EntityLevel.DETAIL, places.single().level)
        assertFalse("call payload must not leak the provider id", result.json.contains("ah-damrak"))
    }

    @Test
    fun `call by place name reuses its ref on repeat and dials after the proposal is shown`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val asked = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak","kind":"place"}"""),
            scope.context(),
        )
        assertEquals("needs_confirmation", asked.status)
        val ref = EntityRef.parseOrNull(json(asked).getString("ref"))!!
        assertFalse("masked payload must not leak the raw phone", asked.json.contains("555 0102"))
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        val next = scope.nextTurn()

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak","kind":"place"}"""),
            next.context(),
        )

        assertEquals("calling", result.status)
        assertTrue(result.endsTurn)
        assertEquals("+31 20 555 0102", next.scope.pendingDial()!!.number)
        val places = scope.entities.all().filterIsInstance<Entity.Place>()
        assertEquals(1, places.size)
        assertEquals(ref, places.single().ref)
    }

    @Test
    fun `repeated place multiple reuses the same refs without new entities`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val first = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn","kind":"place"}"""),
            scope.context(),
        )
        assertEquals("multiple", first.status)
        val matches = json(first).getJSONArray("matches")
        assertEquals(3, matches.length())
        val firstRefs = (0 until 3).map { matches.getJSONObject(it).getString("ref") }
        assertFalse("multiple payload must not leak raw phones", first.json.contains("555 010"))
        assertFalse("multiple payload must not leak provider ids", first.json.contains("ah-damrak"))

        val repeated = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn","kind":"place"}"""),
            scope.nextTurn().context(),
        )

        assertEquals("multiple", repeated.status)
        val repeatedRefs = (0 until 3).map { json(repeated).getJSONArray("matches").getJSONObject(it).getString("ref") }
        assertEquals(firstRefs, repeatedRefs)
        assertEquals(3, scope.entities.all().filterIsInstance<Entity.Place>().size)
    }

    @Test
    fun `open lookup falls through to places on non-permission contacts search failures`() = runTest {
        for (failure in listOf(PortFailure.FAILED, PortFailure.TIMEOUT, PortFailure.UNAVAILABLE)) {
            val ports = FakePorts()
            ports.contacts.failure = failure
            val tool = CallTool(ports.contacts, ports.places, ports.dialer)
            val scope = ScopeFixture()

            val result = tool.execute(validatedArgs(tool, """{"name":"Albert Heijn Damrak"}"""), scope.context())

            assertEquals("$failure must fall through to the place", "needs_confirmation", result.status)
            assertEquals("Albert Heijn Damrak", json(result).getString("name"))
            assertEquals(
                "$failure must be searched in contacts first",
                listOf("Albert Heijn Damrak" to 5),
                ports.contacts.searchQueries,
            )
            assertEquals(1, ports.places.searchRequests.size)
            assertTrue("gate-blocked fall-through must not preflight", ports.dialer.preflightedNumbers.isEmpty())
            assertTrue(ports.dialer.dialedNumbers.isEmpty())
        }
    }

    @Test
    fun `contact-only lookup keeps a non-permission contacts failure and never searches places`() = runTest {
        val ports = FakePorts()
        ports.contacts.failure = PortFailure.TIMEOUT
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Albert Heijn Damrak","kind":"contact"}"""),
            scope.context(),
        )

        assertEquals("timeout", result.status)
        assertTrue("a contact-only lookup has no place fallback", ports.places.searchRequests.isEmpty())
        assertTrue(scope.entities.all().isEmpty())
    }

    @Test
    fun `open lookup with a non-permission details failure falls through and resolves the place`() = runTest {
        for (failure in listOf(PortFailure.FAILED, PortFailure.TIMEOUT, PortFailure.UNAVAILABLE)) {
            val ports = FakePorts()
            ports.contacts.contacts = listOf(
                ContactDetailsRecord(
                    providerId = "ah-damrak-contact",
                    name = "Albert Heijn Damrak",
                    numbers = listOf(Entity.ContactNumber(label = "mobile", number = "+31 6 9999 0001")),
                ),
            )
            ports.contacts.detailsFailure = failure
            val tool = CallTool(ports.contacts, ports.places, ports.dialer)
            val scope = ScopeFixture()

            val result = tool.execute(validatedArgs(tool, """{"name":"Albert Heijn Damrak"}"""), scope.context())

            assertEquals("$failure details must fall through to the place", "needs_confirmation", result.status)
            assertEquals("Albert Heijn Damrak", json(result).getString("name"))
            assertEquals(listOf("ah-damrak-contact"), ports.contacts.detailsRequests)
            assertEquals(1, ports.places.searchRequests.size)
            assertFalse("fall-through result must not leak the contact number", result.json.contains("9999 0001"))
            val places = scope.entities.all().filterIsInstance<Entity.Place>()
            assertEquals(1, places.size)
            assertTrue(scope.entities.all().filterIsInstance<Entity.Contact>().isEmpty())
            assertTrue("gate-blocked fall-through must not preflight", ports.dialer.preflightedNumbers.isEmpty())
        }
    }

    @Test
    fun `permission denied on an open lookup does not fall through to places`() = runTest {
        val ports = FakePorts()
        ports.contacts.failure = PortFailure.PERMISSION_DENIED
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Albert Heijn Damrak"}"""), scope.context())

        assertEquals("permission_denied", result.status)
        assertFalse(result.endsTurn)
        assertTrue("denied contacts must not silently become a place search", ports.places.searchRequests.isEmpty())
        assertTrue(scope.entities.all().isEmpty())
        assertTrue(ports.dialer.dialedNumbers.isEmpty())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
    }

    @Test
    fun `permission denied on a single-match details lookup stays honest on an open lookup`() = runTest {
        val ports = FakePorts()
        ports.contacts.detailsFailure = PortFailure.PERMISSION_DENIED
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), scope.context())

        assertEquals("permission_denied", result.status)
        assertEquals(listOf("jan-bakker"), ports.contacts.detailsRequests)
        assertTrue("denied details must not fall through to places", ports.places.searchRequests.isEmpty())
        assertTrue(scope.entities.all().isEmpty())
    }

    @Test
    fun `always confirm calls still needs confirmation on the reused-ref by-name path`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = ContactDetailsTool(ports.contacts)
        val found = detailsTool.execute(validatedArgs(detailsTool, """{"query":"Jan Bakker"}"""), scope.context())
        val ref = EntityRef.parseOrNull(json(found).getJSONObject("contact").getString("ref"))!!
        scope.presentOnCard(ref)
        val next = scope.nextTurn().copyScope(confirmAllCalls = true)
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), next.context())

        assertEquals("needs_confirmation", result.status)
        assertEquals(ref.value, json(result).getString("ref"))
        assertNull(next.scope.pendingDial())
        assertEquals(1, scope.entities.all().filterIsInstance<Entity.Contact>().size)
    }

    @Test
    fun `by-name call does not dial on a presentation older than ten minutes`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = ContactDetailsTool(ports.contacts)
        val found = detailsTool.execute(validatedArgs(detailsTool, """{"query":"Jan Bakker"}"""), scope.context())
        val ref = EntityRef.parseOrNull(json(found).getJSONObject("contact").getString("ref"))!!
        scope.presentOnCard(ref)
        scope.clock.advance(600_001L)
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), next.context())

        assertEquals("needs_confirmation", result.status)
        assertEquals(ref.value, json(result).getString("ref"))
        assertNull(next.scope.pendingDial())
        assertEquals(1, scope.entities.all().filterIsInstance<Entity.Contact>().size)
    }

    @Test
    fun `by-name call does not dial on a same-turn presentation`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = ContactDetailsTool(ports.contacts)
        val found = detailsTool.execute(validatedArgs(detailsTool, """{"query":"Jan Bakker"}"""), scope.context())
        val ref = EntityRef.parseOrNull(json(found).getJSONObject("contact").getString("ref"))!!
        scope.presentOnCard(ref)
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan Bakker"}"""), scope.context())

        assertEquals("needs_confirmation", result.status)
        assertEquals(ref.value, json(result).getString("ref"))
        assertNull(scope.scope.pendingDial())
        assertEquals(1, scope.entities.all().filterIsInstance<Entity.Contact>().size)
    }

    @Test
    fun `presented reused ref still asks choose_number with a staged card proposal`() = runTest {
        val ports = FakePorts()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val asked = tool.execute(validatedArgs(tool, """{"name":"Anna"}"""), scope.context())
        assertEquals("choose_number", asked.status)
        val ref = EntityRef.parseOrNull(json(asked).getString("ref"))!!
        scope.presentOnCard(ref)
        val next = scope.nextTurn()

        val result = tool.execute(validatedArgs(tool, """{"name":"Anna"}"""), next.context())

        assertEquals("choose_number", result.status)
        assertEquals(ref.value, json(result).getString("ref"))
        // A staged choose-number card (not the presentation shortcut's voice-only hint) proves
        // the gate staged a fresh proposal instead of allowing the dial by presentation.
        assertTrue(json(result).getString("hint").contains("the card already shows"))
        val numbers = json(result).getJSONArray("numbers")
        assertEquals(2, numbers.length())
        assertEquals("4821", numbers.getJSONObject(0).getString("last4"))
        assertFalse("choose_number payload must not leak raw numbers", result.json.contains("1234 4821"))
        val proposal = next.gate.openProposal(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        assertNotNull("choose_number must stage a card proposal on the reused ref", proposal)
        assertEquals(next.turnId, proposal!!.turnId)
        assertEquals(com.bydmate.app.assistant.safety.ProposalState.STAGED, proposal.state)
        assertNull(next.scope.pendingDial())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
        val contacts = scope.entities.all().filterIsInstance<Entity.Contact>()
        assertEquals(1, contacts.size)
        assertEquals(ref, contacts.single().ref)
    }

    @Test
    fun `contact multiple reuses a stored detail without downgrading it`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val detailsTool = ContactDetailsTool(ports.contacts)
        val found = detailsTool.execute(validatedArgs(detailsTool, """{"query":"Jan Bakker"}"""), scope.context())
        assertEquals("found", found.status)
        val detailRef = EntityRef.parseOrNull(json(found).getJSONObject("contact").getString("ref"))!!
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"name":"Jan"}"""), next.context())

        assertEquals("multiple", result.status)
        val matches = json(result).getJSONArray("matches")
        assertEquals(3, matches.length())
        assertEquals(detailRef.value, matches.getJSONObject(1).getString("ref"))
        val contacts = scope.entities.all().filterIsInstance<Entity.Contact>()
        assertEquals(3, contacts.size)
        val bakker = contacts.single { it.ref == detailRef }
        assertEquals(EntityLevel.DETAIL, bakker.level)
        assertEquals(1, bakker.numbers.size)
    }

    // --- D1 contacts_loading (D1.4) and deadline arithmetic (D1.2) ---

    private val loadingHint =
        "The phone's contacts are still loading over Bluetooth. Tell the driver that, and that asking " +
            "again in a few seconds will work. Do not say the contact does not exist."

    @Test
    fun `contact details reports contacts_loading with the loading hint never timeout when the phonebook is loading`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val tool = ContactDetailsTool(ports.contacts)
        val scope = ScopeFixture()
        val before = System.currentTimeMillis()

        val result = tool.execute(validatedArgs(tool, """{"query":"Anna"}"""), scope.context())

        assertEquals("contacts_loading", result.status)
        assertFalse("loading is a failure envelope, not an ok result", result.ok)
        assertEquals(loadingHint, json(result).getString("hint"))
        assertTrue("no contact entity is registered for a loading search", scope.entities.all().isEmpty())
        // D1.2 arithmetic at the full budget: deadline = now + (10 s policy - 1 s margin).
        // The window stays discriminating (well above 8 s, below the un-margined 10 s)
        // while tolerating GC/clock pauses between the two wall-clock reads.
        val delta = ports.contacts.searchDeadlines.single() - before
        assertTrue("deadline delta was $delta", delta in 8_001L..9_899L)
    }

    // D1.1: both lookup tools share the TOOL_TIMEOUT_MS policy budget directly, not just
    // by inference from the deadline delta above.
    @Test
    fun `contact details and call share the tool timeout budget`() {
        val ports = FakePorts()
        assertEquals(10_000L, AssistantBudgets.TOOL_TIMEOUT_MS)
        assertEquals(
            AssistantBudgets.TOOL_TIMEOUT_MS,
            ContactDetailsTool(ports.contacts).policy.timeoutMs,
        )
        assertEquals(
            AssistantBudgets.TOOL_TIMEOUT_MS,
            CallTool(ports.contacts, ports.places, ports.dialer).policy.timeoutMs,
        )
    }

    @Test
    fun `call by name reports contacts_loading without falling through to places`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()
        val before = System.currentTimeMillis()

        val result = tool.execute(validatedArgs(tool, """{"name":"Anna"}"""), scope.context())

        assertEquals("contacts_loading", result.status)
        assertFalse(result.ok)
        assertEquals(loadingHint, json(result).getString("hint"))
        assertTrue("loading must not fall through to a place search", ports.places.searchRequests.isEmpty())
        assertTrue(ports.dialer.preflightedNumbers.isEmpty())
        assertTrue(scope.entities.all().isEmpty())
        // D1.2 pinned on the call path too: the same budget-minus-margin deadline formula
        // as contact_details (now + 9 s at the full policy budget, wide tolerances).
        val delta = ports.contacts.searchDeadlines.single() - before
        assertTrue("call deadline delta was $delta", delta in 8_001L..9_899L)
    }

    @Test
    fun `contact-only call reports contacts_loading never not_found`() = runTest {
        val ports = FakePorts()
        ports.contacts.loading = true
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Anna","kind":"contact"}"""),
            scope.context(),
        )

        assertEquals("contacts_loading", result.status)
        assertTrue(ports.places.searchRequests.isEmpty())
    }

    // D1.2: when the executor granted less than the policy budget, the port deadline is the
    // granted remainder minus the same 1 s margin, not the full policy horizon.
    @Test
    fun `contact deadline shrinks with a smaller granted tool budget`() = runTest {
        val ports = FakePorts()
        val tool = ContactDetailsTool(ports.contacts)
        val scope = ScopeFixture()
        val before = System.currentTimeMillis()

        val result = scope.context().withAttemptBudget(4_000L, System::currentTimeMillis) {
            tool.execute(validatedArgs(tool, """{"query":"Anna"}"""), scope.context())
        }

        assertEquals("found", json(result).getString("status"))
        val delta = ports.contacts.searchDeadlines.single() - before
        assertTrue("deadline delta was $delta", delta in 2_001L..3_899L)
    }

    // D1.2 floor: a granted budget below the margin still hands the port a deadline of
    // now + at least 1 ms (never a past deadline, never the full budget).
    @Test
    fun `contact deadline floors at one millisecond when the granted budget is below the margin`() = runTest {
        val ports = FakePorts()
        val tool = ContactDetailsTool(ports.contacts)
        val scope = ScopeFixture()
        val before = System.currentTimeMillis()

        val result = scope.context().withAttemptBudget(500L, System::currentTimeMillis) {
            tool.execute(validatedArgs(tool, """{"query":"Anna"}"""), scope.context())
        }

        assertEquals("found", json(result).getString("status"))
        val delta = ports.contacts.searchDeadlines.single() - before
        assertTrue("deadline delta was $delta", delta in 0L..400L)
    }

    // --- D6.2 raw-number hops to the dialer port (ContactsPort side) ---

    private fun dutchContact() = ContactDetailsRecord(
        providerId = "piet-mobiel",
        name = "Piet Mobiel",
        numbers = listOf(Entity.ContactNumber(label = "mobile", number = "06-12345678")),
    )

    @Test
    fun `call by name dials the raw stored dutch number never a rewritten country code`() = runTest {
        val ports = FakePorts()
        ports.contacts.contacts = listOf(dutchContact())
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val asked = tool.execute(validatedArgs(tool, """{"name":"Piet Mobiel"}"""), scope.context())
        assertEquals("needs_confirmation", asked.status)
        val ref = EntityRef.parseOrNull(json(asked).getString("ref"))!!
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        val next = scope.nextTurn()

        val result = tool.execute(validatedArgs(tool, """{"name":"Piet Mobiel"}"""), next.context())

        assertEquals("calling", result.status)
        assertEquals("06-12345678", next.scope.pendingDial()!!.number)
        assertEquals(listOf("06-12345678"), ports.dialer.preflightedNumbers)
        assertTrue("the tool itself never dials", ports.dialer.dialedNumbers.isEmpty())
    }

    @Test
    fun `call by ref dials the raw stored number exactly as stored`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = putContact(
            scope,
            "piet-mobiel",
            "Piet Mobiel",
            listOf(Entity.ContactNumber(label = "mobile", number = "06-12345678")),
        )
        scope.presentOnCard(ref)
        val next = scope.nextTurn()
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)

        val result = tool.execute(validatedArgs(tool, """{"ref":"${ref.value}"}"""), next.context())

        assertEquals("calling", result.status)
        assertEquals("06-12345678", next.scope.pendingDial()!!.number)
        assertEquals(listOf("06-12345678"), ports.dialer.preflightedNumbers)
    }

    @Test
    fun `choose_number then the picked number dials the raw stored number`() = runTest {
        val ports = FakePorts()
        ports.contacts.contacts = listOf(
            dutchContact().copy(
                numbers = listOf(
                    Entity.ContactNumber(label = "mobile", number = "06-12345678"),
                    Entity.ContactNumber(label = "work", number = "+31 20 555 1170"),
                ),
            ),
        )
        val tool = CallTool(ports.contacts, ports.places, ports.dialer)
        val scope = ScopeFixture()

        val asked = tool.execute(validatedArgs(tool, """{"name":"Piet Mobiel"}"""), scope.context())

        assertEquals("choose_number", asked.status)
        assertFalse("choose_number payload stays masked", asked.json.contains("06-12345678"))
        val ref = EntityRef.parseOrNull(json(asked).getString("ref"))!!
        scope.gate.markShown(SensitiveActionKind.CALL, ActionTarget.Entity(ref))
        val next = scope.nextTurn()

        val result = tool.execute(
            validatedArgs(tool, """{"ref":"${ref.value}","number":"1"}"""),
            next.context(),
        )

        assertEquals("calling", result.status)
        assertEquals("06-12345678", next.scope.pendingDial()!!.number)
        assertEquals(listOf("06-12345678"), ports.dialer.preflightedNumbers)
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
