package com.bydmate.app.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U1: the persisted free-fact limit (SharedPreferences "voice", key
 * [DriverMemory.KEY_MAX_FACTS]). The in-memory paths live in [DriverMemoryTest];
 * everything here needs a real preferences file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DriverMemoryMaxFactsTest {

    // The "voice" file name is literal on purpose: backup and existing stored data
    // depend on it, so a renamed DriverMemory.PREFS_NAME must fail this helper, not move with it.
    private fun prefs() = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("voice", Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs().edit().clear().commit()
        assertEquals("voice", DriverMemory.PREFS_NAME)
    }

    @Test fun `storage contract uses the voice prefs file and the documented key`() {
        assertEquals("voice", DriverMemory.PREFS_NAME)
        assertEquals("agent_memory_max_facts", DriverMemory.KEY_MAX_FACTS)
    }

    @Test fun default_limit_is_12_when_no_pref_is_stored() {
        assertFalse(prefs().contains(DriverMemory.KEY_MAX_FACTS))
        assertEquals(DriverMemory.MAX_FACTS, DriverMemory(prefs()).maxFacts)
        assertEquals(12, DriverMemory(prefs()).maxFacts)
    }

    @Test fun stored_pref_is_read_live_without_a_new_instance() {
        val mem = DriverMemory(prefs())
        assertEquals(12, mem.maxFacts)
        prefs().edit().putInt(DriverMemory.KEY_MAX_FACTS, 5).apply()
        assertEquals(5, mem.maxFacts)
    }

    @Test fun out_of_range_stored_pref_is_clamped_to_1_to_50() {
        prefs().edit().putInt(DriverMemory.KEY_MAX_FACTS, 0).apply()
        assertEquals(DriverMemory.MIN_FACT_LIMIT, DriverMemory(prefs()).maxFacts)
        prefs().edit().putInt(DriverMemory.KEY_MAX_FACTS, 999).apply()
        assertEquals(DriverMemory.MAX_FACT_LIMIT, DriverMemory(prefs()).maxFacts)
    }

    @Test fun wrong_type_stored_pref_falls_back_to_the_default() {
        // A corrupt value (e.g. written by an older build under the same key) must not crash reads.
        prefs().edit().putString(DriverMemory.KEY_MAX_FACTS, "lots").commit()
        assertEquals(DriverMemory.MAX_FACTS, DriverMemory(prefs()).maxFacts)
    }

    @Test fun accepted_limit_persists_and_is_picked_up_by_a_new_instance() {
        assertEquals(MaxFactsResult.Updated(7), DriverMemory(prefs()).setMaxFacts(7))
        assertEquals(7, prefs().getInt(DriverMemory.KEY_MAX_FACTS, -1))
        assertEquals(7, DriverMemory(prefs()).maxFacts)
    }

    @Test fun rejected_limits_persist_nothing_and_leave_the_live_limit_alone() {
        val mem = DriverMemory(prefs())
        mem.remember("fact one")
        mem.remember("fact two")
        assertTrue(mem.setMaxFacts(1) is MaxFactsResult.BelowCurrentFacts)
        assertTrue(mem.setMaxFacts(0) is MaxFactsResult.InvalidRange)
        assertTrue(mem.setMaxFacts(DriverMemory.MAX_FACT_LIMIT + 1) is MaxFactsResult.InvalidRange)
        assertFalse(prefs().contains(DriverMemory.KEY_MAX_FACTS))
        assertEquals(DriverMemory.MAX_FACTS, mem.maxFacts)
        assertEquals(2, mem.facts().size)
    }

    @Test fun lru_eviction_honors_the_stored_custom_limit() {
        val mem = DriverMemory(prefs())
        assertEquals(MaxFactsResult.Updated(2), mem.setMaxFacts(2))
        mem.remember("first", nowMs = 1L)
        mem.remember("second", nowMs = 2L)
        // A fresh instance over the same prefs file must evict the same way (limit is stored, not cached).
        val reread = DriverMemory(prefs())
        val result = reread.remember("third", nowMs = 3L)
        assertEquals("first", (result as RememberResult.Stored).evicted)
        assertEquals(listOf("second", "third"), reread.facts())
    }

    @Test fun stored_limit_boundary_1_keeps_only_the_newest_fact() {
        val mem = DriverMemory(prefs())
        assertEquals(MaxFactsResult.Updated(1), mem.setMaxFacts(1))
        mem.remember("first", nowMs = 1L)
        mem.remember("second", nowMs = 2L)
        assertEquals(listOf("second"), mem.facts())
        assertEquals(1, DriverMemory(prefs()).maxFacts)
    }
}
