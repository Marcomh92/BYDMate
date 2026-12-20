package com.bydmate.app.assistant.memory

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.data.backup.BackupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round-3 M1: the raw corrupt copy of an unreadable `assistant_memory_v3` value.
 *
 * The `_corrupt` key holds the latest unparseable copy only (a newer corruption
 * replaces it, blank input never creates one), `forgetAll` removes it with the
 * rest of the memory, and a backup export never carries it out of the device.
 */
class MemoryCorruptBackupRound3Test {

    private fun storeOver(prefs: FakeSharedPreferences): MemoryStore = MemoryStore(prefs, clock = { NOW_MS })

    @Test
    fun `corrupt backup holds the latest unreadable copy only`() {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, "{corrupt-one")
        storeOver(prefs).snapshot()
        assertEquals(
            "{corrupt-one",
            prefs.getString(MemoryStore.KEY_MEMORY_V3_CORRUPT, null),
        )

        // A later corruption under a fresh store replaces the backup wholesale:
        // only the newest copy survives, never an accumulation.
        prefs.seed(AssistantSettings.KEY_MEMORY_V3, "{corrupt-two")
        val second = storeOver(prefs)
        assertTrue("the fallback store is empty and usable", second.snapshot().isEmpty)
        assertEquals(
            "{corrupt-two",
            prefs.getString(MemoryStore.KEY_MEMORY_V3_CORRUPT, null),
        )
    }

    @Test
    fun `blank stored value gets no corrupt backup`() {
        for (blank in listOf("", "   ", "\n\t")) {
            val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, blank)
            assertTrue(storeOver(prefs).snapshot().isEmpty)
            assertFalse(
                "blank input <$blank> must not be backed up",
                prefs.contains(MemoryStore.KEY_MEMORY_V3_CORRUPT),
            )
        }
        // Absent key: nothing to back up either.
        val absent = FakeSharedPreferences()
        assertTrue(storeOver(absent).snapshot().isEmpty)
        assertFalse(absent.contains(MemoryStore.KEY_MEMORY_V3_CORRUPT))
    }

    @Test
    fun `forgetAll removes the corrupt backup`() {
        val prefs = FakeSharedPreferences().seed(AssistantSettings.KEY_MEMORY_V3, "{corrupt-one")
        val store = storeOver(prefs)
        store.snapshot()
        assertTrue(prefs.contains(MemoryStore.KEY_MEMORY_V3_CORRUPT))

        store.forgetAll()

        assertFalse(
            "forget everything must delete the raw corrupt copy too",
            prefs.contains(MemoryStore.KEY_MEMORY_V3_CORRUPT),
        )
    }

    @Test
    fun `backup manager excludes the corrupt key but keeps the memory itself backed up`() {
        val voiceExcluded = BackupManager.EXCLUDED_PREFS_KEYS["voice"].orEmpty()
        assertTrue(
            "the corrupt copy is personal data and must never travel in an export",
            MemoryStore.KEY_MEMORY_V3_CORRUPT in voiceExcluded,
        )
        assertTrue(BackupManager.isExcluded(voiceExcluded, MemoryStore.KEY_MEMORY_V3_CORRUPT))
        assertFalse(
            "the live v3 memory store itself stays in backups",
            BackupManager.isExcluded(voiceExcluded, AssistantSettings.KEY_MEMORY_V3),
        )
        // The excluded key is exactly the v3 key plus the _corrupt suffix.
        assertEquals(
            "${AssistantSettings.KEY_MEMORY_V3}_corrupt",
            MemoryStore.KEY_MEMORY_V3_CORRUPT,
        )
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
    }
}
