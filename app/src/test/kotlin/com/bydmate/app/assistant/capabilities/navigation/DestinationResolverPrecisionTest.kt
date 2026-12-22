package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.COORD_PRECISION_HOUSE
import com.bydmate.app.assistant.ports.PlaceSlot
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.hasHouseNumber
import com.bydmate.app.assistant.ports.keepsSlotCoordinates
import com.bydmate.app.assistant.ports.normalizeCoordPrecision
import com.bydmate.app.assistant.ports.shouldRouteAddressByText
import com.bydmate.app.assistant.ports.shouldRouteSlotByText
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * D3.2/D3.4 precision rules of [DestinationResolver] and the shared slot predicates in
 * `assistant/ports`: a legacy (or unknown-precision) Google slot with a house number routes by
 * address text, `EXACT`/`HOUSE` slots and every non-Google navigator keep coordinates-first,
 * and slot resolutions log only the slot shape (D3.6) — never the address or coordinates.
 * The non-slot address-text predicate ([shouldRouteAddressByText]) and the address-ref entry
 * point below share the same D3.4 rule; the free-text, single-candidate and contact entry
 * points are pinned in `DestinationResolverTextRoutingTest`.
 * Robolectric only for the [ShadowLog] capture seam, mirroring `BravePlacePoiClientLogTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DestinationResolverPrecisionTest {

    @Before
    fun setUp() {
        ShadowLog.clear()
    }

    private fun resolver(
        ports: FakePorts,
        scope: ScopeFixture,
        navigator: String,
    ) = DestinationResolver(
        scope = scope.scope,
        routeLauncher = ports.routeLauncher,
        memory = ports.memory,
        savedPlaces = ports.savedPlaces,
        contacts = ports.contacts,
        language = { VoiceLanguage.EN },
        navigatorId = { navigator },
    )

    private fun seedHomeSlot(ports: FakePorts, coordPrecision: String?, address: String = HOUSE_ADDRESS) {
        ports.memory.seedSlot(
            PlaceSlot(
                label = "home",
                address = address,
                lat = 52.38,
                lon = 4.65,
                coordPrecision = coordPrecision,
            ),
        )
    }

    // --- Shared predicates (PortTypes / MemoryPort) ---

    @Test
    fun `hasHouseNumber accepts standalone numbers and rejects ordinals postcodes and plain streets`() {
        val cases = listOf(
            "Kerkstraat 12, Haarlem" to true,
            "Kerkstraat 12a" to true,
            "Kerkstraat 10-12" to true,
            "12 Kerkstraat" to true,
            "38-A" to true,
            "38/A" to true,
            "38/2" to true,
            "38/2a" to true,
            "38-2" to true,
            "38a-2" to true,
            "Kerkstraat 38." to true,
            "Hosterd 38." to true,
            "1234 Main Street" to true,
            "1600 Pennsylvania Avenue" to true,
            "Kerkstraat" to false,
            "" to false,
            "5th Avenue" to false,
            "Kerkstraat 2e" to false,
            "Kerkstraat 1012 AB" to false,
            "12345 Berlin" to false,
            "1234 Berlin" to false,
            "1012 Amsterdam" to false,
            "12345 München" to false,
            "1234 Köln" to false,
            "Kerkstraat, 1012 Amsterdam" to false,
            "38e" to false,
            "38E" to false,
            "38-e" to false,
            "38-E" to false,
            "38.5" to false,
        )
        for ((text, expected) in cases) {
            assertEquals("hasHouseNumber(\"$text\")", expected, hasHouseNumber(text))
        }
    }

    @Test
    fun `hasHouseNumber accepts 38bis mid-text numbers and number-first street addresses`() {
        // BUG-038 item 5 acceptance examples (true side): the `bis` suffix branch, a number
        // after a street name mid-text, and a number-first address whose tail names a street.
        val cases = listOf(
            "38bis" to true,
            "Kerkstraat 38bis" to true,
            "Kerkstraat 1234 Haarlem" to true,
            "1234 Main Street" to true,
        )
        for ((text, expected) in cases) {
            assertEquals("hasHouseNumber(\"$text\")", expected, hasHouseNumber(text))
        }
    }

    @Test
    fun `hasHouseNumber rejects postcode plus city including six digit codes`() {
        // BUG-038 item 5 acceptance examples (false side): postcode-plus-city shapes and
        // 6-digit codes at the start, after a word, and before a comma.
        val cases = listOf(
            "2511 Den Haag" to false,
            "1234 Berlin" to false,
            "1012 Amsterdam" to false,
            "Kerkstraat, 1012 Amsterdam" to false,
            "125009 Moscow" to false,
            "123456 Berlin" to false,
            "Moscow 125009" to false,
            "125009, Moscow" to false,
        )
        for ((text, expected) in cases) {
            assertEquals("hasHouseNumber(\"$text\")", expected, hasHouseNumber(text))
        }
    }

    @Test
    fun `hasHouseNumber keeps number-first street addresses compound street names and comma separated house numbers`() {
        // Reviewer-1/2 regression rows for U5-C: common street suffixes, a Rue tail, a
        // comma-separated 4-digit house number, Dutch/German compound street names, and
        // terminal street abbreviations (`Main St`, `Main Ter`) that only count at the tail end.
        val cases = listOf(
            "1600 Amphitheatre Parkway" to true,
            "1234 Elm Court" to true,
            "1234 Maple Way" to true,
            "1234 Cedar Place" to true,
            "1234 Sunset Terrace" to true,
            "1234 Elm Circle" to true,
            "1234 Pine Trail" to true,
            "1234 Oak Ct" to true,
            "1234 Oak Pl" to true,
            "1234 Oak Pkwy" to true,
            "1234 Oak Hwy" to true,
            "1234 Oak Square" to true,
            "1234 Rue de Rivoli" to true,
            "Kerkstraat, 1234" to true,
            "Leninsky prospekt, 1234" to true,
            "1234 Kerkstraat" to true,
            "1234 Hauptstraße" to true,
            "1234 Main Ter" to true,
            "1234 Main St" to true,
            "1600 Pennsylvania Ave" to true,
            "1234 Oak Dr" to true,
            "1234 Oak Rd" to true,
            "1234 Oak Ln" to true,
            "1234 Dijk" to true,
            "1234 Dijkstraat" to true,
            "1234, Main Street" to true,
        )
        for ((text, expected) in cases) {
            assertEquals("hasHouseNumber(\"$text\")", expected, hasHouseNumber(text))
        }
    }

    @Test
    fun `hasHouseNumber rejects postcodes before St cities apostrophe cities and four word cities`() {
        // Reviewer-1/2 Low fixes for U5-C: St-city postcodes, an apostrophe-leading city,
        // a four-word city, `Ter` city prefixes, `-dijk` place names (whole-word `dijk` only,
        // so `Kanaaldijk` is the documented trade-off), and trailing comma-separated
        // 5-6 digit postcodes.
        val cases = listOf(
            "191023 St Petersburg" to false,
            "123456 St Louis" to false,
            "123456 St. Louis" to false,
            "1012 's-Hertogenbosch" to false,
            "2401 Alphen aan den Rijn" to false,
            "Moscow, 125009" to false,
            "9561 Ter Apel" to false,
            "1234 Ter Aar" to false,
            "2931 Kinderdijk" to false,
            "1234 Kanaaldijk" to false,
            "Kerkstraat, 12345" to false,
            "Kerkstraat, 123456" to false,
            "1234 's-Gravenhage" to false,
        )
        for ((text, expected) in cases) {
            assertEquals("hasHouseNumber(\"$text\")", expected, hasHouseNumber(text))
        }
    }

    @Test
    fun `shouldRouteSlotByText is google plus house number plus non exact precision only`() {
        data class Row(val navigator: String, val address: String?, val precision: String?, val expected: Boolean)

        val cases = listOf(
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, null, true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, "BOGUS", true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, "AREA", true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, COORD_PRECISION_EXACT, false),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, COORD_PRECISION_HOUSE, false),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, "exact", false),
            Row(" GOOGLE ", HOUSE_ADDRESS, null, true),
            Row(RouteNavigatorUris.GOOGLE, "Kerkstraat, Haarlem", null, false),
            Row(RouteNavigatorUris.GOOGLE, null, null, false),
            Row(RouteNavigatorUris.YANDEX, HOUSE_ADDRESS, null, false),
            Row(RouteNavigatorUris.WAZE, HOUSE_ADDRESS, null, false),
        )
        for (row in cases) {
            assertEquals(
                "shouldRouteSlotByText(${row.navigator}, ${row.address}, ${row.precision})",
                row.expected,
                shouldRouteSlotByText(row.navigator, row.address, row.precision),
            )
        }
    }

    @Test
    fun `shouldRouteAddressByText is google plus house number plus below house precision only`() {
        data class Row(
            val navigator: String,
            val query: String,
            val precision: AddressPrecision,
            val expected: Boolean,
        )

        val cases = listOf(
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, AddressPrecision.AREA, true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, AddressPrecision.STREET, true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, AddressPrecision.UNKNOWN, true),
            Row(RouteNavigatorUris.GOOGLE, HOUSE_ADDRESS, AddressPrecision.HOUSE, false),
            Row(RouteNavigatorUris.YANDEX, HOUSE_ADDRESS, AddressPrecision.AREA, false),
            Row(RouteNavigatorUris.WAZE, HOUSE_ADDRESS, AddressPrecision.UNKNOWN, false),
            Row(RouteNavigatorUris.GOOGLE, "Kerkstraat, Haarlem", AddressPrecision.AREA, false),
            Row(" GOOGLE ", HOUSE_ADDRESS, AddressPrecision.AREA, true),
            Row("Google", HOUSE_ADDRESS, AddressPrecision.STREET, true),
            Row(" google ", HOUSE_ADDRESS, AddressPrecision.HOUSE, false),
        )
        for (row in cases) {
            assertEquals(
                "shouldRouteAddressByText(${row.navigator}, ${row.query}, ${row.precision})",
                row.expected,
                shouldRouteAddressByText(row.navigator, row.query, row.precision),
            )
        }
    }

    @Test
    fun `keepsSlotCoordinates drops coordinates only for a house-number address below house precision`() {
        val cases = listOf(
            Triple(HOUSE_ADDRESS, null, true),
            Triple(HOUSE_ADDRESS, "AREA", false),
            Triple(HOUSE_ADDRESS, "STREET", false),
            Triple(HOUSE_ADDRESS, "UNKNOWN", false),
            Triple(HOUSE_ADDRESS, "BOGUS", false),
            Triple(HOUSE_ADDRESS, COORD_PRECISION_HOUSE, true),
            Triple(HOUSE_ADDRESS, COORD_PRECISION_EXACT, true),
            Triple(HOUSE_ADDRESS, "house", true),
            Triple("Kerkstraat, Haarlem", "AREA", true),
            Triple(null, "AREA", true),
        )
        for ((address, precision, expected) in cases) {
            assertEquals(
                "keepsSlotCoordinates($address, $precision)",
                expected,
                keepsSlotCoordinates(address, precision),
            )
        }
    }

    @Test
    fun `normalizeCoordPrecision accepts only exact and house case-insensitively`() {
        assertEquals(COORD_PRECISION_EXACT, normalizeCoordPrecision(" exact "))
        assertEquals(COORD_PRECISION_HOUSE, normalizeCoordPrecision("House"))
        assertEquals(null, normalizeCoordPrecision(null))
        assertEquals(null, normalizeCoordPrecision(""))
        assertEquals(null, normalizeCoordPrecision("AREA"))
        assertEquals(null, normalizeCoordPrecision("BOGUS"))
    }

    // --- Slot routing through DestinationResolver (D3.4) ---

    @Test
    fun `legacy slot with a house number routes by address text on google`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = null)
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")
            as DestinationResolution.Resolved

        val destination = resolved.destination as RouteDestination.Text
        assertEquals(HOUSE_ADDRESS, destination.query)
        assertEquals("Home · $HOUSE_ADDRESS", destination.label)
        assertTrue("text the navigator must geocode is approximate", resolved.approximate)
    }

    @Test
    fun `legacy slot with a house number routes by coordinates on yandex`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = null)
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.YANDEX).resolve("home")
            as DestinationResolution.Resolved

        val destination = resolved.destination as RouteDestination.Coordinates
        assertEquals(52.38, destination.lat, 1e-9)
        assertEquals(4.65, destination.lon, 1e-9)
        assertEquals("Home · $HOUSE_ADDRESS", destination.label)
        assertFalse(resolved.approximate)
    }

    @Test
    fun `exact slot routes by coordinates on google`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = COORD_PRECISION_EXACT)
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")
            as DestinationResolution.Resolved

        assertTrue(resolved.destination is RouteDestination.Coordinates)
        assertFalse(resolved.approximate)
    }

    @Test
    fun `house precision slot routes by coordinates on google`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = COORD_PRECISION_HOUSE)
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")
            as DestinationResolution.Resolved

        assertTrue(resolved.destination is RouteDestination.Coordinates)
        assertFalse(resolved.approximate)
    }

    @Test
    fun `google slot without a house number keeps coordinates first`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = null, address = "Kerkstraat, Haarlem")
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")
            as DestinationResolution.Resolved

        assertTrue(resolved.destination is RouteDestination.Coordinates)
        assertFalse(resolved.approximate)
    }

    @Test
    fun `slot with an unknown precision string routes by text on google like a legacy slot`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = "BOGUS")
        val scope = ScopeFixture()

        val resolved = resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")
            as DestinationResolution.Resolved

        assertTrue(resolved.destination is RouteDestination.Text)
        assertTrue(resolved.approximate)
    }

    // --- D3.2 through address refs ---

    @Test
    fun `address ref on google routes by text below house and by coordinates at house or without a house number`() = runTest {
        data class Row(
            val formatted: String,
            val precision: AddressPrecision,
            val navigator: String,
            val expectedText: Boolean,
            val expectedApproximate: Boolean,
        )

        val cases = listOf(
            Row(HOUSE_ADDRESS, AddressPrecision.HOUSE, RouteNavigatorUris.GOOGLE, false, false),
            Row(HOUSE_ADDRESS, AddressPrecision.AREA, RouteNavigatorUris.GOOGLE, true, true),
            Row(HOUSE_ADDRESS, AddressPrecision.STREET, RouteNavigatorUris.GOOGLE, true, true),
            Row(HOUSE_ADDRESS, AddressPrecision.UNKNOWN, RouteNavigatorUris.GOOGLE, true, true),
            Row(HOUSE_ADDRESS, AddressPrecision.AREA, RouteNavigatorUris.YANDEX, false, true),
            Row("Kerkstraat, Haarlem", AddressPrecision.HOUSE, RouteNavigatorUris.GOOGLE, false, true),
            Row("Kerkstraat, Haarlem", AddressPrecision.AREA, RouteNavigatorUris.GOOGLE, false, true),
        )
        for (row in cases) {
            val ports = FakePorts()
            val scope = ScopeFixture()
            val ref = EntityRef.of(EntityKind.ADDRESS, 1)
            scope.entities.put(
                Entity.Address(
                    ref = ref,
                    level = EntityLevel.DETAIL,
                    provenance = Provenance("navigate", "test-geocoder", scope.turnId),
                    formatted = row.formatted,
                    lat = 52.38,
                    lon = 4.65,
                    precision = row.precision,
                ),
            )

            val resolved = resolver(ports, scope, row.navigator).resolve(ref.value)
                as DestinationResolution.Resolved

            assertEquals(
                "text routing for (${row.formatted}, ${row.precision}, ${row.navigator})",
                row.expectedText,
                resolved.destination is RouteDestination.Text,
            )
            if (row.expectedText) {
                val text = resolved.destination as RouteDestination.Text
                assertEquals(row.formatted, text.query)
                assertEquals(row.formatted, text.label)
            } else {
                val coords = resolved.destination as RouteDestination.Coordinates
                assertEquals(52.38, coords.lat, 1e-9)
                assertEquals(4.65, coords.lon, 1e-9)
                assertEquals(row.formatted, coords.label)
            }
            assertEquals(
                "approximate for (${row.formatted}, ${row.precision}, ${row.navigator})",
                row.expectedApproximate,
                resolved.approximate,
            )
        }
    }

    // --- D3.6 slot-shape log ---

    @Test
    fun `slot resolution logs the slot shape without the address or coordinates`() = runTest {
        val ports = FakePorts()
        seedHomeSlot(ports, coordPrecision = null)
        val scope = ScopeFixture()

        resolver(ports, scope, RouteNavigatorUris.GOOGLE).resolve("home")

        val lines = ShadowLog.getLogsForTag("DestinationResolver").map { it.msg }
        assertTrue(
            "slot shape line belongs on the diagnostics log: $lines",
            lines.any {
                it.contains("has_coords=true") && it.contains("coord_precision=none") &&
                    it.contains("has_house_number=true") && it.contains("route_by_text=true")
            },
        )
        assertTrue(
            "no address or coordinate value may be logged: $lines",
            lines.none { it.contains("Kerkstraat") || it.contains("52.38") },
        )

        ShadowLog.clear()
        val exactPorts = FakePorts()
        seedHomeSlot(exactPorts, coordPrecision = COORD_PRECISION_EXACT)
        resolver(exactPorts, ScopeFixture(), RouteNavigatorUris.GOOGLE).resolve("home")

        val exactLines = ShadowLog.getLogsForTag("DestinationResolver").map { it.msg }
        assertTrue(
            "exact slot shape line: $exactLines",
            exactLines.any {
                it.contains("coord_precision=EXACT") && it.contains("route_by_text=false")
            },
        )
    }

    private companion object {
        const val HOUSE_ADDRESS = "Kerkstraat 12, Haarlem"
    }
}
