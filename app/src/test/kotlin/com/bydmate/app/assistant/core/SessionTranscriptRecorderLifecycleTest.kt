package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.llm.LlmRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/** Recorder chain lifecycle: provisional chains, merge on turn/bind, compaction, pending bounds. */
class SessionTranscriptRecorderLifecycleTest {

    private fun store(): SessionTranscriptStore =
        SessionTranscriptStore(file = null, executor = Executor { it.run() })

    private fun output(reply: String?): TurnOutput =
        TurnOutput.cancelled(TurnOrigin.VOICE).copy(
            turnId = 42L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = reply,
        )

    private fun capture(sessionId: String, atWallMs: Long = 1500L): LlmRoundCapture =
        LlmRoundCapture(sessionId = sessionId, atWallMs = atWallMs, text = "round text")

    @Test
    fun `unbound successor rounds stay provisional and an abandoned successor leaves a zero-turn chain`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("parent reply"), "sParent", "parent")

        recorder.onRoundCaptured(capture("sSuccessor"))
        recorder.onRoundCaptured(capture("sSuccessor", atWallMs = 1600L))

        val parent = checkNotNull(store.getChain("parent"))
        assertFalse(parent.finalized)
        assertEquals(1, parent.turns.size)
        assertEquals(setOf("parent", "sSuccessor"), store.current().map { it.chainId }.toSet())
        val provisional = checkNotNull(store.getChain("sSuccessor"))
        assertTrue(provisional.turns.isEmpty())
        assertTrue("sSuccessor" in provisional.sessionIds)

        recorder.onDisplayedLine("still parent")
        assertEquals(listOf("still parent"), checkNotNull(store.getChain("parent")).turns.single().tts.displayed)
        assertTrue(checkNotNull(store.getChain("sSuccessor")).turns.isEmpty())

        recorder.onChainClosed("parent")
        assertTrue(checkNotNull(store.getChain("parent")).finalized)
        recorder.onDisplayedLine("after close")
        assertEquals(listOf("still parent"), checkNotNull(store.getChain("parent")).turns.single().tts.displayed)
    }

    @Test
    fun `onTurn with an explicit chain id merges the provisional chain into that chain`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("parent reply"), "sParent", "parent")
        recorder.onRoundCaptured(
            capture("sSuccessor").copy(route = LlmRoute("conn-x", "model-x"), upstream = "provider-x"),
        )
        recorder.onRoundCaptured(capture("sSuccessor", atWallMs = 1600L))

        recorder.onTurn(TurnInput.voice("next"), output("successor reply"), "sSuccessor", "parent")

        assertNull(store.getChain("sSuccessor"))
        val parent = checkNotNull(store.getChain("parent"))
        assertFalse(parent.finalized)
        assertTrue("sParent" in parent.sessionIds)
        assertTrue("sSuccessor" in parent.sessionIds)
        assertEquals(2, parent.turns.size)
        assertEquals("conn-x", parent.transport.route)
        assertEquals("model-x", parent.transport.model)
        assertEquals("provider-x", parent.transport.upstream)
        assertEquals(2, parent.turns.last().rounds.size)
        assertEquals("successor reply", parent.turns.last().llmOutput.text)
    }

    @Test
    fun `onSessionBound to the active chain merges provisional rounds before the turn`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("parent reply"), "sParent", "parent")
        recorder.onRoundCaptured(capture("sSuccessor"))

        recorder.onSessionBound("sSuccessor", "parent")

        assertNull(store.getChain("sSuccessor"))
        val bound = checkNotNull(store.getChain("parent"))
        assertFalse(bound.finalized)
        assertTrue("sSuccessor" in bound.sessionIds)
        assertEquals(1, bound.turns.size)

        recorder.onRoundCaptured(capture("sSuccessor", atWallMs = 1700L))
        recorder.onTurn(TurnInput.voice("next"), output("successor reply"), "sSuccessor", "parent")
        val afterTurn = checkNotNull(store.getChain("parent"))
        assertEquals(2, afterTurn.turns.size)
        assertEquals(2, afterTurn.turns.last().rounds.size)
    }

    @Test
    fun `onSessionBound to a new chain finalizes the parent and stores no empty chain`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("parent reply"), "sParent", "parent")

        recorder.onSessionBound("sNew", "chainNew")
        assertTrue(checkNotNull(store.getChain("parent")).finalized)
        assertNull(store.getChain("chainNew"))

        recorder.onSessionBound("", "chainBlank")
        recorder.onSessionBound("sNew", "")
        assertNull(store.getChain("chainBlank"))

        recorder.onRoundCaptured(capture("sNew"))
        val created = checkNotNull(store.getChain("chainNew"))
        assertEquals(listOf("sNew"), created.sessionIds)
        assertFalse(created.finalized)
    }

    @Test
    fun `compaction keeps the chain and its successor inherits the chain id`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        recorder.onTurn(TurnInput.voice("hi"), output("parent reply"), "sParent", "parent")

        recorder.onCompaction("parent", "digest for 06 12345678", atWallMs = 3000L)
        recorder.onCompaction("", "second digest", atWallMs = 4000L)

        val compacted = checkNotNull(store.getChain("parent"))
        assertFalse(compacted.finalized)
        assertEquals(2, compacted.compactions.size)
        assertFalse(compacted.compactions.first().digest.contains("12345678"))
        assertTrue(compacted.compactions.first().digest.contains("<phone>"))

        recorder.onRoundCaptured(capture("sSuccessor"))
        recorder.onTurn(TurnInput.voice("next"), output("successor reply"), "sSuccessor", "parent")
        val merged = checkNotNull(store.getChain("parent"))
        assertNull(store.getChain("sSuccessor"))
        assertEquals(2, merged.turns.size)
        assertTrue("sSuccessor" in merged.sessionIds)
        assertEquals(2, merged.compactions.size)
    }

    @Test
    fun `pending rounds are capped per session and the least recent session is evicted`() {
        val store = store()
        val recorder = SessionTranscriptRecorder(store, clock = { 5000L })
        repeat(69) { index -> recorder.onRoundCaptured(capture("sCaps", atWallMs = 1000L + index)) }
        recorder.onTurn(TurnInput.voice("hi"), output("reply"), "sCaps", "cCaps")
        assertEquals(64, checkNotNull(store.getChain("cCaps")).turns.single().rounds.size)

        val lruStore = store()
        val lruRecorder = SessionTranscriptRecorder(lruStore, clock = { 5000L })
        (0..8).forEach { index -> lruRecorder.onRoundCaptured(capture("s$index", atWallMs = 1000L + index)) }
        lruRecorder.onTurn(TurnInput.voice("hi"), output("oldest"), "s0", "c0")
        assertTrue(checkNotNull(lruStore.getChain("c0")).turns.single().rounds.isEmpty())

        lruRecorder.onTurn(TurnInput.voice("hi"), output("newest"), "s8", "c8")
        assertEquals(1, checkNotNull(lruStore.getChain("c8")).turns.single().rounds.size)
        assertNotNull(lruStore.getChain("c8"))
    }
}
