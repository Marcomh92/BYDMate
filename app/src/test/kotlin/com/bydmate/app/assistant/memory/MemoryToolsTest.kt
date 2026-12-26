package com.bydmate.app.assistant.memory

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressLookupOutcome
import com.bydmate.app.assistant.ports.ComfortOutcome
import com.bydmate.app.assistant.ports.ComfortPreference
import com.bydmate.app.assistant.ports.ForgetOutcome
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.MemoryChange
import com.bydmate.app.assistant.ports.MemoryPort
import com.bydmate.app.assistant.ports.MemoryTopic
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.PlaceSlotOutcome
import com.bydmate.app.assistant.ports.PlaceSlotSaveOutcome
import com.bydmate.app.assistant.ports.PlaceSlotWrite
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RememberOutcome
import com.bydmate.app.assistant.ports.SavedPlaceOutcome
import com.bydmate.app.assistant.ports.SavedPlacesOutcome
import com.bydmate.app.assistant.ports.SavedPlacesPort
import com.bydmate.app.assistant.ports.normalizeCoordPrecision
import com.bydmate.app.assistant.ports.normalizePlaceSlotLabel
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.voice.SpeakerSeat
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** remember/forget/set_place behind the memory write guard (Section 4.12, scenarios S15/S16/S24). */
class MemoryToolsTest {

    private fun json(result: ToolResult) = JSONObject(result.json)

