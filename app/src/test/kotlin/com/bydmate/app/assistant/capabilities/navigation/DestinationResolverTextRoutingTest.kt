package com.bydmate.app.assistant.capabilities.navigation

import com.bydmate.app.agent.place.AddressPrecision
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.ports.AddressCandidate
import com.bydmate.app.assistant.ports.AddressResolveOutcome
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.RouteLaunchOutcome
import com.bydmate.app.assistant.ports.RouteLaunchRequest
import com.bydmate.app.assistant.ports.RouteLauncherPort
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D3.4 non-slot text routing of [DestinationResolver]: on Google Maps a house-number query
 * matched below [AddressPrecision.HOUSE] routes by the original query text instead of the
 * weaker match's coordinates, so a town-centre match cannot send the driver to the wrong
 * point. Covers the free-text (`resolvedOutcome`), single-candidate and contact entry points;
 * the address-ref entry point and the shared predicates are pinned in
 * [DestinationResolverPrecisionTest]. Non-Google navigators, `HOUSE` matches and queries
 * without a house number keep coordinates-first.
 */
class DestinationResolverTextRoutingTest {

    /** Launcher stub whose single [resolveOutcome] every test sets; launches are never used. */
    private class StubLauncher(var resolveOutcome: AddressResolveOutcome) : RouteLauncherPort {
        override suspend fun resolveAddress(query: String): AddressResolveOutcome = resolveOutcome

        override suspend fun launch(request: RouteLaunchRequest): RouteLaunchOutcome =
            RouteLaunchOutcome.Started(
                provider = "stub",
                destination = request.destination.label,
                approximate = request.approximate,
            )
    }

    private fun resolver(
        launcher: RouteLauncherPort,
        ports: FakePorts,
        scope: ScopeFixture,
        navigator: String,
    ) = DestinationResolver(
        scope = scope.scope,
        routeLauncher = launcher,
        memory = ports.memory,
        savedPlaces = ports.savedPlaces,
        contacts = ports.contacts,
        language = { VoiceLanguage.EN },
        navigatorId = { navigator },
    )

    private fun townCentreResolved(precision: AddressPrecision) = AddressResolveOutcome.Resolved(
        destination = RouteDestination.Coordinates(lat = TOWN_LAT, lon = TOWN_LON, label = TOWN_LABEL),
        backend = BACKEND,
        approximate = true,
        precision = precision,
    )

    @Test
    fun `free text house number matched below house on google routes by the original query`() = runTest {
        for (precision in listOf(AddressPrecision.AREA, AddressPrecision.STREET, AddressPrecision.UNKNOWN)) {
            val ports = FakePorts()
            val launcher = StubLauncher(townCentreResolved(precision))

            val resolved = resolver(launcher, ports, ScopeFixture(), RouteNavigatorUris.GOOGLE)
                .resolve(HOUSE_QUERY) as DestinationResolution.Resolved

            val destination = resolved.destination as RouteDestination.Text
            assertEquals("precision=$precision routes by the query, not the town label", HOUSE_QUERY, destination.query)
            assertEquals("precision=$precision", HOUSE_QUERY, destination.label)
            assertTrue("precision=$precision text routing is approximate", resolved.approximate)
            assertEquals("precision=$precision", BACKEND, resolved.backend)
            val candidate = resolved.candidate
            assertNotNull("precision=$precision keeps a text-only candidate for add_stop reuse", candidate)
            assertEquals("precision=$precision", HOUSE_QUERY, candidate!!.formatted)
            assertEquals("precision=$precision", precision, candidate.precision)
            assertNull("precision=$precision candidate carries no coordinates", candidate.lat)
            assertNull("precision=$precision candidate carries no coordinates", candidate.lon)
        }
    }

