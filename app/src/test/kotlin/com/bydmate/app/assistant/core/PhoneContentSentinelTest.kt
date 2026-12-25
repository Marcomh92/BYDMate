package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry
import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P8-U4 persistence sentinel scan (plan AV-16, Section 4.10 items 16/18, S77 shape): after
 * link-content flows carrying sentinel strings, no sentinel may survive in the compactor's
 * earlier-today digest, the `voice` preferences, the on-disk session transcript file, a
 * transcript export, or the voice journal file. Content is replaced by the content-free marker.
 *
 * H2 repair: the sentinel is driven through the real production paths (real [Compactor]
 * exchange classification, a file-backed [SessionTranscriptStore] with a temp downloads dir,
 * the real [EarlierTodayStore] over fake preferences that are scanned afterwards) instead of
 * being asserted absent from inputs that never carried it.
 */
class PhoneContentSentinelTest {

    private val sentinel = "SENTINEL-LINK-CONTENT-777"
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val inlineExecutor = Executor { it.run() }

    private fun output(reply: String?, turnId: Long = 7L): TurnOutput =
        TurnOutput.cancelled(TurnOrigin.SYSTEM).copy(
            turnId = turnId,
            outcome = TurnOutcome.COMPLETED,
            finalReply = reply,
        )

    /** A real history whose only exchange read message text (link content) from the phone. */
    private fun linkHistory(): List<LlmMessage> = listOf(
        LlmMessage.User("<context time=\"x\"/>\n<driver>read my new messages</driver>"),
        LlmMessage.Assistant(
            content = "",
            toolCalls = listOf(
                LlmToolCall("c1", "messages", """{"action":"text","ref":"t1"}"""),
            ),
        ),
        LlmMessage.Tool(
            "c1",
            """{"status":"text","messages":[{"text":"$sentinel"}]}""",
        ),
        LlmMessage.Assistant(content = "Anna says: $sentinel", spoken = true),
    )

    @Test
    fun `compactor replaces a real link exchange with the marker and earlier-today prefs stay clean`() {
        val exchanges = Compactor().exchanges(linkHistory())

        assertEquals(1, exchanges.size)
        val exchange = exchanges.single()
        assertTrue("the exchange must be classified as phone content", exchange.phoneContent)
        assertEquals(PhoneContentPolicy.OMITTED, exchange.driver)
        assertEquals(PhoneContentPolicy.OMITTED, exchange.answer)

        // Drive the production earlier-today path with the compactor's output and scan the
        // persisted preferences afterwards: the sentinel must not be in any stored value.
        val prefs = FakeSharedPreferences()
        val store = EarlierTodayStore(prefs, clock = { 1_785_000_000_000L }, timeZone = utc)
        store.remember(
            EarlierTodayEntry(
                atMs = 1_785_000_000_000L,
                driver = exchange.driver,
                answer = exchange.answer,
            ),
        )

        // D-9: EarlierTodayStore drops OMITTED exchanges entirely — nothing is persisted,
        // not even the marker.
        val storedText = prefs.values.values.joinToString("\n") { it?.toString().orEmpty() }
        assertFalse("sentinel reached the voice preferences: $storedText", storedText.contains(sentinel))
        assertFalse("the marker itself must not persist either: $storedText", storedText.contains(PhoneContentPolicy.OMITTED))
        assertTrue("no earlier-today entry is kept", store.entries(1_785_000_000_000L).isEmpty())
        assertFalse(store.promptBlock(1_785_000_000_000L).contains(sentinel))
    }

