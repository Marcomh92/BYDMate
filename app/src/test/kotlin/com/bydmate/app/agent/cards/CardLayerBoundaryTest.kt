package com.bydmate.app.agent.cards

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural seam of the card core: `agent/cards/` stays a pure presentation
 * seam with no TTS/output/media edge. History containment (no cards layer in
 * the orchestrator/message files) is pinned authoritatively by
 * [CardHistoryGuardTest]; this class additionally pins the one legitimate
 * incoming edge — the tool emission call-site [AgentTools], which may
 * reference only the gate/presenter/payloads seam.
 */
class CardLayerBoundaryTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    @Test
    fun `cards sources exist as the closed card seam`() {
        val files = cardSources()

        assertTrue("expected the seven card-core sources, got $files", files.size >= 7)
        for (relative in files) {
            val code = readSource(relative)
            assertTrue(
                "$relative must declare the cards package",
                code.contains("package com.bydmate.app.agent.cards"),
            )
        }
    }

    @Test
    fun `cards never import tts output or media classes`() {
        val violations = collectViolations(cardSources(), FORBIDDEN_OUTPUT_IMPORT)
        assertTrue(
            "card sources must not depend on TTS/output/media:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `tool emission call-site imports only the card seam`() {
        val imports = cardImports(readSource(TOOL_EMISSION_CALL_SITE))
        assertTrue(
            "AgentTools must drive card emission through the gate/presenter seam, found none",
            imports.isNotEmpty(),
        )
        val unexpected = imports - CARD_SEAM_ALLOWLIST
        assertTrue(
            "AgentTools must import only the card emission seam, found: ${unexpected.joinToString()}",
            unexpected.isEmpty(),
        )
    }

    private fun cardSources(): List<String> {
        val dir = File(sourceRoot, "agent/cards")
        assertTrue("Expected card source dir: ${dir.path}", dir.isDirectory)
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
            .sorted()
            .toList()
    }

    private fun readSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Guarded file does not exist: ${file.path}", file.isFile)
        return file.readText()
    }

    private fun cardImports(source: String): List<String> =
        source.lines().mapNotNull { CARDS_IMPORT.find(it)?.groupValues?.getOrNull(1) }.sorted()

    private fun collectViolations(relativePaths: List<String>, pattern: Regex): List<String> {
        val violations = mutableListOf<String>()
        for (relativePath in relativePaths) {
            readSource(relativePath).lines().forEachIndexed { index, line ->
                if (pattern.containsMatchIn(line)) {
                    violations += "$relativePath:${index + 1}: ${line.trim()}"
                }
            }
        }
        return violations
    }

    private companion object {
        /** Emission call-site: drives the card side-channel after the tool JSON is built. */
        const val TOOL_EMISSION_CALL_SITE = "agent/AgentTools.kt"

        /** The only cards-layer types the emission call-site may reference. */
        val CARD_SEAM_ALLOWLIST = setOf(
            "com.bydmate.app.agent.cards.CardDisposition",
            "com.bydmate.app.agent.cards.CardEmissionGate",
            "com.bydmate.app.agent.cards.CardPayloads",
            "com.bydmate.app.agent.cards.CardPresenter",
            "com.bydmate.app.agent.cards.CardSurfaceHints",
        )

        val CARDS_IMPORT = Regex("""^\s*import\s+(com\.bydmate\.app\.agent\.cards\.\S+)""")
        val FORBIDDEN_OUTPUT_IMPORT = Regex(
            """^\s*import\s+(?:android\.speech|android\.media|androidx\.media|""" +
                """com\.bydmate\.app\.(?:voice|media|tts))\.""",
        )
    }
}
