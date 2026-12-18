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
 * U1 contract of the retired `place_details_enabled` toggle: the key stays readable for
 * backups, but nothing reads it as a gate any more. [SettingsRepository.migrateLegacyPlaceDetailsToggle]
 * runs one time on the place/POI read paths: a stored "false" (trim/case-insensitive) is
 * rewritten to "true" and moves the backend intent to `poi_source=brave` only when no explicit
 * known backend was chosen. Only a `brave_api_key` write invalidates the frozen schema;
 * writing `poi_source` or the legacy key must not. Tier T1.
 */
class PlaceDetailsEnabledSettingTest {

    private val dao = FakeSettingsDao()
    private val repo = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))

    private fun legacy(): String? = dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED]
    private fun poiSource(): String? = dao.map[SettingsRepository.KEY_POI_SOURCE]

    @Test fun `stored false with blank poi_source migrates to true and brave`() = runTest {
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "false"
        repo.migrateLegacyPlaceDetailsToggle()
        assertEquals("true", legacy())
        assertEquals("brave", poiSource())
    }

    @Test fun `stored false with auto poi_source migrates to brave`() = runTest {
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = " FALSE "
        dao.map[SettingsRepository.KEY_POI_SOURCE] = "auto"
        repo.migrateLegacyPlaceDetailsToggle()
        assertEquals("true", legacy())
        assertEquals("brave", poiSource())
    }

    @Test fun `stored false with unknown poi_source migrates to brave`() = runTest {
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "False"
        dao.map[SettingsRepository.KEY_POI_SOURCE] = "garbage"
        repo.migrateLegacyPlaceDetailsToggle()
        assertEquals("true", legacy())
        assertEquals("brave", poiSource())
    }

    @Test fun `stored false preserves an explicit known poi_source`() = runTest {
        for (source in listOf("google", "osm", "brave", " GOOGLE ", "Osm")) {
            dao.map.clear()
            dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "false"
            dao.map[SettingsRepository.KEY_POI_SOURCE] = source
            repo.migrateLegacyPlaceDetailsToggle()
            assertEquals("true", legacy())
            assertEquals("explicit backend '$source' must be preserved verbatim", source, poiSource())
        }
    }

    @Test fun `migration runs once and a second call is a no-op`() = runTest {
        dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = "false"
        repo.migrateLegacyPlaceDetailsToggle()
        // Even if the backend is changed afterwards, the marked-true legacy key stops migration.
        dao.map[SettingsRepository.KEY_POI_SOURCE] = "osm"
        repo.migrateLegacyPlaceDetailsToggle()
        assertEquals("true", legacy())
        assertEquals("osm", poiSource())
    }

    @Test fun `stored true blank or absent is a complete no-op`() = runTest {
        for (value in listOf("true", "TRUE", "", "garbage")) {
            dao.map.clear()
            dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED] = value
            repo.migrateLegacyPlaceDetailsToggle()
            assertEquals("value '$value' must not be rewritten", value, legacy())
            assertEquals(null, poiSource())
        }
        dao.map.clear()
        repo.migrateLegacyPlaceDetailsToggle()
        assertTrue("absent legacy key must stay absent", dao.map.isEmpty())
    }

    @Test fun `only brave_api_key writes invalidate the frozen schema`() = runTest {
        var fires = 0
        repo.addBraveKeyChangeListener { fires++ }

        repo.setString(SettingsRepository.KEY_AGENT_ENABLED, "true")
        repo.setString(SettingsRepository.KEY_POI_SOURCE, "brave")
        repo.setString(SettingsRepository.KEY_PLACE_DETAILS_ENABLED, "false")
        assertEquals("poi_source/legacy writes must not fire", 0, fires)

        repo.setString(SettingsRepository.KEY_BRAVE_API_KEY, "brave-key")
        assertEquals("brave key write must fire once", 1, fires)

        repo.setStrings(
            mapOf(
                SettingsRepository.KEY_BRAVE_API_KEY to "brave-key-2",
                SettingsRepository.KEY_POI_SOURCE to "osm",
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "true",
            ),
        )
        assertEquals("batch containing the brave key fires exactly once", 2, fires)

        repo.setStrings(
            mapOf(
                SettingsRepository.KEY_POI_SOURCE to "google",
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "false",
            ),
        )
        assertEquals("batch without the brave key must not fire", 2, fires)
        // The legacy key and poi_source remain stored/readable for backups.
        assertEquals("false", dao.map[SettingsRepository.KEY_PLACE_DETAILS_ENABLED])
        assertEquals("google", dao.map[SettingsRepository.KEY_POI_SOURCE])
    }

    @Suppress("TooGenericExceptionThrown") // the throwing listener is the point: isolation is under test
    @Test fun `a throwing listener does not block the write or other listeners`() = runTest {
        var fires = 0
        repo.addBraveKeyChangeListener { throw RuntimeException("listener boom") }
        repo.addBraveKeyChangeListener { fires++ }

        repo.setString(SettingsRepository.KEY_BRAVE_API_KEY, "brave-key")

        assertEquals(1, fires)
        assertEquals("brave-key", dao.map[SettingsRepository.KEY_BRAVE_API_KEY])
    }

    @Test fun `setStrings writes legacy and poi_source together in one transaction`() = runTest {
        repo.setStrings(
            mapOf(
                SettingsRepository.KEY_PLACE_DETAILS_ENABLED to "false",
                SettingsRepository.KEY_POI_SOURCE to "brave",
            ),
        )
        assertEquals("false", legacy())
        assertEquals("brave", poiSource())
        // And the migration then preserves the explicit brave backend.
        repo.migrateLegacyPlaceDetailsToggle()
        assertEquals("true", legacy())
        assertEquals("brave", poiSource())
    }

    @Test fun `place_details key belongs to the default SETTINGS backup part only`() {
        val key = SettingsRepository.KEY_PLACE_DETAILS_ENABLED
        assertEquals("place_details_enabled", key)
        assertFalse("must not be a secrets-only KEYS entry", key in BackupParts.KEYS_SETTINGS_KEYS)
        assertFalse("must not be tied to tables", key in BackupParts.TABLES_SETTINGS_KEYS)
        assertFalse("must not be runtime-only", key in BackupParts.RUNTIME_SETTINGS_KEYS)
        val settingsExcluded = BackupParts.settingsKeyFilter(BackupPart.SETTINGS).second
        assertFalse("SETTINGS part must include the legacy key", key in settingsExcluded)
        assertTrue(BackupPart.SETTINGS in BackupPart.DEFAULT)
        assertFalse(BackupPart.KEYS in BackupPart.DEFAULT)
    }
}
