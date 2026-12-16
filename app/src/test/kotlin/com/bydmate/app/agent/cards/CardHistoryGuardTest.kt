package com.bydmate.app.agent.cards

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Cards are a display side-channel: the orchestrator, the message types and
 * every conversation/session/history shaped file stay free of the cards
 * layer, so a card can never leak into LLM history.
 */
class CardHistoryGuardTest {

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    @Test
    fun `orchestrator and message types never import the cards layer`() {
        val violations = collectViolations(HISTORY_PINNED, CARDS_IMPORT)
        assertTrue(
            "history-adjacent files must not import agent.cards:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `every conversation session and history shaped file stays card free`() {
        val discovered = historyShapedSources()
        assertTrue(
            "expected history-shaped agent sources to guard, found none",
            discovered.isNotEmpty(),
        )
        assertTrue(
            "history set must include the choice session manager, got $discovered",
            discovered.any { it.endsWith("choice/ChoiceSessionManager.kt") },
        )

        val violations = collectViolations(discovered, CARDS_IMPORT)
        assertTrue(
            "conversation/session/history files must not import agent.cards:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `agent message types never mention cards`() {
        val code = readSource("agent/AgentModels.kt")

        val mention = CARD_WORD.find(code)
        assertTrue(
            "AgentModels must stay card-free so cards cannot enter history" +
                (mention?.let { ", found '${it.value}'" } ?: ""),
            mention == null,
        )
    }

    private fun historyShapedSources(): List<String> {
        val dir = File(sourceRoot, "agent")
        assertTrue("Expected agent source dir: ${dir.path}", dir.isDirectory)
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }
            .filter { relative ->
                HISTORY_NAME_HINTS.any { hint -> relative.substringAfterLast('/').contains(hint) }
            }
            .sorted()
            .toList()
    }

    private fun readSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Guarded file does not exist: ${file.path}", file.isFile)
        return file.readText()
    }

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
        val HISTORY_PINNED = listOf(
            "agent/AgentOrchestrator.kt",
            "agent/AgentModels.kt",
        )

        val HISTORY_NAME_HINTS = listOf(
            "Conversation",
            "Session",
            "History",
            "Message",
            "Transcript",
            "Memory",
            "Backend",
        )

        val CARDS_IMPORT = Regex("""^\s*import\s+com\.bydmate\.app\.agent\.cards\.""")
        val CARD_WORD = Regex("""\bcard\w*""", RegexOption.IGNORE_CASE)
    }
}