    @Test
    fun `session transcript file on disk omits link content from a played-message system turn`() {
        val dir = Files.createTempDirectory("transcript-scan").toFile()
        try {
            val storeFile = File(dir, SessionTranscriptStore.FILE_NAME)
            val store = SessionTranscriptStore(
                file = storeFile,
                executor = inlineExecutor,
                downloadsDir = { dir },
                wallClock = { 5_000L },
            )
            val recorder = SessionTranscriptRecorder(store, clock = { 5_000L })
            val input = TurnInput.SystemTrigger(
                text = "read the message aloud",
                kind = "message_played",
                untrustedBlocks = listOf(sentinel),
            )
            val withTool = output(sentinel).copy(
                toolOutcomes = listOf(
                    TurnToolOutcome(
                        callId = "c1",
                        name = "messages",
                        argumentsJson = """{"action":"text","ref":"t1"}""",
                        status = "found",
                        ok = true,
                        endsTurn = false,
                        resultJson = """{"messages":[{"text":"$sentinel"}]}""",
                    ),
                ),
            )

            recorder.onTurn(input, withTool, "s1", "chain1")

            // The inline executor makes the coalesced write synchronous: scan the real file.
            assertTrue("a transcript file must exist under filesDir", storeFile.isFile)
            val onDisk = storeFile.readText()
            assertFalse("sentinel leaked into the transcript file", onDisk.contains(sentinel))
            assertTrue(
                "the content-free marker must stand in",
                onDisk.contains(PhoneContentPolicy.OMITTED),
            )
            // And nothing else in the temp filesDir carries it either.
            dir.walkTopDown().filter { it.isFile }.forEach { file ->
                assertFalse("${file.name} carries the sentinel", file.readText().contains(sentinel))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `voice journal omits link content entries from its file`() {
        val file = File.createTempFile("voice-journal", ".jsonl")
        try {
            val journal = VoiceJournal(file, inlineExecutor)
            journal.add(
                VoiceJournalEntry(
                    timestampMs = 1_000L,
                    transcript = sentinel,
                    route = VoiceJournalEntry.Route.AGENT,
                    detail = "messages $sentinel",
                    outcome = VoiceJournalEntry.Outcome.OK,
                    answer = sentinel,
                ),
            )
            journal.add(
                VoiceJournalEntry(
                    timestampMs = 500L,
                    transcript = "hello",
                    route = VoiceJournalEntry.Route.AGENT,
                    detail = "weather",
                    outcome = VoiceJournalEntry.Outcome.OK,
                    answer = "sunny",
                ),
            )

            assertTrue(journal.omitLinkContent(sinceMs = 1_000L))

            val onDisk = file.readText()
            assertFalse("sentinel survived in the journal file", onDisk.contains(sentinel))
            assertTrue(onDisk.contains("hello"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `a transcript export to a temp downloads dir contains no sentinel`() {
        val dir = Files.createTempDirectory("transcript-export").toFile()
        try {
            val store = SessionTranscriptStore(
                file = File(dir, SessionTranscriptStore.FILE_NAME),
                executor = inlineExecutor,
                downloadsDir = { dir },
                wallClock = { 1_785_000_000_000L },
            )
            val recorder = SessionTranscriptRecorder(store, clock = { 5_000L })
            // D-9 (investigator verdict): real producers mark third-party blocks with
            // ContentOrigin.THIRD_PARTY (BriefingComposer does when untrustedBlocks exist);
            // an unmarked CAR turn would record the reply verbatim, so mark it here.
            val input = TurnInput.SystemTrigger(
                text = "briefing",
                kind = "briefing",
                untrustedBlocks = listOf(sentinel),
                contentOrigin = ContentOrigin.THIRD_PARTY,
            )
            recorder.onTurn(input, output(sentinel), "s1", "chain9")

            val export = when (val result = store.export("chain9")) {
                is SessionTranscriptExport.Exported -> result
                is SessionTranscriptExport.Failed -> {
                    fail("export to a temp dir must succeed deterministically, got $result")
                    error("unreachable: JUnit fail throws")
                }
            }
            val exported = File(export.path)
            try {
                assertTrue("the export file must exist", exported.isFile)
                val text = exported.readText()
                assertFalse("sentinel leaked into the export", text.contains(sentinel))
                assertTrue(text.contains(PhoneContentPolicy.OMITTED))
            } finally {
                exported.delete()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
