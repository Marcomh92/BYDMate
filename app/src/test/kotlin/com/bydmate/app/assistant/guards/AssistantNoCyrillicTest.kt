package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.SessionProfile
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolRegistry
import kotlinx.coroutines.test.runTest
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * No-Cyrillic guard (plan AV-11 / Section 4.16): model-facing v2 sources, tool schemas,
 * every System[0] variant and tool results produced under test stay free of Cyrillic
 * literals. The detector range is written with unicode escapes only.
 *
 * P7-U3 adds two user-facing scans: a raw scan of the ui/debug sources (comments included,
 * no allowlist — display text comes from string resources) and a comment-stripped scan of
 * `VoiceController.kt` that allows only the five canonical `announce()` keys. Deliberately
 * not scanned: the res tree and the voice localization/phrase tables, where Cyrillic display
 * text legitimately lives in resources.
 */
class AssistantNoCyrillicTest {

    private val cyrillic = Regex("[\u0400-\u04FF]")

    private val sourceRoot: File by lazy {
        listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun kotlinFiles(relativeDir: String): List<File> {
        val dir = File(sourceRoot, relativeDir)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
    }

    private fun violationsIn(label: String, text: String): List<String> =
        text.lineSequence().mapIndexedNotNull { index, line ->
            if (cyrillic.containsMatchIn(line)) "$label:${index + 1}: ${line.trim()}" else null
        }.toList()

    /**
     * P7-U3 canonical `announce()` spoken keys in VoiceController — the only Cyrillic literals
     * allowed on its assistant path after comment stripping (written as unicode escapes, like
     * [cyrillic], so this guard file itself stays Cyrillic-free): the five RU peer phrases for
     * done / running / refused / error / not-understood.
     */
    private val canonicalAnnounceKeys = listOf(
        "\u0413\u043E\u0442\u043E\u0432\u043E",
        "\u0412\u044B\u043F\u043E\u043B\u043D\u044F\u044E",
        "\u041D\u0435 \u043F\u043E\u043B\u0443\u0447\u0438\u043B\u043E\u0441\u044C",
        "\u041E\u0448\u0438\u0431\u043A\u0430",
        "\u041D\u0435 \u043F\u043E\u043D\u044F\u043B",
    )

    /**
     * P7-U3 regression literals that must never return to VoiceController (they now live in
     * `values/strings.xml` / `values-en/strings.xml`): the music and navigator display names
     * and the two old journal-reason literals.
     */
    private val forbiddenVoiceControllerLiterals = listOf(
        "\u041C\u0443\u0437\u044B\u043A\u0430",
        "\u0417\u0430\u043F\u0443\u0441\u043A \u043D\u0430\u0432\u0438\u0433\u0430\u0442\u043E\u0440\u0430",
        "\u0440\u0435\u0447\u044C \u043D\u0435 \u0432\u044B\u0434\u0435\u043B\u0435\u043D\u0430 \u0438\u0437 \u0448\u0443\u043C\u0430",
        "\u042D\u0445\u043E \u0441\u0432\u043E\u0435\u0439 \u0440\u0435\u0447\u0438",
    )

    @Test
    fun `assistant sources contain no Cyrillic literals`() {
        val files = kotlinFiles("assistant")
        assertTrue("Expected assistant sources, found ${files.size}", files.size >= 20)
        val violations = files.flatMap { file ->
            violationsIn(file.path, file.readText(Charsets.UTF_8))
        }
        assertTrue("Cyrillic in assistant/**:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `ui assistant sources contain no Cyrillic literals when present`() {
        // ui/assistant lands in P2-U3; absent today, scanned automatically once it exists.
        val files = kotlinFiles("ui/assistant")
        if (File(sourceRoot, "ui/assistant").isDirectory) {
            assertTrue("Expected ui/assistant sources once the package exists, found ${files.size}", files.isNotEmpty())
        }
        val violations = files.flatMap { file ->
            violationsIn(file.path, file.readText(Charsets.UTF_8))
        }
        assertTrue("Cyrillic in ui/assistant/**:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `ui debug sources contain no Cyrillic literals`() {
        // P7-U3 raw scan of ui/debug (AgentChat + VoiceJournal screens/VM): comments included,
        // no allowlist — display text comes from string resources, not literals.
        val files = kotlinFiles("ui/debug")
        assertTrue("Expected ui/debug sources, found ${files.size}", files.size >= 3)
        val violations = files.flatMap { file ->
            violationsIn(file.path, file.readText(Charsets.UTF_8))
        }
        assertTrue("Cyrillic in ui/debug/**:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `VoiceController contains no Cyrillic beyond the canonical announce keys`() {
        // P7-U3 assistant-path scan of VoiceController only: comments are stripped (existing RU
        // comments stay legal), then only the five canonical announce() keys are removed.
        // The res tree and the voice localization tables are deliberately not scanned here.
        val file = File(sourceRoot, "voice/VoiceController.kt")
        assertTrue("Expected VoiceController.kt at ${file.path}", file.isFile)
        val text = file.readText(Charsets.UTF_8)
        val stripped = stripComments(text)

        // Non-vacuity: the stripper must retain the code (an unterminated comment or a broken
        // state must not silently swallow the file and pass an empty scan).
        assertTrue("stripComments swallowed VoiceController code", stripped.contains("class VoiceController"))
        assertTrue("stripComments removed code instead of comments", stripped.length > text.length / 2)

        // Checked before canonical removal, so re-adding a forbidden literal to the canonical
        // list cannot hide it: the music/navigator display names and both old journal reasons
        // must fail this test if they ever return as hardcoded literals.
        val returned = forbiddenVoiceControllerLiterals.filter { stripped.contains(it) }
        assertEquals(
            "Forbidden P7-U3 literals returned to VoiceController (now string resources)",
            emptyList<String>(),
            returned,
        )

        var cleaned = stripped
        for (key in canonicalAnnounceKeys) {
            cleaned = cleaned.replace("\"$key\"", "\"\"")
        }
        // Non-vacuity: canonical removal must actually have removed something, otherwise the
        // five-key allowlist above is no longer being exercised at all.
        assertTrue("canonical announce-key removal had no effect", cleaned != stripped)
        val violations = violationsIn(file.path, cleaned)
        assertTrue(
            "Cyrillic in VoiceController outside canonical announce keys:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `stripComments fixture keeps strings templates and raw strings intact`() {
        // Template-aware fixture: comment markers inside plain strings, escapes, a nested
        // string inside a ${…} template and a raw string must survive stripping; real comments
        // (incl. nested block comments) must go; a Cyrillic literal after the template is caught.
        val fixture = listOf(
            "val u = \"https://example.test\" // COMMENTONE",
            "val t = \"\${x ?: \"https://a.test\"}\" // COMMENTTWO",
            "val e = \"a\\\"b // still string\"",
            "/* BLOCKONE /* BLOCKNESTED */ BLOCKTWO */ val y = 1",
            "val r = \"\"\"raw // text\"\"\"",
            "val after = \"\u041C\u0443\u0437\u044B\u043A\u0430\"",
        ).joinToString("\n")

        val stripped = stripComments(fixture)

        for (gone in listOf("COMMENTONE", "COMMENTTWO", "BLOCKONE", "BLOCKNESTED", "BLOCKTWO")) {
            assertTrue("stripComments kept comment fragment: $gone", !stripped.contains(gone))
        }
        assertTrue("plain string content lost", stripped.contains("\"https://example.test\""))
        assertTrue(
            "template string content lost",
            stripped.contains("\"\${x ?: \"https://a.test\"}\""),
        )
        assertTrue("escaped quote string content lost", stripped.contains("a\\\"b // still string"))
        assertTrue("code after nested block comment lost", stripped.contains("val y = 1"))
        assertTrue("raw string content lost", stripped.contains("\"\"\"raw // text\"\"\""))
        assertTrue(
            "Cyrillic after a template was not caught",
            violationsIn("fixture", stripped).isNotEmpty(),
        )
    }

    @Test
    fun `all tool schemas and descriptions contain no Cyrillic`() {
        val violations = realTools(FakePorts()).flatMap { tool ->
            violationsIn("${tool.name} description", tool.description) +
                violationsIn("${tool.name} schema", tool.schema.json)
        }
        assertTrue("Cyrillic in schemas:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `every System0 variant contains no Cyrillic`() {
        val base = SessionProfile()
        val variants = listOf(
            base,
            base.copy(cardsEnabled = false),
            base.copy(replyStyle = ReplyStyle.NORMAL),
            base.copy(proactiveMemory = false),
            base.copy(powertrain = Powertrain.HYBRID),
            base.copy(cardsEnabled = false, replyStyle = ReplyStyle.NORMAL, proactiveMemory = false, powertrain = Powertrain.HYBRID),
        ) + VoiceLanguage.entries.map { base.copy(language = it) }
        val violations = variants.flatMapIndexed { index, profile ->
            violationsIn("System0 variant $index", ContextAssembler.system0(profile))
        }
        assertTrue("Cyrillic in System[0]:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `tool results produced in tests contain no Cyrillic`() = runTest {
        val ports = FakePorts()
        ports.seedHome()
        val registry = ToolRegistry(realTools(ports).toSet())
        val executor = ToolExecutor(registry)
        val ctx = ToolContext(ToolOrigin.VOICE, turnId = "no-cyrillic", cardsEnabled = true)
        val calls = listOf(
            ToolCall("1", "place_details", """{"query":"Albert Heijn"}"""),
            ToolCall("2", "find_chargers", """{}"""),
            ToolCall("3", "contact_details", """{"query":"Anna"}"""),
            ToolCall("4", "call", """{"name":"Anna"}"""),
            ToolCall("5", "navigate", """{"to":"home"}"""),
            ToolCall("6", "route_status", """{}"""),
            ToolCall("7", "travel_time", """{"to":"home"}"""),
            ToolCall("8", "get_weather", """{}"""),
            ToolCall("9", "remember", """{"text":"Wife: Anna","topic":"person"}"""),
            ToolCall("10", "set_place", """{"name":"gym","address":"Basic-Fit Haarlem"}"""),
            ToolCall("11", "show_card", """{"ref":"p1"}"""),
            ToolCall("12", "show_list", """{"title":"Which one?","options":["One","Two"]}"""),
            ToolCall("13", "show_info", """{"title":"Battery","metrics":[{"label":"Charge","value":"78","unit":"%"}]}"""),
            ToolCall("14", "close_card", """{}"""),
            ToolCall("15", "forget", """{"id":"m1"}"""),
            ToolCall("16", "vehicle_status", """{"topics":["battery","charging"]}"""),
            ToolCall("17", "vehicle_control", """{"command":"ac_set_temp","value":"22"}"""),
            ToolCall("18", "car_data", """{"query":"recent_trips"}"""),
            ToolCall("19", "log_charge", """{"kwh":12.5}"""),
            ToolCall("20", "media", """{"action":"play"}"""),
            ToolCall("21", "system_control", """{"action":"home"}"""),
            ToolCall("22", "web_search", """{"query":"roadworks A10"}"""),
            ToolCall("23", "automations", """{"action":"list"}"""),
            ToolCall("24", "create_automation", """{}"""),
            ToolCall("25", "app_help", """{"topic":"status"}"""),
            ToolCall("26", "end_conversation", """{}"""),
        )
        assertEquals(
            "scan must cover every production tool",
            realTools(FakePorts()).map { it.name }.toSet(),
            calls.map { it.name }.toSet(),
        )
        // Sequential batches keep each lookup's refs deterministic.
        val violations = mutableListOf<String>()
        for (call in calls) {
            val outcomes = executor.execute(listOf(call), ctx)
            violations += violationsIn(call.name, outcomes.single().result.json)
        }
        assertTrue("Cyrillic in tool results:\n${violations.joinToString("\n")}", violations.isEmpty())
    }
}

/**
 * Removes Kotlin line comments and block comments (nested block comments included) while
 * copying string/char literals — `${…}` templates included — verbatim, so a comment marker
 * inside a string or template is not mistaken for a comment start. Newlines inside comments
 * are preserved so violation line numbers still match the source file. The scan itself lives
 * in [CommentStripper], split per state so each handler stays small.
 */
private fun stripComments(text: String): String = CommentStripper(text).strip()

/**
 * Comment stripper behind [stripComments], split into one small handler
 * per lexer state (line comment, block comment, regular string, `${…}` template, raw string,
 * char literal) so every handler stays under the detekt complexity/nesting thresholds without
 * suppressions. Strings and templates are copied verbatim — quotes inside a `${…}` template
 * expression (which may itself contain nested strings) never terminate the enclosing string.
 * Newlines inside block comments are preserved so line numbers match the source.
 */
private class CommentStripper(private val text: String) {

    private val out = StringBuilder(text.length)
    private var i = 0

    fun strip(): String {
        while (i < text.length) step()
        return out.toString()
    }

    private fun step() {
        when {
            text.startsWith("//", i) -> skipLineComment()
            text.startsWith("/*", i) -> skipBlockComment()
            isRawStringStart() -> copyRawString()
            text[i] == '"' -> copyString()
            text[i] == '\'' -> copyCharLiteral()
            else -> copyChar()
        }
    }

    private fun isRawStringStart(): Boolean = text.startsWith("\"\"\"", i)

    private fun skipLineComment() {
        while (i < text.length && text[i] != '\n') i++
    }

    private fun skipBlockComment() {
        var depth = 1
        i += 2
        while (i < text.length && depth > 0) {
            when {
                text.startsWith("/*", i) -> { depth++; i += 2 }
                text.startsWith("*/", i) -> { depth--; i += 2 }
                text[i] == '\n' -> { out.append('\n'); i++ }
                else -> i++
            }
        }
    }

    private fun copyString() {
        copyChar()
        while (i < text.length) {
            when (text[i]) {
                '\\' -> { copyChar(); if (i < text.length) copyChar() }
                '"' -> { copyChar(); return }
                '\n' -> { copyChar(); return }
                '$' -> if (text.startsWith("\${", i)) copyTemplate() else copyChar()
                else -> copyChar()
            }
        }
    }

    /** Copies a `${…}` template expression verbatim, tracking brace depth and skipping nested literals. */
    private fun copyTemplate() {
        out.append("\${")
        i += 2
        var depth = 1
        while (i < text.length && depth > 0) {
            when (text[i]) {
                '{' -> { depth++; copyChar() }
                '}' -> { depth--; copyChar() }
                '"' -> if (isRawStringStart()) copyRawString() else copyString()
                '\'' -> copyCharLiteral()
                else -> copyChar()
            }
        }
    }

    private fun copyRawString() {
        val end = text.indexOf("\"\"\"", i + 3)
        val stop = if (end == -1) text.length else end + 3
        out.append(text, i, stop)
        i = stop
    }

    private fun copyCharLiteral() {
        copyChar()
        while (i < text.length) {
            val c = text[i]
            copyChar()
            if (c == '\\' && i < text.length) copyChar()
            else if (c == '\'' || c == '\n') return
        }
    }

    private fun copyChar() {
        out.append(text[i])
        i++
    }
}
