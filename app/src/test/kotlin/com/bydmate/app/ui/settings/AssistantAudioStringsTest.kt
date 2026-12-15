package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * U5 string-resource tests for the assistant-audio settings: the 14 new keys must
 * exist with non-blank values in both `values/strings.xml` (RU) and
 * `values-en/strings.xml` (EN), each carrying `tools:ignore="MissingTranslation"`,
 * and the pre-existing `settings_voice_volume_hint` must still be present.
 *
 * Follows the [com.bydmate.app.CarAuditBatch2UiTest] precedent of parsing the
 * module `res/` tree with [DocumentBuilderFactory] instead of scraping source.
 */
class AssistantAudioStringsTest {

    private val resRoot: File by lazy {
        listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val audioKeys = listOf(
        "settings_assistant_volume_label",
        "settings_assistant_volume_hint",
        "settings_assistant_output_channel_label",
        "settings_assistant_route_auto",
        "settings_assistant_route_voice",
        "settings_assistant_route_navigation",
        "settings_assistant_route_notifications",
        "settings_assistant_media_title",
        "settings_assistant_media_listen_label",
        "settings_assistant_media_speak_label",
        "settings_assistant_media_duck",
        "settings_assistant_media_mute",
        "settings_assistant_media_pause",
        "settings_assistant_audio_hint",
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
    fun `assistant audio keys exist with translated non-blank values in RU and EN`() {
        val ru = localeStrings("values")
        val en = localeStrings("values-en")
        val missing = mutableListOf<String>()
        for (key in audioKeys) {
            val ruValue = ru[key]?.textContent
            val enValue = en[key]?.textContent
            if (ruValue.isNullOrBlank()) {
                missing += "values: missing $key"
            }
            if (enValue.isNullOrBlank()) {
                missing += "values-en: missing $key"
            }
            if (!ruValue.isNullOrBlank() && !enValue.isNullOrBlank() && ruValue == enValue) {
                missing += "values-en: $key is a RU copy, not a translation"
            }
        }

        assertEquals(
            "Assistant audio string gaps:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `assistant audio keys carry tools ignore MissingTranslation in RU and EN`() {
        val missing = mutableListOf<String>()
        for (dirName in listOf("values", "values-en")) {
            val strings = localeStrings(dirName)
            for (key in audioKeys) {
                val ignores = strings[key]?.getAttribute("tools:ignore") ?: ""
                if (!ignores.split("\\s+".toRegex()).contains("MissingTranslation")) {
                    missing += "$dirName: $key lacks tools:ignore=\"MissingTranslation\" (got '$ignores')"
                }
            }
        }

        assertEquals(
            "Assistant audio tools:ignore gaps:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `legacy voice volume hint still present in RU and EN`() {
        for (dirName in listOf("values", "values-en")) {
            val strings = localeStrings(dirName)
            assertTrue(
                "$dirName: settings_voice_volume_hint must still be present",
                !strings["settings_voice_volume_hint"]?.textContent.isNullOrBlank(),
            )
        }
        val ruIgnores = localeStrings("values")["settings_voice_volume_hint"]
            ?.getAttribute("tools:ignore") ?: ""
        assertTrue(
            "values: settings_voice_volume_hint must keep tools:ignore=\"UnusedResources\" " +
                "so the frozen lint baseline stays clean (got '$ruIgnores')",
            ruIgnores.split("\\s+".toRegex()).contains("UnusedResources"),
        )
    }
}

/*
 * Logic Verified: 14 U5 assistant-audio string keys present and non-blank in RU
 * and EN with tools:ignore="MissingTranslation"; legacy settings_voice_volume_hint
 * still present in both locales.
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none.
 * Review Status: self-review only; no subagent review pass.
 */
