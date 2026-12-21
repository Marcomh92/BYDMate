package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.Section5Fixtures
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.COORD_PRECISION_EXACT
import com.bydmate.app.assistant.ports.RouteDestination
import com.bydmate.app.assistant.ports.SavedPlace
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Home-slot routing and slot-vs-saved-place precedence (D3.4), split out of
 * [NavigateToolsTest] for detekt LargeClass. Test bodies are unchanged from there:
 * EXACT-seeded slots keep the coordinates-first intent, and the legacy fixture slot
 * (house-number address, no precision) routes by address text on the default Google
 * navigator.
 */
class NavigateHomePrecisionTest {

    private val settings = AssistantSettings(FakeSharedPreferences())

    private fun json(result: com.bydmate.app.assistant.tools.ToolResult) = JSONObject(result.json)

    private fun navigateTool(ports: FakePorts) =
        NavigateTool(ports.routeLauncher, ports.memory, ports.savedPlaces, ports.contacts, settings)

    /** [NavigateTool] whose Home/Work keyword matching runs in [language]. */
    private fun navigateTool(ports: FakePorts, language: VoiceLanguage) =
        NavigateTool(
            ports.routeLauncher,
            ports.memory,
            ports.savedPlaces,
            ports.contacts,
            AssistantSettings(FakeSharedPreferences().seed(VoiceLanguage.PREF_KEY, language.code)),
        )

    /**
     * Seeds the fixture home/work slot as EXACT so slot-vs-saved-place precedence and
     * coordinates-first tests keep their original intent under D3.4: the legacy fixture
     * slots (house-number address, no precision) route by address text on Google.
     */
    private fun FakePorts.seedExactHome() =
        memory.seedSlot(Section5Fixtures.homeSlot.copy(coordPrecision = COORD_PRECISION_EXACT))

    private fun FakePorts.seedExactWork() =
        memory.seedSlot(Section5Fixtures.workSlot.copy(coordPrecision = COORD_PRECISION_EXACT))

    @Test
    fun `navigate home uses the saved slot coordinates`() = runTest {
        val ports = FakePorts()
        ports.seedExactHome()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context())

        assertEquals("started", result.status)
        assertEquals(24, json(result).getInt("eta_min"))
        val launch = ports.routeLauncher.launches.single()
        val destination = launch.destination as RouteDestination.Coordinates
        assertEquals(52.387, destination.lat, 1e-9)
        assertEquals(4.646, destination.lon, 1e-9)
        assertEquals("Home \u00b7 Kerkstraat 12, Haarlem", destination.label)
        assertFalse("an EXACT slot keeps the coordinates route, not the D3.4 text route", launch.approximate)
    }

    @Test
    fun `contains-only saved places do not hijack localized home and work keywords`() = runTest {
        val dom = "\u0434\u043E\u043C"
        val domodedovo = "\u0414\u043E\u043C\u043E\u0434\u0435\u0434\u043E\u0432\u043E"
        val isWord = "i\u015F"
        val isMerkezi = "\u0130\u015F Merkezi"
        // input, saved place merely containing the input, slot labellised home/work.
        // M2 language scope: each keyword only beats the contains-match in its own
        // voice language (plus English), so every case runs in that language; under
        // another language the same word is just a place name and the contains-match
        // would legitimately win instead.
        val cases = listOf(
            Triple("casa", "Casablanca", "home"),
            Triple(dom, domodedovo, "home"),
            Triple("office", "Office park", "work"),
            Triple("werk", "Werkplaats", "work"),
            Triple(isWord, isMerkezi, "work"),
        )
        val languages = mapOf(
            "casa" to VoiceLanguage.ES,
            dom to VoiceLanguage.RU,
            "office" to VoiceLanguage.EN,
            "werk" to VoiceLanguage.NL,
            isWord to VoiceLanguage.TR,
        )
        for ((input, savedName, slot) in cases) {
            val ports = FakePorts()
            if (slot == "home") ports.seedExactHome() else ports.seedExactWork()
            ports.savedPlaces.places = listOf(
                SavedPlace(id = 9L, name = savedName, address = "Far away 1", lat = 51.0, lon = 5.0),
            )
            val tool = navigateTool(ports, languages.getValue(input))
            val args = JSONObject().put("to", input).toString()

            val result = tool.execute(validatedArgs(tool, args), ScopeFixture().context())

            assertEquals("input=$input status", "started", result.status)
            val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
            val expectedLat = if (slot == "home") 52.387 else 52.385
            assertEquals("input=$input must reach the $slot slot, not $savedName", expectedLat, destination.lat, 1e-9)
            assertTrue(
                "input=$input label must name the slot: ${destination.label}",
                destination.label.startsWith(if (slot == "home") "Home" else "Work"),
            )
        }
    }

    @Test
    fun `canonical home word wins over an exact saved place named Home`() = runTest {
        val ports = FakePorts()
        ports.seedExactHome()
        ports.savedPlaces.places = listOf(SavedPlace(id = 1L, name = "Home", address = "Elsewhere 1", lat = 51.0, lon = 5.0))
        val tool = navigateTool(ports)

        val result = tool.execute(validatedArgs(tool, """{"to":"home"}"""), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals("canonical home addresses the slot", 52.387, destination.lat, 1e-9)
    }

    @Test
    fun `localized spoken home form resolves the slot when no saved place matches`() = runTest {
        val ports = FakePorts()
        ports.seedExactHome()
        ports.savedPlaces.places = emptyList()
        val tool = navigateTool(ports)
        val args = JSONObject().put("to", "\u0434\u043E\u043C\u043E\u0439").toString()

        val result = tool.execute(validatedArgs(tool, args), ScopeFixture().context())

        assertEquals("started", result.status)
        val destination = ports.routeLauncher.launches.single().destination as RouteDestination.Coordinates
        assertEquals(52.387, destination.lat, 1e-9)
    }

    @Test
    fun `legacy saved home with a house number routes by text approximate on the default navigator`() = runTest {
        // D3.4: the seeded fixture slot is legacy (house-number address, no coord precision)
        // and the default navigator in these tests is Google, which geocodes the full
        // address itself — so home starts as a text route flagged approximate.
        val ports = FakePorts()
        val scope = ScopeFixture()
        val tool = navigateTool(ports)
        ports.seedHome()

        val byHome = json(tool.execute(validatedArgs(tool, """{"to":"home"}"""), scope.context()))

        assertEquals("started", byHome.getString("status"))
        assertTrue("legacy house-number slot on Google is approximate", byHome.getBoolean("approximate"))
        assertTrue(
            "hint names the address text used",
            byHome.getString("hint").contains("the address \"Kerkstraat 12, Haarlem\""),
        )
        val launch = ports.routeLauncher.launches.single()
        val destination = launch.destination as RouteDestination.Text
        assertEquals("Kerkstraat 12, Haarlem", destination.query)
        assertEquals("Home \u00b7 Kerkstraat 12, Haarlem", destination.label)
        assertTrue(launch.approximate)
    }
}
