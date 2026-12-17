package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * U5 string-resource test for the place_details toggle: both keys must exist with non-blank,
 * genuinely translated values in RU (`values/`) and EN (`values-en/`), each carrying
 * `tools:ignore="MissingTranslation"` so the frozen lint baseline stays clean, and neither
 * template may declare format placeholders (the row binds no arguments). Parses the module
 * `res/` tree like [AgentMemoryLimitStringsTest] so a deleted EN key fails here instead of
 * silently falling back to RU at runtime.
 */
class PlaceDetailsToggleStringsTest {

    private val resRoot: File by lazy {
        listOf(
            File("app/src/main/res"),
            File("src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val toggleKeys = listOf(
        "settings_place_details_toggle_title",
        "settings_place_details_toggle_hint",
    )

    private fun parseStringsXml(file: File): Map<String, Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, Element>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = el
            }
        }
        return map
    }

    private fun localeStrings(dirName: String): Map<String, Element> {
        val file = File(resRoot, "$dirName/strings.xml")
        assertTrue("Missing $dirName/strings.xml", file.isFile)
        return parseStringsXml(file)
    }

    @Test
    fun `toggle keys exist translated in RU and EN with MissingTranslation ignore`() {
        val ru = localeStrings("values")
        val en = localeStrings("values-en")
        val gaps = mutableListOf<String>()
        for (key in toggleKeys) {
            for ((dirName, strings) in listOf("values" to ru, "values-en" to en)) {
                val value = strings[key]?.textContent
                if (value.isNullOrBlank()) {
                    gaps += "$dirName: missing $key"
                }
                val ignores = strings[key]?.getAttribute("tools:ignore") ?: ""
                if (!ignores.split("\\s+".toRegex()).contains("MissingTranslation")) {
                    gaps += "$dirName: $key lacks tools:ignore=\"MissingTranslation\" (got '$ignores')"
                }
                if (!value.isNullOrBlank() && Regex("""%\d+\$[ds]|%[ds]""").containsMatchIn(value)) {
                    gaps += "$dirName: $key declares a placeholder but the row binds no arguments"
                }
            }
            val ruValue = ru[key]?.textContent
            val enValue = en[key]?.textContent
            if (!ruValue.isNullOrBlank() && ruValue == enValue) {
                gaps += "$key is a RU copy in values-en, not a translation"
            }
        }
        // The EN hint must keep the gating facts the RU hint carries (Brave key shown only,
        // place details always work without one) — a translation that drops them misleads.
        // The hint describes the feature in user words; it must not expose the internal
        // place_details tool id to the driver.
        val enHint = en[toggleKeys[1]]?.textContent.orEmpty()
        assertTrue("EN hint must mention the Brave key gate", enHint.contains("Brave"))
        assertTrue("EN hint must say the switch is hidden without a key", enHint.contains("hidden"))
        assertTrue("EN hint must state the no-key behaviour", enHint.contains("Without a Brave key"))
        assertTrue("EN hint must say details always work without a key", enHint.contains("always work"))
        assertTrue("EN hint must describe the gated feature", enHint.contains("specific place"))
        assertTrue("EN hint must not expose the internal tool id", !enHint.contains("place_details"))

        val ruHint = ru[toggleKeys[1]]?.textContent.orEmpty()
        assertTrue("RU hint must describe the gated feature", ruHint.contains("конкретном месте"))
        assertTrue("RU hint must not expose the internal tool id", !ruHint.contains("place_details"))

        assertEquals(
            "Place details toggle string gaps:\n${gaps.joinToString("\n")}",
            emptyList<String>(),
            gaps,
        )
    }

    // Without a Brave key the toggle row must stay hidden (place details always work then, so
    // the switch would be a dead control). The row is pure Compose, so pin the guard at the
    // source: the `isNotBlank` check must directly wrap the toggle title reference.
    @Test
    fun `toggle row stays hidden without a Brave key`() {
        val source = listOf(
            File("app/src/main/kotlin/com/bydmate/app/ui/settings/SettingsAssistant.kt"),
            File("src/main/kotlin/com/bydmate/app/ui/settings/SettingsAssistant.kt"),
        ).firstOrNull { it.isFile }?.readText()
            ?: error("Could not locate SettingsAssistant.kt from user.dir=${System.getProperty("user.dir")}")

        val guardIndex = source.indexOf("if (state.braveApiKey.isNotBlank())")
        val titleIndex = source.indexOf("settings_place_details_toggle_title")

        assertTrue("Brave-key guard must exist", guardIndex >= 0)
        assertTrue("toggle title must be found", titleIndex >= 0)
        assertTrue(
            "the Brave-key guard must directly wrap the toggle row",
            guardIndex < titleIndex,
        )
        // Structural pin instead of a char-distance window: the if-block opened by the guard
        // must reach the toggle title before any closing brace — i.e. the title sits inside
        // the guarded block, not merely somewhere below an unrelated guard.
        val guardBlock = Regex(
            """\{\s*SettingToggleRow[\s\S]*?settings_place_details_toggle_title""",
        ).find(source, guardIndex)
        assertNotNull("the guarded block must contain the toggle row before the title", guardBlock)
        val blockText = guardBlock!!.value
        assertTrue(
            "no brace may close the guard block before the toggle title",
            blockText.indexOf('}') < 0,
        )
    }
}
