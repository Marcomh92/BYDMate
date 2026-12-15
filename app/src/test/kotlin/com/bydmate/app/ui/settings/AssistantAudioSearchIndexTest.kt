package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U5 search-index tests for the assistant-audio entries: `assistant_volume`,
 * `assistant_output_route`, and `assistant_media_handling` must each exist exactly
 * once, land on the ASSISTANT section root, carry non-blank RU/EN titles and
 * keywords, and be reachable through representative RU and EN queries.
 */
class AssistantAudioSearchIndexTest {

    private val audioEntryIds = listOf(
        "assistant_volume",
        "assistant_output_route",
        "assistant_media_handling",
    )

    private fun audioEntries(): List<SettingsSearchEntry> =
        SettingsSearchIndex.entries.filter { it.id in audioEntryIds }

    @Test
    fun `assistant audio entries exist exactly once each`() {
        for (id in audioEntryIds) {
            assertEquals(
                "entry '$id' must exist exactly once",
                1,
                SettingsSearchIndex.entries.count { it.id == id },
            )
        }
    }

    @Test
    fun `assistant audio entries land on the ASSISTANT section root`() {
        val entries = audioEntries()
        assertEquals(audioEntryIds.size, entries.size)

        val expected = SettingsDestination(SettingsSection.ASSISTANT)
        for (entry in entries) {
            assertEquals("entry '${entry.id}' must target the ASSISTANT section", expected, entry.destination)
        }
    }

    @Test
    fun `assistant audio entries carry non-blank titles and keywords`() {
        val entries = audioEntries()
        assertEquals(audioEntryIds.size, entries.size)

        for (entry in entries) {
            assertTrue("entry '${entry.id}' needs a RU title", entry.titleRu.isNotBlank())
            assertTrue("entry '${entry.id}' needs an EN title", entry.titleEn.isNotBlank())
            assertNotEquals(
                "entry '${entry.id}' titleEn must be translated, not a RU copy",
                entry.titleRu,
                entry.titleEn,
            )
            assertTrue("entry '${entry.id}' needs keywords", entry.keywords.isNotEmpty())
            assertTrue(
                "entry '${entry.id}' keywords must all be non-blank",
                entry.keywords.all { it.isNotBlank() },
            )
            assertTrue(
                "entry '${entry.id}' needs at least one Latin keyword for EN reachability",
                entry.keywords.any { keyword -> keyword.any { it in 'a'..'z' || it in 'A'..'Z' } },
            )
        }
    }

    @Test
    fun `assistant audio entries resolve through representative queries`() {
        val foundByQuery = mapOf(
            "громкость" to "assistant_volume",
            "volume" to "assistant_volume",
            "канал" to "assistant_output_route",
            "output channel" to "assistant_output_route",
            "пауза" to "assistant_media_handling",
            "mute" to "assistant_media_handling",
        )
        for ((query, id) in foundByQuery) {
            val results = SettingsSearchIndex.search(query, limit = 100)
            assertTrue(
                "query '$query' must surface entry '$id', got ${results.map { it.id }}",
                results.any { it.id == id && it.destination.section == SettingsSection.ASSISTANT },
            )
            assertTrue(
                "hidden SMART_HOME section leaked for query '$query'",
                results.none { it.destination.section == SettingsSection.SMART_HOME },
            )
        }
    }
}

/*
 * Logic Verified: U5 search entries exist exactly once, target ASSISTANT root,
 * carry non-blank RU/EN titles and keywords, and resolve via RU/EN queries.
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none.
 * Review Status: self-review only; no subagent review pass.
 */
