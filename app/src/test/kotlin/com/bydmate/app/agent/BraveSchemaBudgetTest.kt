package com.bydmate.app.agent

import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.choice.ChoiceToolContributor
import com.bydmate.app.agent.contacts.ContactsToolContributor
import com.bydmate.app.agent.context.ContextToolContributor
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.place.PlaceDetailsToolContributor
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.PoiSearchCache
import com.bydmate.app.agent.poi.PoiToolContributor
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AC2 (narrowed 2026-12-15) measurement: a manually built full contributor set (mirrors the
 * Hilt `@IntoSet` set: Brave + Call + Choice + Contacts + Context + Navigation + Place + POI)
 * plus the legacy [AgentTools] prefix is measured in chars and UTF-8 bytes with the Brave key on and
 * off, and must stay byte-stable across repeated builds. Manually built: adding a Hilt
 * contributor without updating [fullContributorSet] silently narrows this measurement, so the
 * pack list below must be kept in sync with `di/BraveContributorModule` and the other
 * contributor modules. No absolute cap is asserted here: the 15,000-char gate stays on the
 * legacy-only fixture in [AgentSchemaPrefixTest], and the pre-existing full-set overage is
 * recorded in `known_issues/BUG-008-full-tool-schema-over-15k.md` (measured 2026-12-16
 * post-W1: keyed 22,477 chars / 22,479 bytes, keyless 16,783 / 16,785, legacy 12,558 / 12,560;
 * the keyed figure grew with the six-parameter `web_search` schema and the Brave-pack rewording —
 * BUG-008 still holds older numbers; see also the `SCHEMA_BUDGET` lines printed by this class).
 */
class BraveSchemaBudgetTest {

    private fun settingsWithBrave(keyPresent: Boolean): SettingsRepository {
        val dao = FakeSettingsDao(
            if (keyPresent) mapOf(SettingsRepository.KEY_BRAVE_API_KEY to "brave-key") else emptyMap(),
        )
        return SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    }

