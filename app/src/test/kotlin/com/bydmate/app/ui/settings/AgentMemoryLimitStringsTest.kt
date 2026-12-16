package com.bydmate.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * U1 string-resource tests for the driver-memory fact limit: the six
 * `settings_agent_memory_limit_*` keys must exist with non-blank values in both
 * `values/strings.xml` (RU) and `values-en/strings.xml` (EN), each carrying
 * `tools:ignore="MissingTranslation"`, with identical placeholder sets across
 * locales and order-sensitive rendering of the count arguments.
 *
 * Follows the [AssistantAudioStringsTest] precedent of parsing the module `res/`
 * tree with [DocumentBuilderFactory] instead of scraping source, plus the
 * placeholder-parity check from CardOverlayFlagsTest. Rendering is verified off
 * the raw XML templates (not a runtime locale context) so the test cannot pass
 * through resource fallback: deleting an EN key fails here even though the app
 * would silently fall back to RU at runtime.
 */
class AgentMemoryLimitStringsTest {

    private val resRoot: File by lazy {
        listOf(
            File("app/src/main/res"),
            File("src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val limitKeys = listOf(
        "settings_agent_memory_limit_title",
        "settings_agent_memory_limit_hint",
        "settings_agent_memory_limit_field_label",
        "settings_agent_memory_limit_range",
        "settings_agent_memory_limit_error_range",
        "settings_agent_memory_limit_error_too_low",
    )

    /** Keys whose templates take the (min, max) / (limit, count) arguments. */
    private val formattedKeys = setOf(
        "settings_agent_memory_limit_range",
        "settings_agent_memory_limit_error_range",
        "settings_agent_memory_limit_error_too_low",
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

    private fun placeholders(text: String): List<String> =
        """%(\d+\$)?[ds]""".toRegex().findAll(text).map { it.value }.toList()

    /** Placeholder and order checks for one key; returns the failure lines (empty = pass). */
    private fun checkPlaceholders(
        key: String,
        ruText: String,
        enText: String,
        first: Int,
        second: Int,
    ): List<String> {
        val ruHolders = placeholders(ruText).sorted()
        val enHolders = placeholders(enText).sorted()
        if (ruHolders != enHolders) {
            return listOf("$key placeholders differ: RU $ruHolders vs EN $enHolders")
        }
        if (key !in formattedKeys) {
            return if (ruHolders.isNotEmpty()) {
                listOf("$key takes no arguments but declares placeholders $ruHolders")
            } else {
                emptyList()
            }
        }
        return listOf("values" to ruText, "values-en" to enText).mapNotNull { (dirName, template) ->
            val rendered = String.format(Locale.ROOT, template, first, second)
            val firstIdx = rendered.indexOf(first.toString())
            val secondIdx = rendered.indexOf(second.toString())
            if (firstIdx < 0 || secondIdx < 0 || firstIdx > secondIdx) {
                "$dirName: $key renders counts out of order, was: $rendered"
            } else {
                null
            }
        }
    }

    @Test
    fun `fact limit keys exist with translated non-blank values in RU and EN`() {
        val ru = localeStrings("values")
        val en = localeStrings("values-en")
        val gaps = mutableListOf<String>()
        for (key in limitKeys) {
            val ruValue = ru[key]?.textContent
            val enValue = en[key]?.textContent
            if (ruValue.isNullOrBlank()) {
                gaps += "values: missing $key"
            }
            if (enValue.isNullOrBlank()) {
                gaps += "values-en: missing $key"
            }
            if (!ruValue.isNullOrBlank() && !enValue.isNullOrBlank() && ruValue == enValue) {
                gaps += "values-en: $key is a RU copy, not a translation"
            }
        }

        assertEquals(
            "Fact limit string gaps:\n${gaps.joinToString("\n")}",
            emptyList<String>(),
            gaps,
        )
    }

    @Test
    fun `fact limit keys carry tools ignore MissingTranslation in RU and EN`() {
        val gaps = mutableListOf<String>()
        for (dirName in listOf("values", "values-en")) {
            val strings = localeStrings(dirName)
            for (key in limitKeys) {
                val ignores = strings[key]?.getAttribute("tools:ignore") ?: ""
                if (!ignores.split("\\s+".toRegex()).contains("MissingTranslation")) {
                    gaps += "$dirName: $key lacks tools:ignore=\"MissingTranslation\" (got '$ignores')"
                }
            }
        }

        assertEquals(
            "Fact limit tools:ignore gaps:\n${gaps.joinToString("\n")}",
            emptyList<String>(),
            gaps,
        )
    }

    @Test
    fun `fact limit placeholders match across locales and render counts in order`() {
        val ru = localeStrings("values")
        val en = localeStrings("values-en")
        // Distinguishing sentinels: a %1$/%2$ swap renders "9" before "7" and fails the order check.
        val first = 7
        val second = 9
        val failures = mutableListOf<String>()
        for (key in limitKeys) {
            failures += checkPlaceholders(
                key,
                ruText = ru[key]?.textContent.orEmpty(),
                enText = en[key]?.textContent.orEmpty(),
                first = first,
                second = second,
            )
        }

        assertEquals(
            "Fact limit placeholder gaps:\n${failures.joinToString("\n")}",
            emptyList<String>(),
            failures,
        )
    }
}
