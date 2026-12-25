package com.bydmate.app.assistant.guards

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.cards.CardAttachments
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.SessionProfile
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * No-Cyrillic guard (plan AV-11 / Section 4.16): model-facing v2 sources, tool schemas,
 * every System[0] variant and tool results produced under test stay free of Cyrillic
 * literals. The detector range is written with unicode escapes only.
 *
 * C3 extends the raw source scan to the agent, voice, ui/settings and di packages
 * (in addition to assistant, ui/assistant and ui/debug). The only Cyrillic allowed
 * in those packages is intentional localization data in the 23 files listed in
 * [localizationDataFiles] (phrase catalogs, language tables, script handling); comments never
 * carry Cyrillic anywhere in the guarded packages. Deliberately not scanned: the res tree,
 * where Cyrillic display text legitimately lives in string resources.
 *
 * P14-U3C (plan Section 4.15) extends the scan to the phonelink package tree (including
 * the phonelink/protocol package), the data/reminders package and the
 * data/automation/triggers package; the ui/assistant/strip package is already covered
 * recursively by the ui/assistant scan
 * (and pinned non-vacuously below). No allowlist entry is needed for the new roots;
 * the new voice phrase catalog `voice/AssistantPhraseText.kt` joined
 * [localizationDataFiles] in this change. A future catalog file in those roots must
 * join the allowlist or this guard fails.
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
     * C3 canonical `announce()` spoken keys, now single-sourced as `VoiceOverlayText.OUTCOME_*`
     * constants (written as unicode escapes, like [cyrillic], so this guard file itself stays
     * Cyrillic-free): the five RU peer phrases for done / running / refused / error /
     * not-understood. The drift test below pins these constants to the keys
     * `VoiceLanguage.outcome()` maps.
     */
    private val canonicalAnnounceKeys = listOf(
        "\u0413\u043E\u0442\u043E\u0432\u043E",
        "\u0412\u044B\u043F\u043E\u043B\u043D\u044F\u044E",
        "\u041D\u0435 \u043F\u043E\u043B\u0443\u0447\u0438\u043B\u043E\u0441\u044C",
        "\u041E\u0448\u0438\u0431\u043A\u0430",
        "\u041D\u0435 \u043F\u043E\u043D\u044F\u043B",
    )

    /**
     * C3: the only files in the guarded packages that may carry Cyrillic, and only as
     * localization data (never in comments). Paths are relative to the app source root with
     * forward slashes. The extended-scan test asserts this set matches the files that actually
     * carry data Cyrillic, so a stale entry or a new data file fails loudly either way.
     */
    private val localizationDataFiles = setOf(
        "agent/AgentCommandCatalog.kt",
        "agent/BraveSearchClient.kt",
        "agent/contacts/ContactNormalizer.kt",
        "agent/contacts/PhoneBookQueryReader.kt",
        "agent/place/OpeningHoursParser.kt",
        "agent/place/OverpassPlaceDetailsClient.kt",
        "voice/AgentOverlayText.kt",
        "voice/AgentPersona.kt",
        "voice/AssistantPhraseText.kt",
        "voice/DriverPreferenceResolver.kt",
        "voice/HomeWorkPlaceKeywords.kt",
        "voice/OnlineMeetingWords.kt",
        "voice/RuStressMarker.kt",
        "voice/SpokenTextSanitizer.kt",
        "voice/VehicleQuestion.kt",
        "voice/VoiceDictionary.kt",
        "voice/VoiceLangPack.kt",
        "voice/VoiceLanguage.kt",
        "voice/VoiceNormalizer.kt",
        "voice/VoiceOverlayText.kt",
        "voice/VoicePhrase.kt",
        "voice/VoiceText.kt",
        "voice/online/MiniMaxTtsBackend.kt",
        "ui/settings/SettingsSearchIndex.kt",
    )

    private fun isLocalizationData(relativePath: String): Boolean =
        relativePath.replace(92.toChar(), '/') in localizationDataFiles

    private fun relativePath(file: File): String {
        val root = sourceRoot.canonicalPath.replace(92.toChar(), '/')
        val path = file.canonicalPath.replace(92.toChar(), '/')
        return path.removePrefix("$root/")
    }

    private fun checkFileCyrillic(
        file: File,
        violations: MutableList<String>,
        dataFilesFound: MutableSet<String>,
    ) {
        val relative = relativePath(file)
        val text = file.readText(Charsets.UTF_8)
        if (isLocalizationData(relative)) {
            if (cyrillic.containsMatchIn(text)) dataFilesFound += relative
            violations += commentCyrillicIn(relative, text, stripComments(text))
        } else {
            violations += violationsIn(relative, text)
        }
    }

    /**
     * Cyrillic that lives in comments: stripping removes comment text but keeps code (incl.
     * string literals) verbatim, so a line whose Cyrillic count drops after stripping carried
     * Cyrillic in a comment — including a trailing comment on the same line as Cyrillic data.
     */
    private fun commentCyrillicIn(label: String, raw: String, stripped: String): List<String> {
        val rawLines = raw.lineSequence().toList()
        val strippedLines = stripped.lineSequence().toList()
        return rawLines.mapIndexedNotNull { index, line ->
            val strippedLine = strippedLines.getOrNull(index).orEmpty()
            val dropped = cyrillic.findAll(line).count() - cyrillic.findAll(strippedLine).count()
            if (dropped > 0) {
                "$label:${index + 1}: ${line.trim()}"
            } else {
                null
            }
        }
    }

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
        // The recursive walk also covers ui/assistant/strip (P14-U3C): pin both
        // unconditionally so a rename/move/deletion can never silently drop them
        // out of the scan.
        val files = kotlinFiles("ui/assistant")
        assertTrue("Expected ui/assistant sources, found ${files.size}", files.isNotEmpty())
        val stripFiles = kotlinFiles("ui/assistant/strip")
        assertTrue("Expected ui/assistant/strip sources, found ${stripFiles.size}", stripFiles.size >= 5)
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
    fun `VoiceController contains no Cyrillic at all and uses the canonical outcome constants`() {
        // C3: the five canonical announce keys moved to VoiceOverlayText.OUTCOME_* constants, so
        // VoiceController is scanned raw — comments included, no allowlist. The res tree and the
        // voice localization tables are deliberately not scanned here.
        val file = File(sourceRoot, "voice/VoiceController.kt")
        assertTrue("Expected VoiceController.kt at ${file.path}", file.isFile)
        val text = file.readText(Charsets.UTF_8)

        // Non-vacuity: the scan ran over the real file, not an empty or truncated read.
        assertTrue("VoiceController scan looks vacuous", text.contains("class VoiceController") && text.length > 10_000)

        val violations = violationsIn(file.path, text)
        assertTrue(
            "Raw Cyrillic in VoiceController (keys belong in VoiceOverlayText.OUTCOME_*):\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )

        // The music/navigator display names and both old journal reasons must never return as
        // hardcoded literals (they now live in string resources).
        val returned = forbiddenVoiceControllerLiterals.filter { text.contains(it) }
        assertEquals(
            "Forbidden P7-U3 literals returned to VoiceController (now string resources)",
            emptyList<String>(),
            returned,
        )

        for (constant in listOf("OUTCOME_DONE", "OUTCOME_RUNNING", "OUTCOME_FAILED", "OUTCOME_NOT_UNDERSTOOD", "OUTCOME_ERROR")) {
            assertTrue(
                "VoiceController no longer references VoiceOverlayText.$constant",
                text.contains("VoiceOverlayText.$constant"),
            )
        }
    }

    @Test
    fun `canonical outcome constants still match the keys every VoiceLanguage maps`() {
        // Drift guard: VoiceController announces with these constants; VoiceLanguage.outcome()
        // must recognise every one of them in every language, or a spoken key silently degrades
        // to free text.
        assertEquals(canonicalAnnounceKeys[0], com.bydmate.app.voice.VoiceOverlayText.OUTCOME_DONE)
        assertEquals(canonicalAnnounceKeys[1], com.bydmate.app.voice.VoiceOverlayText.OUTCOME_RUNNING)
        assertEquals(canonicalAnnounceKeys[2], com.bydmate.app.voice.VoiceOverlayText.OUTCOME_FAILED)
        assertEquals(canonicalAnnounceKeys[3], com.bydmate.app.voice.VoiceOverlayText.OUTCOME_ERROR)
        assertEquals(canonicalAnnounceKeys[4], com.bydmate.app.voice.VoiceOverlayText.OUTCOME_NOT_UNDERSTOOD)
        for (language in VoiceLanguage.entries) {
            assertEquals("$language DONE", language.done, language.outcome(com.bydmate.app.voice.VoiceOverlayText.OUTCOME_DONE))
            assertEquals("$language RUNNING", language.done, language.outcome(com.bydmate.app.voice.VoiceOverlayText.OUTCOME_RUNNING))
            assertEquals("$language FAILED", language.failed, language.outcome(com.bydmate.app.voice.VoiceOverlayText.OUTCOME_FAILED))
            assertEquals("$language ERROR", language.failed, language.outcome(com.bydmate.app.voice.VoiceOverlayText.OUTCOME_ERROR))
            assertEquals(
                "$language NOT_UNDERSTOOD",
                language.notUnderstood,
                language.outcome(com.bydmate.app.voice.VoiceOverlayText.OUTCOME_NOT_UNDERSTOOD),
            )
        }
    }

    @Test
    fun `C3 target files contain no Cyrillic`() {
        // C3 named files: the settings test prompt and its neighbours, the custom-label intake
        // and the connection resolver must be free of Cyrillic literals and comments alike.
        for (relative in listOf(
            "ui/settings/SettingsViewModel.kt",
            "keypage/KeyIntake.kt",
            "agent/LlmConnections.kt",
        )) {
            val file = File(sourceRoot, relative)
            assertTrue("Expected $relative at ${file.path}", file.isFile)
            val text = file.readText(Charsets.UTF_8)
            assertTrue("$relative scan looks vacuous", text.length > 1_000)
            val violations = violationsIn(file.path, text)
            assertTrue("Raw Cyrillic in $relative:\n${violations.joinToString("\n")}", violations.isEmpty())
        }
    }

    @Test
    fun `extended packages carry Cyrillic only as declared localization data`() {
        // C3 scan across every guarded package. Non-data files are raw-scanned (comments
        // included); declared data files may carry Cyrillic in code but never in comments.
        // P14-U3C adds phonelink (incl. phonelink/protocol), data/reminders and
        // data/automation/triggers (plan Section 4.15). ui/assistant/strip rides the
        // recursive ui/assistant walk above.
        val packages = listOf(
            "assistant" to 20,
            "ui/assistant" to 1,
            "ui/debug" to 3,
            "di" to 1,
            "agent" to 10,
            "voice" to 10,
            "ui/settings" to 10,
            "phonelink" to 50,
            "data/reminders" to 5,
            "data/automation/triggers" to 5,
        )
        val violations = mutableListOf<String>()
        val dataFilesFound = mutableSetOf<String>()
        var scanned = 0
        for ((dir, minFiles) in packages) {
            val files = kotlinFiles(dir)
            assertTrue("Expected $dir sources, found ${files.size}", files.size >= minFiles)
            scanned += files.size
            for (file in files) {
                checkFileCyrillic(file, violations, dataFilesFound)
            }
        }
        assertTrue("Extended scan looks vacuous, scanned $scanned files", scanned >= 300)
        assertTrue(
            "Cyrillic outside declared localization data:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
        assertEquals(
            "Declared localization-data allowlist is stale (entry with no data Cyrillic, or data file missing)",
            localizationDataFiles,
            dataFilesFound,
        )
    }

    @Test
    fun `guard detector catches Cyrillic in a synthetic scanned file and spares declared data`() {
        // Non-vacuity for the extended scan: the same detector and allowlist lookup used above
        // must flag Cyrillic in an undeclared file shape and excuse a declared data shape.
        val synthetic = "val label = \"\u041C\u0443\u0437\u044B\u043A\u0430\""
        assertTrue(
            "detector missed Cyrillic in a synthetic scanned file",
            violationsIn("voice/SyntheticNewFile.kt", synthetic).isNotEmpty(),
        )
        assertTrue("declared data file wrongly treated as undeclared", isLocalizationData("voice/VoiceOverlayText.kt"))
        assertFalse("undeclared file wrongly allowlisted", isLocalizationData("voice/SyntheticNewFile.kt"))
        assertFalse("assistant file wrongly allowlisted", isLocalizationData("assistant/NewFile.kt"))
        val commented = "// \u041C\u0443\u0437\u044B\u043A\u0430\nval x = 1"
        assertTrue(
            "comment-only Cyrillic not detected",
            commentCyrillicIn("voice/VoiceOverlayText.kt", commented, stripComments(commented)).isNotEmpty(),
        )
        // Cyrillic trailing comment on the same line as Cyrillic string data: the stripped line
        // still contains data Cyrillic, but the comment's Cyrillic is dropped and must flag.
        val dataPlusComment = "val w = \"\u0434\u043E\u043C\" // \u043A\u043E\u043C\u043C\u0435\u043D\u0442\u0430\u0440\u0438\u0439"
        assertTrue(
            "same-line trailing-comment Cyrillic not detected",
            commentCyrillicIn("voice/VoiceOverlayText.kt", dataPlusComment, stripComments(dataPlusComment)).isNotEmpty(),
        )
        // Pure Cyrillic data with no comment must not flag.
        val dataOnly = "val w = \"\u0434\u043E\u043C\""
        assertTrue(
            "pure data Cyrillic wrongly flagged as comment",
            commentCyrillicIn("voice/VoiceOverlayText.kt", dataOnly, stripComments(dataOnly)).isEmpty(),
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
        val executor = ToolExecutor(ToolRegistry(realTools(ports).toSet()))
        val ctx = toolResultContext()
        val calls = toolResultCalls()
        assertEquals(
            "scan must cover every production tool",
            realTools(FakePorts()).map { it.name }.toSet(),
            calls.map { it.name }.toSet(),
        )
        val violations = executeToolCalls(executor, ctx, calls)
        assertTrue("Cyrillic in tool results:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    // Real capability scope, wired exactly as TurnRunner.liveToolContext does:
    // without it every scoped tool (all seven v3 tools included) short-circuits
    // to internal_error and the scan would only ever scan that payload.
    private fun toolResultContext(): ToolContext {
        val entities = EntityStore()
        val scope = CapabilityScope(
            turnId = 1L,
            entities = entities,
            gate = SensitiveActionGate(PresentationLog(), { 0L }),
            memoryGuard = MemoryWriteGuard(),
            driverSource = "Wife: Anna, call Anna and remind me",
        )
        return ToolContext(
            ToolOrigin.VOICE,
            turnId = "no-cyrillic",
            cardsEnabled = true,
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to scope,
                CardAttachments.ENTITIES to entities,
                CardAttachments.CARDS to CardStager(),
            ),
            onTainted = { scope.memoryGuard.markTainted() },
        )
    }

    private fun toolResultCalls(): List<ToolCall> = listOf(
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
        ToolCall("27", "calendar", """{"when":"today"}"""),
        ToolCall("28", "calendar_change", """{"action":"create","title":"Invented lunch","start":"2026-12-22T12:00","duration_min":60,"calendar":"Personal"}"""),
        ToolCall("29", "reminders", """{"action":"list"}"""),
        ToolCall("30", "messages", """{"action":"list"}"""),
        ToolCall("31", "send_message", """{"to":"Anna","text":"Invented hello"}"""),
        ToolCall("32", "call_history", """{"filter":"all","limit":5}"""),
        ToolCall("33", "confirm", """{"proposal":"x1"}"""),
    )

    private suspend fun executeToolCalls(
        executor: ToolExecutor,
        ctx: ToolContext,
        calls: List<ToolCall>,
    ): List<String> {
        // Sequential batches keep each lookup's refs deterministic.
        val violations = mutableListOf<String>()
        for (call in calls) {
            val outcomes = executor.execute(listOf(call), ctx)
            val json = outcomes.single().result.json
            assertFalse(
                "tool result for ${call.name} is internal_error (scope/wiring missing): $json",
                json.contains("internal_error"),
            )
            violations += violationsIn(call.name, json)
        }
        return violations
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
