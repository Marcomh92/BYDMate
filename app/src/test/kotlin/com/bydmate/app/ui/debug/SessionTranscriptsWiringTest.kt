package com.bydmate.app.ui.debug

import com.bydmate.app.ui.navigation.ROUTE_SESSION_TRANSCRIPTS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * U1-C wiring pins without a Compose harness (same precedent as [DebugStringsResourcesTest] and
 * `AssistantCardPositionSettingsTest`): the `session_transcripts` route id, the settings entry
 * row binding to `onNavigateToSessionTranscripts`, the callback threading
 * AppNavigation -> SettingsScreen -> VoiceSettingsContent -> AssistantMorePage, the route
 * registration, and RU+EN presence of every transcript string the screen references.
 */
class SessionTranscriptsWiringTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    private val resRoot: File by lazy {
        listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun readSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Missing source file ${file.path}", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun parseStringsXml(dirName: String): Map<String, Element> {
        val file = File(resRoot, "$dirName/strings.xml")
        assertTrue("Missing $dirName/strings.xml", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, Element>(nodes.length)
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val name = element.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = element
            }
        }
        return map
    }

    @Test
    fun `route id is the stable session_transcripts destination`() {
        assertEquals("session_transcripts", ROUTE_SESSION_TRANSCRIPTS)
    }

    @Test
    fun `assistant more page row binds the transcripts entry title to the navigation callback`() {
        val source = readSource("ui/settings/SettingsAssistantSubpages.kt")
        val pageStart = source.indexOf("internal fun AssistantMorePage(")
        assertTrue("AssistantMorePage not found", pageStart >= 0)
        val nextComposable = source.indexOf("\n@Composable", pageStart + 1)
        val page = source.substring(pageStart, if (nextComposable > pageStart) nextComposable else source.length)

        val titleIndex = page.indexOf("R.string.settings_session_transcripts_entry_title")
        assertTrue("transcripts entry title ref missing from AssistantMorePage", titleIndex >= 0)
        assertTrue(
            "transcripts entry description ref missing from AssistantMorePage",
            page.contains("R.string.settings_session_transcripts_entry_description"),
        )
        val clickIndex = page.indexOf("onClick = onNavigateToSessionTranscripts")
        assertTrue("entry row is not wired to onNavigateToSessionTranscripts", clickIndex > titleIndex)
    }

    @Test
    fun `callback is threaded from app navigation to the settings row and the route is registered once`() {
        val navigation = readSource("ui/navigation/AppNavigation.kt")
        assertTrue(
            "AppNavigation does not navigate to the transcripts route",
            navigation.contains("navController.navigate(ROUTE_SESSION_TRANSCRIPTS)"),
        )
        assertEquals(
            "transcripts route must be registered exactly once",
            1,
            Regex("""composable\(ROUTE_SESSION_TRANSCRIPTS\)""").findAll(navigation).count(),
        )
        val screenCall = Regex("""(?:com\.bydmate\.app\.)?ui\.debug\.SessionTranscriptsScreen\(""")
        val bareCall = navigation.contains("import com.bydmate.app.ui.debug.SessionTranscriptsScreen") &&
            navigation.contains("SessionTranscriptsScreen(onBack")
        assertTrue(
            "transcripts route does not show SessionTranscriptsScreen",
            screenCall.containsMatchIn(navigation) || bareCall,
        )
        val forward = Regex("""onNavigateToSessionTranscripts = onNavigateToSessionTranscripts""")
        assertEquals(
            "SettingsScreen must forward at both SettingsDetailCard sites and the VoiceSettingsContent hop",
            3,
            forward.findAll(readSource("ui/settings/SettingsScreen.kt")).count(),
        )
        assertEquals(
            "SettingsAssistant must forward the callback exactly once",
            1,
            forward.findAll(readSource("ui/settings/SettingsAssistant.kt")).count(),
        )
    }

    @Test
    fun `screen expands chains by chain id into keyed detail and turn items`() {
        // Static pin for the screen-local expansion state (no Compose harness in this tree):
        // saveable expansion keyed by chainId, both toggle branches, and the item-key shapes.
        val screen = readSource("ui/debug/SessionTranscriptsScreen.kt")
        for (fragment in listOf(
            "rememberSaveable { mutableStateOf(emptySet<String>()) }",
            "expandedChains - chain.chainId",
            "expandedChains + chain.chainId",
            "item(key = \"c:${'$'}headerKey\")",
            "item(key = \"d:${'$'}headerKey\")",
            "\"t:${'$'}headerKey:${'$'}index\"",
        )) {
            assertTrue("SessionTranscriptsScreen must keep $fragment", screen.contains(fragment))
        }
    }

    @Test
    fun `every referenced transcript string exists non-blank in RU and EN with the ignore marker`() {
        val referenced = mutableSetOf<String>()
        val reference = Regex("""R\.string\.((?:session_transcripts|settings_session_transcripts)_[a-z_]+)""")
        for (path in listOf("ui/debug/SessionTranscriptsScreen.kt", "ui/settings/SettingsAssistantSubpages.kt")) {
            referenced += reference.findAll(readSource(path)).map { it.groupValues[1] }
        }
        for (dirName in listOf("values", "values-en")) {
            val strings = parseStringsXml(dirName)
            val prefixKeys = strings.keys.filter {
                it.startsWith("session_transcripts_") || it.startsWith("settings_session_transcripts_")
            }.toSet()
            assertEquals("orphan or missing transcript keys in $dirName", referenced, prefixKeys)
            for (key in referenced) {
                val element = strings[key]
                assertTrue("$dirName: missing string $key", element != null)
                assertTrue("$dirName: blank string $key", !element!!.textContent.isNullOrBlank())
                assertTrue(
                    "$dirName: $key lacks tools:ignore MissingTranslation",
                    element.getAttribute("tools:ignore").split(Regex("[,\\s]+"))
                        .contains("MissingTranslation"),
                )
            }
        }
    }
}

/*
 * Logic Verified: ROUTE_SESSION_TRANSCRIPTS equals "session_transcripts"; the AssistantMorePage
 * settings row binds its title/description resources to onClick = onNavigateToSessionTranscripts;
 * AppNavigation navigates via the route constant, registers composable(ROUTE_SESSION_TRANSCRIPTS)
 * exactly once showing SessionTranscriptsScreen, and SettingsScreen/SettingsAssistant forward the
 * callback (exact forward counts: 3 in SettingsScreen, 1 in SettingsAssistant); the screen keeps
 * rememberSaveable expansion keyed by chainId with keyed detail/turn items; every
 * R.string key with the session_transcripts_ or settings_session_transcripts_ prefix referenced by the screen or
 * the settings subpages exactly equals the prefix key set in RU and EN, each non-blank with
 * tools:ignore="MissingTranslation".
 * Bugs Documented: none found; no known_issues entries created.
 * Fakes Updated: none.
 * Review Status: pending dedicated test review.
 */
