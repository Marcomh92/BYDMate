package com.bydmate.app.data.repository

import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.data.backup.BackupParts
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U5 contract of the `place_details_enabled` setting: persisted default true (absent key — an
 * old backup without it — reads enabled), only an explicit "false" (trimmed, case-insensitive)
 * disables, a write through the repository notifies the frozen-schema listeners exactly like a
 * Brave key write, and the key travels in the default SETTINGS backup part (never KEYS/TABLES/
 * RUNTIME), so a round-trip preserves it and an old backup defaults to true. Tier T1/T2.
 */
class PlaceDetailsEnabledSettingTest {

    private val dao = FakeSettingsDao()
    private val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))

    @Test fun `absent place_details_enabled defaults to true`() = runTest {
        assertTrue(repo.isPlaceDetailsEnabled())
    }

    @Test fun `only an explicit false disables place_details`() = runTest {
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "false"
        assertFalse(repo.isPlaceDetailsEnabled())
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = " FALSE "
        assertFalse("trimmed case-insensitive false must disable", repo.isPlaceDetailsEnabled())
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "False"
        assertFalse(repo.isPlaceDetailsEnabled())
    }

    @Test fun `any other stored value reads as enabled`() = runTest {
        // One angle per value would be redundant: they all take the same "not false" branch;
        // the loop still pins the boundary values a future parser might special-case.
        for (value in listOf("true", "TRUE", "", "0", "no", "garbage")) {
            dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = value
            assertTrue("value '$value' must read enabled", repo.isPlaceDetailsEnabled())
        }
    }

    @Test fun `setString persists the toggle value verbatim`() = runTest {
        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")
        assertEquals("false", dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED])
        assertFalse(repo.isPlaceDetailsEnabled())

        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "true")
        assertEquals("true", dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED])
        assertTrue(repo.isPlaceDetailsEnabled())
    }

    @Test fun `place_details write fires frozen-schema listeners once per write`() = runTest {
        var fires = 0
        repo.addBraveKeyChangeListener { fires++ }

        repo.setString(SettingsRepository.KEY_AGENT_ENABLED, "true")
        assertEquals("unrelated write must not fire", 0, fires)

        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")
        assertEquals("toggle write must fire", 1, fires)

        // A batch carrying both schema-affecting keys fires once, not twice.
        repo.setStrings(
            mapOf(
                SettingsRepository.KEY_BRAVE_API_KEY to "brave-key",
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "true",
            ),
        )
        assertEquals("batch with both keys fires once", 2, fires)

        repo.setStrings(mapOf(SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "false"))
        assertEquals(3, fires)
        assertFalse(repo.isPlaceDetailsEnabled())
    }

    @Suppress("TooGenericExceptionThrown") // the throwing listener is the point: isolation is under test
    @Test fun `a throwing listener does not block the toggle write or other listeners`() = runTest {
        var fires = 0
        repo.addBraveKeyChangeListener { throw RuntimeException("listener boom") }
        repo.addBraveKeyChangeListener { fires++ }

        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")

        assertEquals(1, fires)
        assertFalse(repo.isPlaceDetailsEnabled())
    }

    @Test fun `place_details key belongs to the default SETTINGS backup part only`() {
        val key = SettingsRepository.KEY_PLACE_DETAILS_ENABLED
        assertEquals("place_details_enabled", key)
        assertFalse("must not be a secrets-only KEYS entry", key in BackupParts.KEYS_SETTINGS_KEYS)
        assertFalse("must not be tied to tables", key in BackupParts.TABLES_SETTINGS_KEYS)
        assertFalse("must not be runtime-only", key in BackupParts.RUNTIME_SETTINGS_KEYS)
        // The SETTINGS filter is NOT-IN over the other lists, so absence from all three puts
        // the key in SETTINGS — which the default backup (TABLES+SETTINGS) includes.
        val settingsExcluded = BackupParts.settingsKeyFilter(BackupPart.SETTINGS).second
        assertFalse("SETTINGS part must include the toggle key", key in settingsExcluded)
        assertTrue(BackupPart.SETTINGS in BackupPart.DEFAULT)
        assertFalse(BackupPart.KEYS in BackupPart.DEFAULT)
    }
}