    private fun fullContributorSet(settings: SettingsRepository): Set<AgentToolContributor> {
        val http = OkHttpClient()
        val brave = BraveToolContributor(
            BraveSearchClient(http),
            BravePlacePoiClient(http, PoiSearchCache()),
            settings,
        )
        return setOf(
            brave,
            CallToolContributor(),
            ChoiceToolContributor(mockk(relaxed = true)),
            ContactsToolContributor(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)),
            ContextToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            NavigationToolContributor(mockk(relaxed = true), mockk(relaxed = true)),
            PlaceDetailsToolContributor(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ),
            PoiToolContributor(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ),
        )
    }

    private fun toolsWithFullSet(keyPresent: Boolean): AgentTools {
        val settings = settingsWithBrave(keyPresent)
        val tools = agentTools(settingsRepository = settings)
        tools.injectAgentFeatureTools(AgentFeatureTools(fullContributorSet(settings)))
        return tools
    }

    private fun toolNames(schemas: org.json.JSONArray): List<String> =
        (0 until schemas.length()).map { schemas.getJSONObject(it).getJSONObject("function").getString("name") }

    @Test fun `full set with brave key on is measured stable and carries the five brave tools`() = runTest {
        val first = toolsWithFullSet(keyPresent = true).schemas().toString()
        // A second freshly built set (not the same instance) must serialize identically.
        val second = toolsWithFullSet(keyPresent = true).schemas().toString()
        val chars = first.length
        val bytes = first.toByteArray(Charsets.UTF_8).size
        println("SCHEMA_BUDGET brave=on chars=$chars bytes=$bytes stable=${first == second}")
        assertTrue("byte-stability violated", first == second)
        val names = toolNames(toolsWithFullSet(keyPresent = true).schemas())
        assertTrue("expected 5 brave tools, got: $names", BRAVE_TOOLS.all { it in names })
    }

    @Test fun `full set with brave key off is measured stable and hides the five brave tools`() = runTest {
        val first = toolsWithFullSet(keyPresent = false).schemas().toString()
        val second = toolsWithFullSet(keyPresent = false).schemas().toString()
        val chars = first.length
        val bytes = first.toByteArray(Charsets.UTF_8).size
        println("SCHEMA_BUDGET brave=off chars=$chars bytes=$bytes stable=${first == second}")
        assertTrue("byte-stability violated", first == second)
        val names = toolNames(toolsWithFullSet(keyPresent = false).schemas())
        assertTrue("brave tools must be absent without key, got: $names", BRAVE_TOOLS.none { it in names })
    }

    @Test fun `brave tools are statically advertised but only available when keyed`() = runTest {
        val keyed = AgentFeatureTools(fullContributorSet(settingsWithBrave(true)))
        val unkeyed = AgentFeatureTools(fullContributorSet(settingsWithBrave(false)))
        // Static (ungated) schemas always list the pack: supports/advertised ignore availability.
        assertTrue(BRAVE_TOOLS.all { keyed.supports(it) })
        assertTrue(BRAVE_TOOLS.all { unkeyed.supports(it) })
        assertTrue(BRAVE_TOOLS.all { keyed.advertised(it) })
        assertTrue(BRAVE_TOOLS.all { unkeyed.advertised(it) })
        // Live availability follows the key.
        assertTrue(BRAVE_TOOLS.all { keyed.availableAdvertised(it) })
        assertTrue(BRAVE_TOOLS.none { unkeyed.availableAdvertised(it) })
        // Fragmentation guard: the full-set measurement stays informative.
        val on = toolsWithFullSet(true).schemas().toString()
        val off = toolsWithFullSet(false).schemas().toString()
        println("SCHEMA_BUDGET keyed-vs-unkeyed chars=${on.length}/${off.length} bytes=${on.toByteArray(Charsets.UTF_8).size}/${off.toByteArray(Charsets.UTF_8).size}")
        assertFalse("keyed and unkeyed schema sets must differ", on == off)
    }

    @Test fun `legacy-only fixture measurement stays informative`() = runTest {
        val legacy = agentToolSchemas(true).toString()
        println("SCHEMA_BUDGET legacy chars=${legacy.length} bytes=${legacy.toByteArray(Charsets.UTF_8).size}")
        assertTrue("legacy fixture must be non-empty", legacy.length > 1_000)
        // The binding cap lives in AgentSchemaPrefixTest; this records the number for the report.
    }

    // U2-CORE acceptance criterion: adding `call_place` raises the live exposure by one
    // (53 keyed / 48 keyless) while the detached count stays 35 because call tools are not
    // offered in automation. The key gates only the five Brave tools; the automation filter
    // withholds run/set/create/guide plus remember/forget and every non-automation pack.
    @Test fun `assembled exposure counts stay 53 keyed 48 keyless live and 35 detached`() = runTest {
        assertEquals(53, toolNames(toolsWithFullSet(keyPresent = true).schemas()).size)
        assertEquals(48, toolNames(toolsWithFullSet(keyPresent = false).schemas()).size)
        assertEquals(
            35,
            toolNames(toolsWithFullSet(keyPresent = true).schemas(includeAutomationTools = false)).size,
        )
        assertEquals(
            35,
            toolNames(toolsWithFullSet(keyPresent = false).schemas(includeAutomationTools = false)).size,
        )
    }

    // W1/A1: in the full set the keyed web_search carries the six grounding params and the
    // keyless one stays minimal. The 53/48/35 exposure counts themselves are pinned by the
    // neighboring `assembled exposure counts stay 53 keyed 48 keyless live and 35 detached` test.
    @Test fun `full set web_search variant follows the brave key`() = runTest {
        suspend fun webSearch(keyPresent: Boolean): org.json.JSONObject {
            val schemas = toolsWithFullSet(keyPresent).schemas()
            return (0 until schemas.length())
                .map { schemas.getJSONObject(it).getJSONObject("function") }
                .first { it.getString("name") == "web_search" }
        }
        val keyed = webSearch(true)
        assertEquals(
            6,
            keyed.getJSONObject("parameters").getJSONObject("properties").length(),
        )
        assertEquals(
            1,
            webSearch(false).getJSONObject("parameters").getJSONObject("properties").length(),
        )
        val on = toolsWithFullSet(true).schemas().toString()
        val off = toolsWithFullSet(false).schemas().toString()
        println(
            "SCHEMA_BUDGET w1 keyed chars=${on.length} bytes=${on.toByteArray(Charsets.UTF_8).size} " +
                "keyless chars=${off.length} bytes=${off.toByteArray(Charsets.UTF_8).size}",
        )
    }

    // U2's central contract is all-English instructions: a stray Russian fragment in any core
    // or contributor schema description would slip past the per-description spot pins. Tool
    // *result* error strings are intentionally Russian data and live outside the schemas, so
    // this guard only walks serialized schemas.
    @Test fun `assembled schemas carry no cyrillic instruction text`() = runTest {
        for (keyPresent in listOf(true, false)) {
            val live = toolsWithFullSet(keyPresent).schemas().toString()
            assertFalse("Cyrillic leaked into keyed=$keyPresent schemas", CYRILLIC.containsMatchIn(live))
            val detached = toolsWithFullSet(keyPresent).schemas(includeAutomationTools = false).toString()
            assertFalse("Cyrillic leaked into keyed=$keyPresent detached schemas", CYRILLIC.containsMatchIn(detached))
        }
    }

    private companion object {
        val CYRILLIC = Regex("[\\u0400-\\u04FF]")
        val BRAVE_TOOLS = listOf(
            "brave_local_search",
            "brave_news_search",
            "brave_video_search",
            "brave_image_search",
            "brave_place_search",
        )
    }
}