    @Test
    fun `free text house number keeps coordinates at house precision on google and on yandex below house`() = runTest {
        val housePorts = FakePorts()
        val houseLauncher = StubLauncher(
            AddressResolveOutcome.Resolved(
                destination = RouteDestination.Coordinates(lat = TOWN_LAT, lon = TOWN_LON, label = HOUSE_QUERY),
                backend = BACKEND,
                approximate = false,
                precision = AddressPrecision.HOUSE,
            ),
        )
        val houseResolved = resolver(houseLauncher, housePorts, ScopeFixture(), RouteNavigatorUris.GOOGLE)
            .resolve(HOUSE_QUERY) as DestinationResolution.Resolved
        val houseCoords = houseResolved.destination as RouteDestination.Coordinates
        assertEquals(TOWN_LAT, houseCoords.lat, 1e-9)
        assertEquals(HOUSE_QUERY, houseCoords.label)
        assertFalse("a HOUSE match is exact", houseResolved.approximate)
        assertEquals(HOUSE_QUERY, houseResolved.candidate?.formatted)

        val yandexPorts = FakePorts()
        val yandexLauncher = StubLauncher(townCentreResolved(AddressPrecision.AREA))
        val yandexResolved = resolver(yandexLauncher, yandexPorts, ScopeFixture(), RouteNavigatorUris.YANDEX)
            .resolve(HOUSE_QUERY) as DestinationResolution.Resolved
        val yandexCoords = yandexResolved.destination as RouteDestination.Coordinates
        assertEquals(TOWN_LAT, yandexCoords.lat, 1e-9)
        assertEquals(TOWN_LON, yandexCoords.lon, 1e-9)
        assertEquals(TOWN_LABEL, yandexCoords.label)
        assertTrue("the weaker match stays approximate on a non-Google navigator", yandexResolved.approximate)
        assertEquals(TOWN_LABEL, yandexResolved.candidate?.formatted)
        assertTrue(yandexResolved.candidate?.lat == TOWN_LAT)
    }

    @Test
    fun `single candidate below house on google routes by the query and keeps a text-only candidate`() = runTest {
        val ports = FakePorts()
        val launcher = StubLauncher(
            AddressResolveOutcome.Candidates(
                candidates = listOf(
                    AddressCandidate(
                        formatted = TOWN_LABEL,
                        lat = TOWN_LAT,
                        lon = TOWN_LON,
                        precision = AddressPrecision.AREA,
                    ),
                ),
                backend = BACKEND,
            ),
        )

        val resolved = resolver(launcher, ports, ScopeFixture(), RouteNavigatorUris.GOOGLE)
            .resolve(HOUSE_QUERY) as DestinationResolution.Resolved

        val destination = resolved.destination as RouteDestination.Text
        assertEquals(HOUSE_QUERY, destination.query)
        assertEquals(HOUSE_QUERY, destination.label)
        assertTrue(resolved.approximate)
        assertEquals(BACKEND, resolved.backend)
        val candidate = resolved.candidate
        assertNotNull(candidate)
        assertEquals(HOUSE_QUERY, candidate!!.formatted)
        assertEquals(AddressPrecision.AREA, candidate.precision)
        assertNull(candidate.lat)
    }

    @Test
    fun `contact address matched below house on google routes by the contact address text`() = runTest {
        val ports = FakePorts()
        val scope = ScopeFixture()
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        scope.entities.put(
            Entity.Contact(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("contact_details", "fake-contacts", scope.turnId),
                name = "Anna de Vries",
                lookupKey = "anna-de-vries",
                addresses = listOf(HOUSE_QUERY),
            ),
        )
        val launcher = StubLauncher(townCentreResolved(AddressPrecision.AREA))

        val resolved = resolver(launcher, ports, scope, RouteNavigatorUris.GOOGLE)
            .resolve(ref.value) as DestinationResolution.Resolved

        val destination = resolved.destination as RouteDestination.Text
        assertEquals(HOUSE_QUERY, destination.query)
        assertEquals(HOUSE_QUERY, destination.label)
        assertTrue(resolved.approximate)
        assertEquals(HOUSE_QUERY, resolved.candidate?.formatted)
    }

    @Test
    fun `free text without a house number keeps coordinates on google below house`() = runTest {
        val ports = FakePorts()
        val launcher = StubLauncher(townCentreResolved(AddressPrecision.AREA))

        val resolved = resolver(launcher, ports, ScopeFixture(), RouteNavigatorUris.GOOGLE)
            .resolve("Kerkstraat, Puiflijk") as DestinationResolution.Resolved

        val destination = resolved.destination as RouteDestination.Coordinates
        assertEquals(TOWN_LAT, destination.lat, 1e-9)
        assertEquals(TOWN_LABEL, destination.label)
        assertTrue("a non-house match below house stays approximate, coordinates-first", resolved.approximate)
    }

    private companion object {
        const val HOUSE_QUERY = "Hosterd 38, Puiflijk"
        const val TOWN_LABEL = "Puiflijk"
        const val TOWN_LAT = 51.884
        const val TOWN_LON = 5.578
        const val BACKEND = "stub-geocoder"
    }
}
