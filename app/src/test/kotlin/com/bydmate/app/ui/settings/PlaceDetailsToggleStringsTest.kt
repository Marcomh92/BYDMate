package com.bydmate.app.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * U1 negative guard: the place_details toggle was retired — its string keys must stay
 * absent from both locales (a re-added RU-only key would silently resurrect a dead row)
 * and the settings screen must carry no reference to the toggle state or title. The
 * migration contract for the legacy stored key lives in `PlaceDetailsEnabledSettingTest`.
 */
class PlaceDetailsToggleStringsTest {

    private val root: File by lazy {
        listOf(
            File("app/src/main"),
            File("src/main"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app main root from user.dir=${System.getProperty("user.dir")}")
    }

    private val retiredKeys = listOf(
        "settings_place_details_toggle_title",
        "settings_place_details_toggle_hint",
    )

    @Test
    fun `retired toggle string keys stay absent in RU and EN`() {
        for (dirName in listOf("values", "values-en")) {
            val file = File(root, "res/$dirName/strings.xml")
            assertTrue("Missing $dirName/strings.xml", file.isFile)
            val text = file.readText()
            for (key in retiredKeys) {
                assertFalse("$dirName must not resurrect retired key $key", text.contains("name=\"$key\""))
            }
        }
    }

    @Test
    fun `settings screen carries no place details toggle reference`() {
        val source = File(root, "kotlin/com/bydmate/app/ui/settings/SettingsAssistant.kt")
        assertTrue("Missing SettingsAssistant.kt", source.isFile)
        val text = source.readText()
        assertFalse("toggle title reference must stay removed", text.contains("settings_place_details_toggle"))
        assertFalse("toggle state must stay removed", text.contains("placeDetailsEnabled"))
    }
}