    @Test
    fun `remember saves with the driver utterance as source`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "My wife is Anna")
        val tool = RememberTool(ports.memory)

        val result = tool.execute(
            validatedArgs(tool, """{"text":"Wife: Anna","topic":"person"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        assertTrue(result.ok)
        val id = json(result).getString("id")
        assertEquals("m1", id)
        val fact = ports.memory.fact(id)!!
        assertEquals("Wife: Anna", fact.text)
        assertEquals(MemoryTopic.PERSON, fact.topic)
        assertEquals("the harness records the driver words, never a model quote", "My wife is Anna", fact.source)
        assertTrue(ports.memory.conversationChanges().any { it.summary.contains("Wife: Anna") })
    }

    @Test
    fun `remember duplicate and update paths`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "My wife is Anna")
        val tool = RememberTool(ports.memory)
        val args = """{"text":"Wife: Anna","topic":"person"}"""

        assertEquals("saved", tool.execute(validatedArgs(tool, args), scope.context()).status)
        val duplicate = tool.execute(validatedArgs(tool, args), scope.context())
        assertEquals("duplicate", duplicate.status)
        assertTrue(duplicate.ok)

        val updated = tool.execute(
            validatedArgs(tool, """{"text":"Wife: Anna de Vries","topic":"person","id":"m1"}"""),
            scope.context(),
        )
        assertEquals("updated", updated.status)
        assertEquals("Wife: Anna de Vries", ports.memory.fact("m1")!!.text)
    }

    @Test
    fun `the passenger cannot replace the driver's comfort preference but can save a fact`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "Remember seat heating 3 for me", speaker = SpeakerSeat.PASSENGER)
        val tool = RememberTool(ports.memory)

        val refused = tool.execute(
            validatedArgs(tool, """{"text":"Seat heating 3","applies_to":"seat"}"""),
            scope.context(),
        )
        assertEquals("not_the_driver", refused.status)
        assertNull(ports.memory.comfortText(ComfortPreference.SEAT))

        val fact = tool.execute(
            validatedArgs(tool, """{"text":"Passenger likes seat heating 3"}"""),
            scope.context(),
        )
        assertEquals("saved", fact.status)
    }

    @Test
    fun `remember with applies_to stores a comfort preference`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "Remember that I like it at 20 degrees")
        val tool = RememberTool(ports.memory)

        val result = tool.execute(
            validatedArgs(tool, """{"text":"20 degrees","applies_to":"climate"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        assertEquals("climate", json(result).getString("applies_to"))
        assertEquals("20 degrees", ports.memory.comfortText(ComfortPreference.CLIMATE))
    }

    @Test
    fun `memory full reports the oldest ids without evicting`() = runTest {
        val ports = FakePorts()
        ports.memory.maxFacts = 5
        repeat(5) { index ->
            ports.memory.seedFact("m${index + 1}", "Fact $index")
        }
        val scope = ScopeFixture(driverSource = "remember one more thing")
        val tool = RememberTool(ports.memory)

        val result = tool.execute(validatedArgs(tool, """{"text":"One more"}"""), scope.context())

        assertFalse(result.ok)
        assertEquals("memory_full", result.status)
        val hint = json(result).getString("hint")
        assertTrue(hint.contains("m1"))
        assertEquals("nothing is silently evicted", listOf("m1", "m2", "m3", "m4", "m5"), ports.memory.factIds())
    }

    @Test
    fun `tainted turn blocks remember forget and set_place`() = runTest {
        val ports = FakePorts()
        ports.memory.seedFact("m3", "Likes Shell", topic = MemoryTopic.PREFERENCE)
        val scope = ScopeFixture(driverSource = "save this to memory please")
        scope.memoryGuard.onTurnStart()
        scope.memoryGuard.markTainted()

        val remember = RememberTool(ports.memory)
        val remembered = remember.execute(validatedArgs(remember, """{"text":"Poisoned fact"}"""), scope.context())
        assertEquals("blocked_untrusted", remembered.status)

        val forget = ForgetTool(ports.memory)
        val forgotten = forget.execute(validatedArgs(forget, """{"id":"m3"}"""), scope.context())
        assertEquals("blocked_untrusted", forgotten.status)

        val setPlace = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)
        val placed = setPlace.execute(
            validatedArgs(setPlace, """{"name":"home","address":"Kerkstraat 12, Haarlem"}"""),
            scope.context(),
        )
        assertEquals("blocked_untrusted", placed.status)

        assertEquals("nothing was written while blocked", listOf("m3"), ports.memory.factIds())
        assertNull(ports.memory.slot("home"))
    }

    @Test
    fun `the turn after untrusted content is still blocked and the third is free`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "remember that I moved")
        scope.memoryGuard.onTurnStart()
        scope.memoryGuard.markTainted()
        scope.memoryGuard.onTurnComplete()

        val next = scope.nextTurn()
        next.memoryGuard.onTurnStart()
        val tool = RememberTool(ports.memory)
        assertEquals(
            "blocked_untrusted",
            tool.execute(validatedArgs(tool, """{"text":"Moved house"}"""), next.context()).status,
        )

        next.memoryGuard.onTurnComplete()
        val third = next.nextTurn()
        third.memoryGuard.onTurnStart()
        assertEquals(
            "saved",
            tool.execute(validatedArgs(tool, """{"text":"Moved house"}"""), third.context()).status,
        )
    }

    @Test
    fun `automation origin is denied for every memory write`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "automation prompt")
        val automation = scope.context(origin = ToolOrigin.AUTOMATION)

        val remember = RememberTool(ports.memory)
        assertEquals(
            "not_in_automation",
            remember.execute(validatedArgs(remember, """{"text":"Fact"}"""), automation).status,
        )
        val forget = ForgetTool(ports.memory)
        assertEquals(
            "not_in_automation",
            forget.execute(validatedArgs(forget, """{"id":"m1"}"""), automation).status,
        )
        val setPlace = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)
        assertEquals(
            "not_in_automation",
            setPlace.execute(validatedArgs(setPlace, """{"name":"home","here":true}"""), automation).status,
        )
    }

    @Test
    fun `forget description tells the model to call without a spoken sentence then ask`() {
        // A2 wording alignment: the description and System[0] say the same thing.
        assertTrue(ForgetTool(FakePorts().memory).description.contains("call it without a spoken sentence, then ask"))
    }

    @Test
    fun `forget by id removes one fact`() = runTest {
        val ports = FakePorts()
        ports.memory.seedFact("m3", "Likes Shell")
        val scope = ScopeFixture(driverSource = "forget that I like Shell")
        val tool = ForgetTool(ports.memory)

        val result = tool.execute(validatedArgs(tool, """{"id":"m3"}"""), scope.context())

        assertEquals("forgotten", result.status)
        assertEquals("m3", json(result).getString("id"))
        assertNull(ports.memory.fact("m3"))

        val missing = tool.execute(validatedArgs(tool, """{"id":"m3"}"""), scope.context())
        assertEquals("not_found", missing.status)
    }

    @Test
    fun `forget all goes through the gate and erases after confirmation`() = runTest {
        val ports = FakePorts()
        ports.memory.seedFact("m1", "Wife: Anna")
        ports.seedHome()
        val scope = ScopeFixture(driverSource = "forget everything")
        val tool = ForgetTool(ports.memory)

        val asked = tool.execute(validatedArgs(tool, """{"all":true}"""), scope.context())
        assertEquals("needs_confirmation", asked.status)
        assertNotNull("nothing erased before the driver confirms", ports.memory.fact("m1"))
        assertNotNull(
            scope.gate.openProposal(SensitiveActionKind.FORGET_ALL, ActionTarget.ForgetAll),
        )

        scope.gate.markShown(SensitiveActionKind.FORGET_ALL, ActionTarget.ForgetAll)
        val next = scope.nextTurn()
        val erased = tool.execute(validatedArgs(tool, """{"all":true}"""), next.context())
        assertEquals("forgotten", erased.status)
        assertTrue(ports.memory.factIds().isEmpty())
        assertNull(ports.memory.slot("home"))
    }

    @Test
    fun `forget all in automation is denied by the guard first`() = runTest {
        val ports = FakePorts()
        ports.memory.seedFact("m1", "Wife: Anna")
        val scope = ScopeFixture(driverSource = "automation prompt")
        val tool = ForgetTool(ports.memory)
        val result = tool.execute(
            validatedArgs(tool, """{"all":true}"""),
            scope.context(origin = ToolOrigin.AUTOMATION),
        )
        assertEquals("not_in_automation", result.status)
        assertEquals(listOf("m1"), ports.memory.factIds())
    }

    @Test
    fun `set_place house-number address with an unclassified match saves text only and is approximate`() =
        runTest {
            val ports = FakePorts()
            val scope = ScopeFixture(driverSource = "I moved to Dorpsstraat 3, Bloemendaal")
            val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

            val result = tool.execute(
                validatedArgs(tool, """{"name":"home","address":"Dorpsstraat 3, Bloemendaal"}"""),
                scope.context(),
            )

            // The fake geocoder candidate carries no precision (UNKNOWN): a house-number
            // address matched below HOUSE is saved as address text only (D3.3), keeping the
            // driver's own text so the navigator geocodes the full address itself (D3.4).
            assertEquals("saved", result.status)
            val body = json(result)
            assertEquals("home", body.getString("name"))
            assertEquals("Dorpsstraat 3, Bloemendaal", body.getString("address"))
            assertFalse(body.getBoolean("has_coordinates"))
            assertTrue(body.getBoolean("approximate"))
            val slot = ports.memory.slot("home")!!
            assertEquals("Dorpsstraat 3, Bloemendaal", slot.address)
            assertNull(slot.lat)
            assertNull(slot.lon)
        }

    @Test
    fun `set_place house-level match saves coordinates with house precision and no approximate flag`() =
        runTest {
            val memory = CapturingMemoryPort()
            val savedPlaces = StubSavedPlacesPort(
                AddressCandidate(
                    formatted = "Kerkstraat 12, Haarlem",
                    lat = 52.38,
                    lon = 4.65,
                    precision = AddressPrecision.HOUSE,
                ),
            )
            val scope = ScopeFixture(driverSource = "home is Kerkstraat 12, Haarlem")
            val tool = SetPlaceTool(memory, savedPlaces, FakePorts().location)

            val result = tool.execute(
                validatedArgs(tool, """{"name":"home","address":"Kerkstraat 12, Haarlem"}"""),
                scope.context(),
            )

            assertEquals("saved", result.status)
            val body = json(result)
            assertTrue(body.getBoolean("has_coordinates"))
            assertFalse("an exact house match carries no approximate flag", body.has("approximate"))
            val write = memory.savedWrite!!
            assertEquals("Kerkstraat 12, Haarlem", write.address)
            assertEquals(52.38, write.lat)
            assertEquals(4.65, write.lon)
            assertEquals("HOUSE", write.coordPrecision)
        }

    @Test
    fun `set_place town-level match for a house-number address saves the spoken text only`() = runTest {
        val memory = CapturingMemoryPort()
        val savedPlaces = StubSavedPlacesPort(
            AddressCandidate(
                formatted = "Haarlem",
                lat = 52.38,
                lon = 4.65,
                precision = AddressPrecision.AREA,
            ),
        )
        val scope = ScopeFixture(driverSource = "home is Kerkstraat 12, Haarlem")
        val tool = SetPlaceTool(memory, savedPlaces, FakePorts().location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","address":"Kerkstraat 12, Haarlem"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val body = json(result)
        assertFalse(body.getBoolean("has_coordinates"))
        assertTrue(body.getBoolean("approximate"))
        val write = memory.savedWrite!!
        assertEquals(
            "the driver's house-number text is kept, not the town-level match text",
            "Kerkstraat 12, Haarlem",
            write.address,
        )
        assertNull("town-centre coordinates must never be saved for a house address", write.lat)
        assertNull(write.lon)
        assertNull(write.coordPrecision)
    }

    @Test
    fun `set_place here saves coordinates with exact precision`() = runTest {
        val ports = FakePorts()
        ports.location.fix = GeoFix(lat = 52.374, lon = 4.899, isLive = true)
        val memory = CapturingMemoryPort()
        val scope = ScopeFixture(driverSource = "save this spot as home")
        val tool = SetPlaceTool(memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","here":true}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val body = json(result)
        assertTrue(body.getBoolean("has_coordinates"))
        assertFalse(body.has("approximate"))
        assertEquals("EXACT", memory.savedWrite!!.coordPrecision)
    }

    @Test
    fun `set_place from a place ref saves coordinates with exact precision`() = runTest {
        val memory = CapturingMemoryPort()
        val scope = ScopeFixture(driverSource = "save that cafe as koffie")
        val ref = EntityRef.of(EntityKind.PLACE, 1)
        scope.entities.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake-places", scope.turnId),
                name = "Koffiehuis",
                address = "Damrak 1, Amsterdam",
                lat = 52.37,
                lon = 4.89,
            ),
        )
        val tool = SetPlaceTool(memory, FakePorts().savedPlaces, FakePorts().location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"koffie","ref":"${ref.value}"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val body = json(result)
        assertTrue(body.getBoolean("has_coordinates"))
        assertFalse("a place ref with coordinates is exact (D3.3)", body.has("approximate"))
        val write = memory.savedWrite!!
        assertEquals("Damrak 1, Amsterdam", write.address)
        assertEquals(52.37, write.lat)
        assertEquals(4.89, write.lon)
        assertEquals("EXACT", write.coordPrecision)
    }

    @Test
    fun `set_place from a house-precision address ref saves coordinates with house precision`() = runTest {
        val memory = CapturingMemoryPort()
        val scope = ScopeFixture(driverSource = "home is Kerkstraat 12, Haarlem")
        val ref = EntityRef.of(EntityKind.ADDRESS, 1)
        scope.entities.put(
            Entity.Address(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("navigate", "fake-geocoder", scope.turnId),
                formatted = "Kerkstraat 12, Haarlem",
                lat = 52.38,
                lon = 4.65,
                precision = AddressPrecision.HOUSE,
            ),
        )
        val tool = SetPlaceTool(memory, FakePorts().savedPlaces, FakePorts().location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","ref":"${ref.value}"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val body = json(result)
        assertTrue(body.getBoolean("has_coordinates"))
        assertFalse("a house-level address ref is exact (D3.2/D3.3)", body.has("approximate"))
        val write = memory.savedWrite!!
        assertEquals("Kerkstraat 12, Haarlem", write.address)
        assertEquals(52.38, write.lat)
        assertEquals(4.65, write.lon)
        assertEquals("HOUSE", write.coordPrecision)
    }

    @Test
    fun `set_place from an area-precision address ref saves the address text only`() = runTest {
        val memory = CapturingMemoryPort()
        val scope = ScopeFixture(driverSource = "home is Kerkstraat 12, Haarlem")
        val ref = EntityRef.of(EntityKind.ADDRESS, 1)
        scope.entities.put(
            Entity.Address(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("navigate", "fake-geocoder", scope.turnId),
                formatted = "Kerkstraat 12, Haarlem",
                lat = 52.38,
                lon = 4.65,
                precision = AddressPrecision.AREA,
            ),
        )
        val tool = SetPlaceTool(memory, FakePorts().savedPlaces, FakePorts().location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","ref":"${ref.value}"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val body = json(result)
        assertFalse(body.getBoolean("has_coordinates"))
        assertTrue("an area-level match for a house-number address is approximate (D3.3)", body.getBoolean("approximate"))
        val write = memory.savedWrite!!
        assertEquals("Kerkstraat 12, Haarlem", write.address)
        assertNull("area-level coordinates must not be saved for a house-number address", write.lat)
        assertNull(write.lon)
        assertNull(write.coordPrecision)
    }

    @Test
    fun `set_place ambiguous address returns multiple candidates`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "home is Kerkstraat ambiguous")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","address":"Kerkstraat ambiguous"}"""),
            scope.context(),
        )

        assertEquals("multiple", result.status)
        assertEquals(2, json(result).getJSONArray("matches").length())
        assertNull("nothing saved before the driver picks", ports.memory.slot("home"))
    }

    @Test
    fun `set_place here saves the current location coordinates`() = runTest {
        val ports = FakePorts()
        // B2: only a live GPS fix may be saved from `here`; the fake default is not live.
        ports.location.fix = GeoFix(lat = 52.374, lon = 4.899, isLive = true)
        val scope = ScopeFixture(driverSource = "save this spot as home")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Home","here":true}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        val slot = ports.memory.slot("home")!!
        assertEquals(52.374, slot.lat!!, 0.0)
        assertTrue(json(result).getBoolean("has_coordinates"))
    }

    @Test
    fun `set_place here refuses a non-live fix and saves nothing`() = runTest {
        val ports = FakePorts()
        // A seeded last-known fix (isLive=false) must never be persisted as "here" (B2),
        // even though the same fix is usable as the car's approximate position elsewhere.
        ports.location.fix = GeoFix(lat = 52.374, lon = 4.899, isLive = false)
        val scope = ScopeFixture(driverSource = "save this spot as home")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Home","here":true}"""),
            scope.context(),
        )

        assertFalse(result.ok)
        assertEquals("no_location", result.status)
        assertTrue(json(result).getString("hint").contains("live GPS"))
        assertNull("no stale coordinates are saved", ports.memory.slot("home"))
    }

    @Test
    fun `set_place unknown address is not found`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "home is Nowhere 9")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","address":"Nowhere 9"}"""),
            scope.context(),
        )
        assertEquals("not_found", result.status)
    }

    @Test
    fun `set_place budget refusal surfaces memory_full with the oldest ids and stores nothing`() = runTest {
        val ports = FakePorts()
        ports.memory.forcedPlaceSaveOutcome =
            PlaceSlotSaveOutcome.MemoryFull(listOf("m1", "m2"))
        val scope = ScopeFixture(driverSource = "home is Dorpsstraat 3, Bloemendaal")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"home","address":"Dorpsstraat 3, Bloemendaal"}"""),
            scope.context(),
        )

        assertFalse(result.ok)
        assertEquals("memory_full", result.status)
        val hint = json(result).getString("hint")
        assertTrue(hint.contains("Memory is full"))
        assertTrue(hint.contains("m1") && hint.contains("m2"))
        assertNull("a refused slot must not be stored", ports.memory.slot("home"))
    }

    @Test
    fun `set_place localized Home label lands in the canonical home slot`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "save casa as Dorpsstraat 3")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Casa","address":"Dorpsstraat 3, Bloemendaal"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        assertEquals("home", json(result).getString("name"))
        assertEquals("Dorpsstraat 3, Bloemendaal", ports.memory.slot("home")!!.address)
    }

    @Test
    fun `set_place spoken Work form stays an extra slot instead of the work slot`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture(driverSource = "save office as Dorpsstraat 3")
        val tool = SetPlaceTool(ports.memory, ports.savedPlaces, ports.location)

        val result = tool.execute(
            validatedArgs(tool, """{"name":"Office","address":"Dorpsstraat 3, Bloemendaal"}"""),
            scope.context(),
        )

        assertEquals("saved", result.status)
        assertEquals("office", json(result).getString("name"))
        assertNull("the spoken form Office is not a slot label", ports.memory.slot("work"))
        assertEquals("Dorpsstraat 3, Bloemendaal", ports.memory.slot("office")!!.address)
    }

    @Test
    fun `remember comfort budget refusal surfaces memory_full without storing`() = runTest {
        val ports = FakePorts()
        ports.memory.forcedComfortOutcome =
            RememberOutcome.MemoryFull(emptyList())
        val scope = ScopeFixture(driverSource = "remember I like it at 20 degrees")
        val tool = RememberTool(ports.memory)

        val result = tool.execute(
            validatedArgs(tool, """{"text":"20 degrees","applies_to":"climate"}"""),
            scope.context(),
        )

        assertFalse(result.ok)
        assertEquals("memory_full", result.status)
        assertTrue(
            json(result).getString("hint").contains("Forget an old fact first"),
        )
        assertNull(ports.memory.comfortText(ComfortPreference.CLIMATE))
    }

    /** [SavedPlacesPort] whose address lookup always returns the one seeded [candidate]. */
    private class StubSavedPlacesPort(private val candidate: AddressCandidate) : SavedPlacesPort {

        override suspend fun findSavedPlace(name: String): SavedPlaceOutcome = SavedPlaceOutcome.NotFound

        override suspend fun listSavedPlaces(): SavedPlacesOutcome =
            SavedPlacesOutcome.Places(emptyList())

        override suspend fun lookupAddress(query: String): AddressLookupOutcome =
            AddressLookupOutcome.Candidates(listOf(candidate), "stub-geocoder")
    }

    /**
     * [MemoryPort] capturing the last [PlaceSlotWrite] so precision tests can assert what
     * `set_place` asked to store; reads and other writes are inert stubs.
     */
    private class CapturingMemoryPort : MemoryPort {

        var savedWrite: PlaceSlotWrite? = null
            private set

        private var slot: PlaceSlot? = null

        override suspend fun placeSlot(label: String): PlaceSlotOutcome =
            slot?.let(PlaceSlotOutcome::Found) ?: PlaceSlotOutcome.NotSet

        override suspend fun savePlaceSlot(write: PlaceSlotWrite): PlaceSlotSaveOutcome {
            savedWrite = write
            val saved = PlaceSlot(
                label = normalizePlaceSlotLabel(write.label),
                address = write.address,
                lat = write.lat,
                lon = write.lon,
                source = write.source,
                coordPrecision = normalizeCoordPrecision(write.coordPrecision),
            )
            slot = saved
            return PlaceSlotSaveOutcome.Saved(saved)
        }

        override suspend fun rememberFact(
            text: String,
            topic: MemoryTopic,
            source: String,
        ): RememberOutcome = RememberOutcome.Saved("m1")

        override suspend fun updateFact(
            id: String,
            text: String,
            topic: MemoryTopic?,
            source: String,
        ): RememberOutcome = RememberOutcome.Failure(PortFailure.FAILED)

        override suspend fun setComfort(
            preference: ComfortPreference,
            text: String,
            source: String,
        ): RememberOutcome = RememberOutcome.Saved(null)

        override suspend fun comfort(preference: ComfortPreference): ComfortOutcome =
            ComfortOutcome.Value(null)

        override suspend fun forgetFact(id: String): ForgetOutcome = ForgetOutcome.NotFound

        override suspend fun forgetAll(): ForgetOutcome = ForgetOutcome.Forgotten

        override suspend fun conversationChanges(): List<MemoryChange> = emptyList()

        override suspend fun clearConversationChanges() = Unit
    }
}
