package com.bydmate.app.agent

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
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
 * contributor modules. The 15,000-char gate stays on the legacy-only fixture in
 * [AgentSchemaPrefixTest]; the full keyed set carries the A2 ratchet ceiling of 30,000 UTF-8
 * bytes asserted below (no headroom above it). Measured 2026-12-17 (T1, post-A2 diet):
 * legacy 14,466 chars / 14,471 bytes, keyed full 29,825 chars / 29,832 bytes, keyless full
 * 24,188 chars / 24,195 bytes, keyed place-off 28,596 chars / 28,603 bytes; counts
 * 53 keyed / 48 keyless / 52 place-off / 35 detached, all byte-stable over two builds — see
 * the `SCHEMA_BUDGET` lines printed by this class.
 */
class BraveSchemaBudgetTest {

    private fun settingsWithBrave(keyPresent: Boolean): SettingsRepository {
        val dao = FakeSettingsDao(
            if (keyPresent) mapOf(SettingsRepository.KEY_BRAVE_API_KEY to "brave-key") else emptyMap(),
        )
        return SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    }

    // Shared with the offline eval harness (AgentToolsFixture.kt): one wiring for both.
    private fun fullContributorSet(
        settings: SettingsRepository,
        includePlaceDetails: Boolean = true,
    ): Set<AgentToolContributor> = fullContributorSetForTest(settings, includePlaceDetails)

    private fun toolsWithFullSet(
        keyPresent: Boolean,
        includePlaceDetails: Boolean = true,
    ): AgentTools {
        val settings = settingsWithBrave(keyPresent)
        val tools = agentTools(settingsRepository = settings)
        tools.injectAgentFeatureTools(
            AgentFeatureTools(fullContributorSet(settings, includePlaceDetails)),
        )
        return tools
    }

    private fun functionNamed(schemas: org.json.JSONArray, name: String): org.json.JSONObject =
        (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == name }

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
        // The binding cap also lives in AgentSchemaPrefixTest; this records the number here.
        assertTrue(
            "legacy fixture must stay <= 15,000 chars, got ${legacy.length}",
            legacy.length <= 15_000,
        )
    }

    // A2 ratchet: the full keyed schema must never creep back over 30,000 UTF-8 bytes.
    // Measured post-diet: 29,832 bytes / 29,825 chars.
    @Test fun `full keyed schema stays within the 30000 byte ratchet ceiling`() = runTest {
        val keyed = toolsWithFullSet(keyPresent = true).schemas().toString()
        val bytes = keyed.toByteArray(Charsets.UTF_8).size
        println("SCHEMA_BUDGET ratchet keyed chars=${keyed.length} bytes=$bytes ceiling=30000")
        assertTrue(
            "full keyed schema is $bytes UTF-8 bytes, over the 30,000 ratchet ceiling",
            bytes <= 30_000,
        )
    }

    // Place-off and detached builds must be byte-stable over two builds, like keyed/keyless.
    @Test fun `place-off and detached builds are byte-stable over two builds`() = runTest {
        val placeOffFirst = toolsWithFullSet(keyPresent = true, includePlaceDetails = false)
            .schemas().toString()
        val placeOffSecond = toolsWithFullSet(keyPresent = true, includePlaceDetails = false)
            .schemas().toString()
        println(
            "SCHEMA_BUDGET place-off-double chars=${placeOffFirst.length} " +
                "bytes=${placeOffFirst.toByteArray(Charsets.UTF_8).size} stable=${placeOffFirst == placeOffSecond}",
        )
        assertEquals("place-off build must be byte-stable", placeOffFirst, placeOffSecond)

        val detachedFirst = toolsWithFullSet(keyPresent = true)
            .schemas(includeAutomationTools = false).toString()
        val detachedSecond = toolsWithFullSet(keyPresent = true)
            .schemas(includeAutomationTools = false).toString()
        println(
            "SCHEMA_BUDGET detached-double chars=${detachedFirst.length} " +
                "bytes=${detachedFirst.toByteArray(Charsets.UTF_8).size} stable=${detachedFirst == detachedSecond}",
        )
        assertEquals("detached build must be byte-stable", detachedFirst, detachedSecond)
    }

    // U2-CORE acceptance criterion: adding `call_place` raises the live exposure by one
    // (53 keyed / 48 keyless) while the detached count stays 35 because call tools are not
    // offered in automation. The key gates only the five Brave tools; the automation filter
    // withholds run/set/create/guide plus remember/forget and every non-automation pack.
    @Test fun `assembled exposure counts stay 53 keyed 48 keyless 52 place-off live and 35 detached`() = runTest {
        assertEquals(
            52,
            toolNames(toolsWithFullSet(keyPresent = true, includePlaceDetails = false).schemas()).size,
        )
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

    // U4: keyed with place_details withheld is 52 (53 minus place_details); the
    // brave_place_search description then drops the preference/fallback line, and
    // with place_details offered it carries exactly that line.
    @Test fun `keyed place-off exposure is 52 and brave place description drops the preference line`() = runTest {
        val placeOff = toolsWithFullSet(keyPresent = true, includePlaceDetails = false)
        val schemas = placeOff.schemas()
        val names = toolNames(schemas)
        println(
            "SCHEMA_BUDGET place-off chars=${schemas.toString().length} " +
                "bytes=${schemas.toString().toByteArray(Charsets.UTF_8).size} count=${names.size}",
        )
        assertEquals(52, names.size)
        assertFalse("place_details must be absent in the place-off build", "place_details" in names)
        assertEquals(
            bravePlaceSearchDescription(placeDetailsAvailable = false),
            functionNamed(schemas, "brave_place_search").getString("description"),
        )

        val placeOn = toolsWithFullSet(keyPresent = true, includePlaceDetails = true).schemas()
        assertEquals(53, toolNames(placeOn).size)
        val description = functionNamed(placeOn, "brave_place_search").getString("description")
        assertEquals(bravePlaceSearchDescription(placeDetailsAvailable = true), description)
        assertTrue(
            "preference line must point one named place at place_details first",
            description.contains("For one specific named place, use place_details first."),
        )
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
