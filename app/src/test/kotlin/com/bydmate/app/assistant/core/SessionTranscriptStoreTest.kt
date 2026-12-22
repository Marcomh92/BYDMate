package com.bydmate.app.assistant.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Ring store: eviction, file recovery, coalesced atomic writes, load merge and Downloads export. */
class SessionTranscriptStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun chain(id: String, ended: Long = 2000L): SessionTranscript = SessionTranscript(
        chainId = id,
        sessionIds = listOf("session-$id"),
        startedWallMs = 1000L,
        endedWallMs = ended,
        origin = TurnOrigin.VOICE,
        turns = listOf(
            TranscriptTurn(
                turnId = "1",
                origin = TurnOrigin.VOICE,
                input = TranscriptInput(text = "hello"),
                llmOutput = TranscriptLlmOutput(text = "hi"),
            ),
        ),
    )

    @Test
    fun `upsert keeps the newest ten chains and replaces an existing chain id`() {
        val store = SessionTranscriptStore(
            file = File(tmp.root, SessionTranscriptStore.FILE_NAME),
            executor = Executor { it.run() },
        )
        (0..10).forEach { index -> store.upsert(chain("chain-$index")) }
        assertEquals(10, store.current().size)
        assertEquals("chain-10", store.latestChain()?.chainId)
        assertEquals("chain-1", store.current().last().chainId)
        assertNull(store.getChain("chain-0"))
        assertEquals("chain-10", store.chainBySession("session-chain-10")?.chainId)
        assertNull(store.getChain(""))
        assertNull(store.chainBySession(""))

        store.upsert(chain("chain-5", ended = 9999L))
        assertEquals(10, store.current().size)
        assertEquals("chain-5", store.current().first().chainId)
        assertEquals(9999L, store.getChain("chain-5")?.endedWallMs)
        assertEquals(1, store.current().count { it.chainId == "chain-5" })
    }

    @Test
    fun `remove and clear update memory and file and removing an absent chain is a no-op`() {
        val file = File(tmp.root, SessionTranscriptStore.FILE_NAME)
        val store = SessionTranscriptStore(file = file, executor = Executor { it.run() })
        store.upsert(chain("a"))
        store.upsert(chain("b"))

        store.remove("missing")
        assertEquals(listOf("b", "a"), store.current().map { it.chainId })
        store.remove("a")
        assertEquals(listOf("b"), store.current().map { it.chainId })

        store.clear()
        assertTrue(store.current().isEmpty())
        assertTrue(SessionTranscriptCodec.decodeStore(file.readText()).isEmpty())

        val discardFile = File(tmp.root, "discard.json")
        discardFile.writeText(SessionTranscriptCodec.encodeStore(listOf(chain("stored"))))
        val discardQueue = ArrayDeque<Runnable>()
        val discardStore = SessionTranscriptStore(
            file = discardFile,
            executor = Executor { runnable -> discardQueue.add(runnable) },
        )
        discardStore.clear()
        while (discardQueue.isNotEmpty()) discardQueue.removeFirst().run()
        assertTrue(discardStore.current().isEmpty())
        assertTrue(SessionTranscriptCodec.decodeStore(discardFile.readText()).isEmpty())
    }

    @Test
    fun `corrupt oversized and foreign-schema files start empty and recover on the next write`() {
        val corrupt = File(tmp.root, "corrupt.json")
        corrupt.writeText("{not json")
        val corruptStore = SessionTranscriptStore(file = corrupt, executor = Executor { it.run() })
        assertTrue(corruptStore.current().isEmpty())
        corruptStore.upsert(chain("fresh"))
        assertEquals(listOf("fresh"), SessionTranscriptCodec.decodeStore(corrupt.readText()).map { it.chainId })

        val oversized = File(tmp.root, "oversized.json")
        oversized.writeBytes(ByteArray((SessionTranscriptStore.MAX_FILE_BYTES + 1).toInt()) { 65 })
        val oversizedStore = SessionTranscriptStore(file = oversized, executor = Executor { it.run() })
        assertTrue(oversizedStore.current().isEmpty())
        oversizedStore.upsert(chain("fresh"))
        assertTrue(oversized.length() <= SessionTranscriptStore.MAX_FILE_BYTES)
        assertEquals(listOf("fresh"), SessionTranscriptCodec.decodeStore(oversized.readText()).map { it.chainId })

        val foreign = File(tmp.root, "foreign.json")
        foreign.writeText(
            JSONObject().put("schemaVersion", 99)
                .put("chains", org.json.JSONArray().put(SessionTranscriptCodec.toJson(chain("old"))))
                .toString(),
        )
        val foreignStore = SessionTranscriptStore(file = foreign, executor = Executor { it.run() })
        assertTrue(foreignStore.current().isEmpty())
    }

    @Test
    fun `queued writes coalesce into one write of the latest snapshot`() {
        val file = File(tmp.root, SessionTranscriptStore.FILE_NAME)
        val queue = ArrayDeque<Runnable>()
        val store = SessionTranscriptStore(file = file, executor = Executor { runnable -> queue.add(runnable) })
        while (queue.isNotEmpty()) queue.removeFirst().run()

        store.upsert(chain("a"))
        store.upsert(chain("b"))
        store.upsert(chain("c"))
        assertEquals(1, queue.size)
        assertFalse(file.exists())

        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("c", "b", "a"), SessionTranscriptCodec.decodeStore(file.readText()).map { it.chainId })
        assertFalse(File(tmp.root, SessionTranscriptStore.FILE_NAME + ".tmp").exists())
    }

    @Test
    fun `load merges disk chains behind chains recorded before the read finished`() {
        val file = File(tmp.root, SessionTranscriptStore.FILE_NAME)
        file.writeText(SessionTranscriptCodec.encodeStore(listOf(chain("stored-old", ended = 1111L), chain("stored"))))

        val queue = ArrayDeque<Runnable>()
        val store = SessionTranscriptStore(file = file, executor = Executor { runnable -> queue.add(runnable) })
        store.upsert(chain("fresh"))
        store.upsert(chain("stored-old", ended = 2222L))
        assertEquals(listOf("stored-old", "fresh"), store.current().map { it.chainId })

        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("stored-old", "fresh", "stored"), store.current().map { it.chainId })
        assertEquals(2222L, store.getChain("stored-old")?.endedWallMs)
        assertEquals(
            listOf("stored-old", "fresh", "stored"),
            SessionTranscriptCodec.decodeStore(file.readText()).map { it.chainId },
        )
    }

    @Test
    fun `export writes the timestamped shape and suffixes collisions in the same second`() {
        val downloads = tmp.newFolder("downloads")
        val store = SessionTranscriptStore(
            file = File(tmp.root, SessionTranscriptStore.FILE_NAME),
            executor = Executor { it.run() },
            downloadsDir = { downloads },
            wallClock = { 1_700_000_000_000L },
        )
        store.upsert(chain("a"))

        val first = store.export()
        assertTrue(first is SessionTranscriptExport.Exported)
        val firstPath = (first as SessionTranscriptExport.Exported).path
        val firstFile = File(firstPath)
        assertTrue(firstFile.name.matches(EXPORT_NAME))
        assertEquals(firstFile.readBytes().size, first.bytes)

        val second = store.export()
        val secondFile = File((second as SessionTranscriptExport.Exported).path)
        assertTrue(secondFile.name.endsWith("_2.json"))

        store.upsert(chain("a", ended = 7777L))
        val third = store.export()
        val thirdFile = File((third as SessionTranscriptExport.Exported).path)
        assertTrue(thirdFile.name.endsWith("_3.json"))
        assertEquals(7777L, SessionTranscriptCodec.decode(thirdFile.readText())?.endedWallMs)
        assertEquals(2000L, SessionTranscriptCodec.decode(firstFile.readText())?.endedWallMs)
    }

    @Test
    fun `exported JSON carries the stored sanitized chain and no raw personal data`() {
        val downloads = tmp.newFolder("downloads")
        val store = SessionTranscriptStore(
            file = File(tmp.root, SessionTranscriptStore.FILE_NAME),
            executor = Executor { it.run() },
            downloadsDir = { downloads },
            wallClock = { 1_700_000_000_000L },
        )
        val raw = "bel 06 12345678, address: Kerkstraat 12, Amsterdam"
        val stored = chain("a").copy(
            turns = listOf(
                TranscriptTurn(
                    turnId = "1",
                    origin = TurnOrigin.VOICE,
                    input = TranscriptInput(text = SessionTranscriptSanitizer.maskPersonalData(raw)),
                ),
            ),
        )
        store.upsert(stored)

        val result = store.export("a") as SessionTranscriptExport.Exported
        val exportedText = File(result.path).readText()
        assertFalse(exportedText.contains("12345678"))
        assertFalse(exportedText.contains("Kerkstraat"))
        assertTrue(exportedText.contains("<phone>"))
        assertEquals(stored, SessionTranscriptCodec.decode(exportedText))
    }

    @Test
    fun `export fails cleanly without a chain or a usable downloads directory`() {
        val downloads = tmp.newFolder("downloads")
        val store = SessionTranscriptStore(
            file = File(tmp.root, SessionTranscriptStore.FILE_NAME),
            executor = Executor { it.run() },
            downloadsDir = { downloads },
            wallClock = { 1_700_000_000_000L },
        )
        val noChain = store.export()
        assertTrue(noChain is SessionTranscriptExport.Failed)
        assertTrue((noChain as SessionTranscriptExport.Failed).reason.contains("no transcript"))
        assertTrue(store.export("missing") is SessionTranscriptExport.Failed)

        val blocker = File(tmp.root, "not-a-directory").apply { writeText("x") }
        val blockedStore = SessionTranscriptStore(
            file = null,
            executor = Executor { it.run() },
            downloadsDir = { blocker },
            wallClock = { 1_700_000_000_000L },
        )
        assertTrue(blockedStore.export() is SessionTranscriptExport.Failed)
        blockedStore.upsert(chain("a"))
        val blocked = blockedStore.export("a")
        assertTrue(blocked is SessionTranscriptExport.Failed)
        assertEquals("downloads directory unavailable", (blocked as SessionTranscriptExport.Failed).reason)
    }

    @Test
    fun `concurrent exports in the same second never collide on a file name`() {
        val downloads = tmp.newFolder("downloads")
        val store = SessionTranscriptStore(
            file = null,
            executor = Executor { it.run() },
            downloadsDir = { downloads },
            wallClock = { 1_700_000_000_000L },
        )
        store.upsert(chain("a"))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..8).map { pool.submit(Callable { store.export("a") }) }
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertTrue(results.all { it is SessionTranscriptExport.Exported })
            val paths = results.map { (it as SessionTranscriptExport.Exported).path }
            assertEquals(8, paths.distinct().size)
            assertEquals(8, downloads.listFiles()?.size)
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        val EXPORT_NAME = Regex("""bydmate_session_\d{8}_\d{6}(_\d+)?\.json""")
    }
}
