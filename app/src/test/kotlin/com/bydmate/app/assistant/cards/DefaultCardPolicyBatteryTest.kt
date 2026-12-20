package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.tools.ToolOrigin
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 3: the harness battery card is live-only (charge from `liveBatteryPercent`, range
 * from `liveRangeKm`; the tool-result fallback is gone) and [LookupPayload] parsing.
 *
 * Adversary angles: a snapshot whose only percent reading is battery health must never be
 * shown as the charge, tool charge/range readings must not leak into the card when live
 * values are missing or present, and malformed lookup payloads must yield no ref instead
 * of a wrong entity.
 */
class DefaultCardPolicyBatteryTest {

    private fun batteryEvent(topics: String) = TurnToolEvent(
        "vehicle_status",
        ok = true,
        status = "snapshot",
        resultJson = """{"ok":true,"status":"snapshot","topics":{$topics}}""",
    )

    private fun input(
        events: List<TurnToolEvent>,
        liveBatteryPercent: Int? = null,
        liveRangeKm: Int? = null,
    ) = DefaultCardInput(
        origin = ToolOrigin.VOICE,
        cardsEnabled = true,
        events = events,
        liveBatteryPercent = liveBatteryPercent,
        liveRangeKm = liveRangeKm,
    )

    private fun stager() = CardStager().apply { startTurn() }

    @Test
    fun `no battery card when both live values are null even with tool charge range and health readings present`() = runTest {
        val battery = batteryEvent(
            """"battery":[{"label":"Charge","value":"78","unit":"%"},{"label":"Battery health","value":"97","unit":"%"},{"label":"Range","value":"312","unit":"km"}]""",
        )

        val card = DefaultCardPolicy().cardFor(
            input(listOf(battery)),
            EntityStore(),
            stager(),
        )

        assertNull("live-only battery card: no live value, no card", card)
    }

    @Test
    fun `battery health alone never becomes the charge`() = runTest {
        val battery = batteryEvent(
            """"battery":[{"label":"Data age","value":"3","unit":"s"},{"label":"Battery health","value":"97","unit":"%"}]""",
        )

        val card = DefaultCardPolicy().cardFor(
            input(listOf(battery)),
            EntityStore(),
            stager(),
        )

        assertNull("battery health must never be shown as the charge", card)
    }

    @Test
    fun `one live value still gives a card with only the charge metric`() = runTest {
        val battery = batteryEvent(
            """"battery":[{"label":"Charge","value":"78","unit":"%"},{"label":"Battery health","value":"97","unit":"%"}]""",
        )

        val card = DefaultCardPolicy().cardFor(
            input(listOf(battery), liveBatteryPercent = 64),
            EntityStore(),
            stager(),
        ) as InfoCard

        assertEquals(listOf("Charge" to "64"), card.metrics.map { it.label to it.value })
        assertEquals(listOf("%"), card.metrics.map { it.unit })
        assertTrue(
            "neither the tool charge nor the health reading may appear",
            card.metrics.none { it.value == "78" || it.value == "97" },
        )
    }

    @Test
    fun `one live value still gives a card with only the range metric`() = runTest {
        val charging = batteryEvent(
            """"charging":[{"label":"Range","value":"312","unit":"km"}]""",
        )

        val card = DefaultCardPolicy().cardFor(
            input(listOf(charging), liveRangeKm = 280),
            EntityStore(),
            stager(),
        ) as InfoCard

        assertEquals(listOf("Range" to "280"), card.metrics.map { it.label to it.value })
        assertEquals(listOf("km"), card.metrics.map { it.unit })
    }

    // --- LookupPayload ---

    @Test
    fun `lookup payload parse rejects blank and malformed json`() {
        assertNull(LookupPayload.parse(""))
        assertNull(LookupPayload.parse("   "))
        assertNull(LookupPayload.parse("not json"))
        assertNull(LookupPayload.parse("""["p1"]"""))
        assertEquals("p1", LookupPayload.parse("""{"ref":"p1"}""")?.optString("ref"))
    }

    @Test
    fun `found ref resolves every nested payload key`() {
        for (key in listOf("place", "contact", "weather", "address")) {
            val payload = JSONObject("""{"$key":{"ref":"p2"}}""")
            assertEquals("$key nested ref", EntityRef.parseOrNull("p2"), LookupPayload.foundRef(payload))
        }
    }

    @Test
    fun `found ref falls back to the top-level ref when nested refs are unusable`() {
        val junkNested = JSONObject("""{"place":{"ref":"k1"},"ref":"c3"}""")
        assertEquals(EntityRef.parseOrNull("c3"), LookupPayload.foundRef(junkNested))

        val noNestedRef = JSONObject("""{"place":{"name":"Somewhere"},"ref":"w1"}""")
        assertEquals(EntityRef.parseOrNull("w1"), LookupPayload.foundRef(noNestedRef))
    }

    @Test
    fun `found ref trims whitespace and rejects card ids and junk`() {
        assertEquals(
            EntityRef.parseOrNull("p1"),
            LookupPayload.foundRef(JSONObject("""{"place":{"ref":"  p1  "}}""")),
        )
        assertNull(LookupPayload.foundRef(JSONObject("""{"place":{"ref":"k1"}}""")))
        assertNull(LookupPayload.foundRef(JSONObject("""{"place":{"ref":"p0"}}""")))
        assertNull(LookupPayload.foundRef(JSONObject("""{"place":{"ref":"x9"}}""")))
        assertNull(LookupPayload.foundRef(JSONObject("""{"place":{}}""")))
        assertNull(LookupPayload.foundRef(JSONObject("""{}""")))
    }

    @Test
    fun `multiple refs keep result order and skip unparseable entries`() {
        val payload = JSONObject(
            """{"matches":[{"ref":"p2"},{"name":"no ref"},{"ref":"junk"},42,{"ref":"c1"}]}""",
        )

        assertEquals(
            listOf(EntityRef.parseOrNull("p2"), EntityRef.parseOrNull("c1")),
            LookupPayload.multipleRefs(payload),
        )
    }

    @Test
    fun `multiple refs are empty without a matches array`() {
        assertTrue(LookupPayload.multipleRefs(JSONObject("""{}""")).isEmpty())
        assertTrue(LookupPayload.multipleRefs(JSONObject("""{"matches":"p1"}""")).isEmpty())
        assertTrue(LookupPayload.multipleRefs(JSONObject("""{"matches":[]}""")).isEmpty())
    }
}
