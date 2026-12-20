package com.bydmate.app.assistant.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * C2 orphan-string guard: the old overlay strings deleted in C2 must never come back
 * unreferenced. Every string declared in RU `values/strings.xml` or EN `values-en/strings.xml`
 * whose name starts with one of the deleted overlay prefixes must be referenced somewhere in
 * production or debug code/resources as a whole identifier (Kotlin `R.string.<name>`,
 * `@string/<name>` in layouts). Matching is identifier-boundary based, never bare substring:
 * live `assistant_card_*` names contain several deleted keys (e.g. `assistant_card_close`
 * contains `card_close`) and must not mask them. Every locale `strings.xml` under the res
 * values directories is excluded from the reference corpus so a stray declaration in
 * another locale cannot mask.
 *
 * The pinned exception `settings_voice_volume_hint` (kept in both locales for
 * `AssistantAudioStringsTest`, carrying `tools:ignore="UnusedResources"` in RU) is not in a
 * deleted prefix, so the prefix rule never flags it; its presence is asserted explicitly here
 * so deleting it by mistake also fails.
 */
class DeletedOverlayStringsGuardTest {

    private val resRoot: File by lazy {
        listOf(
            File("app/src/main/res"),
            File("src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private val mainRoot: File by lazy {
        listOf(
            File("app/src/main"),
            File("src/main"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app main root from user.dir=${System.getProperty("user.dir")}")
    }

    private val debugRoot: File? by lazy {
        listOf(
            File("app/src/debug"),
            File("src/debug"),
        ).firstOrNull { it.isDirectory }
    }

    /** Deleted old overlay prefixes from the C2 inventory (75 strings, RU + EN). */
    private val deletedPrefixes = listOf(
        "card_",
        "voice_choice_",
        "contact_call_choice",
        "place_choice_",
        "poi_choice_",
        "nav_feedback_",
        "call_feedback_",
    )

    private fun parseStringsXml(file: File): Map<String, Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, Element>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) map[name] = el
        }
        return map
    }

    private fun localeStrings(dirName: String): Map<String, Element> {
        val file = File(resRoot, "$dirName/strings.xml")
        assertTrue("Missing $dirName/strings.xml", file.isFile)
        return parseStringsXml(file)
    }

    private fun inDeletedPrefix(name: String): Boolean = deletedPrefixes.any { name.startsWith(it) }

    /**
     * True when [name] occurs in [corpus] as a whole identifier, not as a substring of a
     * longer name (e.g. `card_close` inside `assistant_card_close` must not count).
     */
    private fun referenced(name: String, corpus: String): Boolean =
        Regex("(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])").containsMatchIn(corpus)

    /** Names in [declared] that sit in a deleted prefix and are never referenced in [corpus]. */
    private fun unreferencedDeletedNames(declared: Collection<String>, corpus: String): List<String> =
        declared.filter { inDeletedPrefix(it) && !referenced(it, corpus) }.sorted()

    private fun isLocaleStringsXml(file: File): Boolean {
        val path = file.canonicalPath.replace(92.toChar(), '/')
        return Regex("""/res/values[^/]*/strings\.xml$""").containsMatchIn(path)
    }

    /** Concatenated production + debug sources, excluding every locale strings file. */
    private fun referenceCorpus(): String {
        val roots = listOfNotNull(mainRoot, debugRoot)
        val builder = StringBuilder()
        for (root in roots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension in REFERENCE_EXTENSIONS }
                .filter { !isLocaleStringsXml(it) }
                .forEach { builder.append(it.readText(Charsets.UTF_8)).append('\n') }
        }
        return builder.toString()
    }

    @Test
    fun `no unreferenced strings remain in the deleted overlay prefixes`() {
        val ru = localeStrings("values")
        val en = localeStrings("values-en")
        // Both locales really parsed (not an empty or wrong file): thousands of keys, and the
        // strings this guard and neighbouring guards rely on are present in each locale.
        assertTrue("RU strings look vacuous: ${ru.size}", ru.size >= 2_500)
        assertTrue("EN strings look vacuous: ${en.size}", en.size >= 2_500)
        for (pinned in listOf("settings_voice_volume_hint", "assistant_connection_custom_default", "settings_assistant_memory_full")) {
            assertTrue("values: missing pinned $pinned", !ru[pinned]?.textContent.isNullOrBlank())
            assertTrue("values-en: missing pinned $pinned", !en[pinned]?.textContent.isNullOrBlank())
        }

        val corpus = referenceCorpus()
        assertTrue("reference corpus looks vacuous", corpus.length > 100_000)
        // A known live reference proves the corpus really contains code references.
        assertTrue("corpus misses a known live string reference", corpus.contains("assistant_connection_custom_default"))
        // Boundary non-vacuity on the real corpus: the live reference
        // `R.string.assistant_card_close` must not mask the deleted key `card_close`.
        assertEquals(
            listOf("card_close"),
            unreferencedDeletedNames(listOf("card_close"), corpus),
        )

        val orphans = mutableListOf<String>()
        for ((locale, strings) in listOf("values" to ru, "values-en" to en)) {
            unreferencedDeletedNames(strings.keys, corpus).forEach { orphans += "$locale: $it" }
        }
        assertEquals("Unreferenced strings in deleted overlay prefixes:\n${orphans.joinToString("\n")}", emptyList<String>(), orphans)
    }

    @Test
    fun `prefix detector flags a synthetic orphan and spares a synthetic reference`() {
        // Non-vacuity: the exact detector used above must flag an invented orphan in a deleted
        // prefix, spare the same name once referenced, and spare names outside the prefixes
        // (including the pinned exception and the kept assistant_card_* family).
        val declared = listOf(
            "card_synthetic_orphan",
            "nav_feedback_synthetic_orphan",
            "settings_voice_volume_hint",
            "assistant_card_kept",
            "settings_assistant_memory_full",
        )
        val unreferenced = unreferencedDeletedNames(declared, corpus = "no references here")
        assertEquals(listOf("card_synthetic_orphan", "nav_feedback_synthetic_orphan"), unreferenced)

        val referenced = unreferencedDeletedNames(
            declared,
            corpus = "R.string.card_synthetic_orphan and @string/nav_feedback_synthetic_orphan",
        )
        assertEquals(emptyList<String>(), referenced)

        // Substring-collision regression: a live longer name containing the deleted key as a
        // substring must not count as a reference to the deleted key itself.
        assertEquals(
            listOf("card_close"),
            unreferencedDeletedNames(listOf("card_close"), corpus = "R.string.assistant_card_close"),
        )
        assertEquals(
            emptyList<String>(),
            unreferencedDeletedNames(listOf("card_close"), corpus = "R.string.card_close"),
        )

        // Exercise the production parser (not a regex) on a synthetic strings file.
        val syntheticXml = """
            <resources>
              <string name="card_synthetic_orphan">x</string>
              <string name="settings_voice_volume_hint">y</string>
            </resources>
        """.trimIndent()
        val tempFile = File.createTempFile("deleted-overlay-guard", ".xml")
        try {
            tempFile.writeText(syntheticXml, Charsets.UTF_8)
            val parsed = parseStringsXml(tempFile).keys.toList()
            assertEquals(listOf("card_synthetic_orphan", "settings_voice_volume_hint"), parsed)
            assertEquals(
                listOf("card_synthetic_orphan"),
                unreferencedDeletedNames(parsed, corpus = ""),
            )
        } finally {
            tempFile.delete()
        }
    }

    private companion object {
        val REFERENCE_EXTENSIONS = setOf("kt", "java", "xml")
    }
}
