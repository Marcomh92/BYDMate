package com.bydmate.app.ui.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * P7-U3 string-resource tests for the debug screens and voice journal: the 12 new keys must
 * exist with non-blank values in both `values/strings.xml` (RU) and `values-en/strings.xml`
 * (EN), each carrying `tools:ignore="MissingTranslation"`, with no duplicate XML keys, and
 * `agent_chat_error` must keep its `%1$s` placeholder in both locales (the screen formats the
 * raw diagnostic failure key into it). The agent-chat screen title reuses the pre-existing
 * `agent_chat_open` key (no separate `agent_chat_title` duplicate), asserted below together
 * with the lightweight source wiring that pins each resource id at its call site.
 *
 * Follows the AssistantAudioStringsTest / AssistantP5SettingsTest precedent of parsing the
 * module `res/` tree with [DocumentBuilderFactory] instead of scraping source.
 */
class DebugStringsResourcesTest {

    private val resRoot: File by lazy {
        listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    // The 12 keys P7-U3 added. The screen title deliberately reuses the pre-existing
    // agent_chat_open key (asserted in its own test below) instead of a new agent_chat_title.
    private val p7U3Keys = listOf(
        "agent_chat_hint",
        "agent_chat_send",
        "agent_chat_cancelled",
        "agent_chat_no_reply",
        "agent_chat_disabled",
        "agent_chat_error",
        "voice_journal_title",
        "voice_journal_clear",
        "voice_journal_reason_no_speech",
        "voice_journal_reason_echo",
        "voice_local_command_music",
        "voice_local_command_open_navigator",
    )

    private fun localeFile(dirName: String): File {
        val file = File(resRoot, "$dirName/strings.xml")
        assertTrue("Missing $dirName/strings.xml", file.isFile)
        return file
    }

    /** All `<string>` elements keyed by name, plus the raw name list (duplicates kept). */
    private fun parseStringsXml(file: File): Pair<Map<String, Element>, List<String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, Element>(nodes.length)
        val names = mutableListOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                names += name
                map[name] = el
            }
        }
        return map to names
    }

    @Test
    fun `p7-u3 keys exist with translated non-blank values in RU and EN`() {
        val (ru, _) = parseStringsXml(localeFile("values"))
        val (en, _) = parseStringsXml(localeFile("values-en"))
        val missing = mutableListOf<String>()
        for (key in p7U3Keys) {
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
            "P7-U3 string gaps:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `p7-u3 keys carry tools ignore MissingTranslation in RU and EN`() {
        val missing = mutableListOf<String>()
        for (dirName in listOf("values", "values-en")) {
            val (strings, _) = parseStringsXml(localeFile(dirName))
            for (key in p7U3Keys) {
                val ignores = strings[key]?.getAttribute("tools:ignore") ?: ""
                if (!ignores.split("[,\\s]+".toRegex()).contains("MissingTranslation")) {
                    missing += "$dirName: $key lacks tools:ignore=\"MissingTranslation\" (got '$ignores')"
                }
            }
        }

        assertEquals(
            "P7-U3 tools:ignore gaps:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `RU and EN string files carry no duplicate resource names`() {
        for (dirName in listOf("values", "values-en")) {
            // The DOM parse itself throws on malformed XML.
            val (_, names) = parseStringsXml(localeFile(dirName))
            assertTrue("$dirName must contain strings", names.isNotEmpty())
            assertEquals("duplicate string names in $dirName", names.size, names.toSet().size)
        }
    }

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun readSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Missing source file ${file.path}", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `agent_chat_open stays valid in RU and EN and agent_chat_title is gone`() {
        for (dirName in listOf("values", "values-en")) {
            val (strings, _) = parseStringsXml(localeFile(dirName))
            assertTrue(
                "$dirName: agent_chat_open must stay present and non-blank",
                !strings["agent_chat_open"]?.textContent.isNullOrBlank(),
            )
            assertFalse(
                "$dirName: agent_chat_title must not return as a duplicate of agent_chat_open",
                strings.containsKey("agent_chat_title"),
            )
        }
        val ru = parseStringsXml(localeFile("values")).first["agent_chat_open"]?.textContent
        val en = parseStringsXml(localeFile("values-en")).first["agent_chat_open"]?.textContent
        assertTrue("agent_chat_open must be translated, not a RU copy in values-en", ru != en)
    }

    @Test
    fun `voice controller resolves journal reasons and display names from string resources`() {
        // Static wiring pin (no runtime harness reaches all four sites): a swapped or restored
        // hardcoded literal at any site fails here even where no behavior test exercises it.
        val source = readSource("voice/VoiceController.kt")
        for (fragment in listOf(
            "appStrings.get(R.string.voice_journal_reason_no_speech)",
            "appStrings.get(R.string.voice_journal_reason_echo)",
            "appStrings.get(R.string.voice_local_command_music)",
            "appStrings.get(R.string.voice_local_command_open_navigator)",
        )) {
            assertTrue("VoiceController must wire $fragment", source.contains(fragment))
        }
    }

    @Test
    fun `debug screens wire titles and chat notices to string resources`() {
        // Static wiring pin for the Notice -> resource mapping (the repo has no Compose UI
        // test harness): swapping two notice resources or the error formatting fails here.
        val agentChat = readSource("ui/debug/AgentChatScreen.kt")
        for (fragment in listOf(
            "stringResource(R.string.agent_chat_open)",
            "stringResource(R.string.agent_chat_hint)",
            "stringResource(R.string.agent_chat_send)",
            "Notice.CANCELLED -> stringResource(R.string.agent_chat_cancelled)",
            "Notice.NO_REPLY -> stringResource(R.string.agent_chat_no_reply)",
            "Notice.DISABLED -> stringResource(R.string.agent_chat_disabled)",
            "Notice.ERROR -> stringResource(R.string.agent_chat_error, line.text)",
        )) {
            assertTrue("AgentChatScreen must wire $fragment", agentChat.contains(fragment))
        }
        assertFalse(
            "AgentChatScreen must reuse agent_chat_open, not agent_chat_title",
            agentChat.contains("R.string.agent_chat_title"),
        )

        val voiceJournal = readSource("ui/debug/VoiceJournalScreen.kt")
        for (fragment in listOf(
            "stringResource(R.string.voice_journal_title)",
            "stringResource(R.string.voice_journal_clear)",
        )) {
            assertTrue("VoiceJournalScreen must wire $fragment", voiceJournal.contains(fragment))
        }
    }

    @Test
    fun `agent_chat_error keeps the failure-key placeholder in RU and EN`() {
        for (dirName in listOf("values", "values-en")) {
            val (strings, _) = parseStringsXml(localeFile(dirName))
            val value = strings["agent_chat_error"]?.textContent ?: ""
            assertTrue(
                "$dirName: agent_chat_error must contain the %1\$s placeholder (got '$value')",
                value.contains("%1\$s"),
            )
        }
    }
}
