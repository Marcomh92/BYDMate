package com.bydmate.app.assistant.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

/**
 * I1 ring protection: when the ten-chain ring overflows, the oldest finalized chain is evicted
 * first so the non-finalized chain still being recorded survives bursts of finished (detached)
 * chains. The all-finalized case keeps the plain newest-ten order, and the protected set is the
 * same in memory, on disk, and after a reload/merge.
 */
class SessionTranscriptRingProtectionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun chain(id: String, finalized: Boolean): SessionTranscript = SessionTranscript(
        chainId = id,
        sessionIds = listOf("session-$id"),
        startedWallMs = 1000L,
        endedWallMs = 2000L,
        finalized = finalized,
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
    fun `publish beyond ten keeps the oldest non-finalized chain and evicts the oldest finalized`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        store.upsert(chain("live", finalized = false))
        (1..10).forEach { index -> store.upsert(chain("finalized-$index", finalized = true)) }

        assertEquals(SessionTranscriptStore.MAX, store.current().size)
        assertEquals(
            listOf("finalized-10", "finalized-9", "finalized-8", "finalized-7", "finalized-6",
                "finalized-5", "finalized-4", "finalized-3", "finalized-2", "live"),
            store.current().map { it.chainId },
        )
        assertFalse("the live chain stays open for recording", checkNotNull(store.getChain("live")).finalized)
        assertNull("the oldest finalized chain made room", store.getChain("finalized-1"))

        store.upsert(chain("finalized-11", finalized = true))

        assertEquals(SessionTranscriptStore.MAX, store.current().size)
        assertEquals(
            listOf("finalized-11", "finalized-10", "finalized-9", "finalized-8", "finalized-7",
                "finalized-6", "finalized-5", "finalized-4", "finalized-3", "live"),
            store.current().map { it.chainId },
        )
        assertNull("the next oldest finalized chain is evicted next", store.getChain("finalized-2"))
    }

    @Test
    fun `all finalized chains keep the plain newest ten in exact order`() {
        val store = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        (0..10).forEach { index -> store.upsert(chain("chain-$index", finalized = true)) }

        assertEquals(
            listOf("chain-10", "chain-9", "chain-8", "chain-7", "chain-6",
                "chain-5", "chain-4", "chain-3", "chain-2", "chain-1"),
            store.current().map { it.chainId },
        )
        assertNull(store.getChain("chain-0"))
    }

    @Test
    fun `disk merge protects a chain recorded before the load finished`() {
        val file = File(tmp.root, SessionTranscriptStore.FILE_NAME)
        file.writeText(
            SessionTranscriptCodec.encodeStore(
                (10 downTo 1).map { index -> chain("finalized-$index", finalized = true) },
            ),
        )
        val queue = ArrayDeque<Runnable>()
        val store = SessionTranscriptStore(file = file, executor = Executor { runnable -> queue.add(runnable) })
        store.upsert(chain("live", finalized = false))

        while (queue.isNotEmpty()) queue.removeFirst().run()

        val expected = listOf("live", "finalized-10", "finalized-9", "finalized-8", "finalized-7",
            "finalized-6", "finalized-5", "finalized-4", "finalized-3", "finalized-2")
        assertEquals(expected, store.current().map { it.chainId })
        assertEquals(
            "the persisted file holds the same protected set",
            expected,
            SessionTranscriptCodec.decodeStore(file.readText()).map { it.chainId },
        )
    }

    @Test
    fun `protected set persists and reloads unchanged`() {
        val file = File(tmp.root, SessionTranscriptStore.FILE_NAME)
        val store = SessionTranscriptStore(file = file, executor = Executor { it.run() })
        store.upsert(chain("live", finalized = false))
        (1..10).forEach { index -> store.upsert(chain("finalized-$index", finalized = true)) }

        val reloaded = SessionTranscriptStore(file = file, executor = Executor { it.run() })

        assertEquals(store.current().map { it.chainId }, reloaded.current().map { it.chainId })
        assertEquals("live", reloaded.current().last().chainId)
        assertFalse(checkNotNull(reloaded.getChain("live")).finalized)
        assertNull(reloaded.getChain("finalized-1"))
    }
}
