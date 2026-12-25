package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1-B chain lifecycle in [ConversationStore] against the real recorder (D1): a fresh
 * conversation opens and binds its own chain, idle expiry and model-facing settings changes
 * close the previous chain and start a fresh one, and a compaction successor inherits the
 * predecessor's chain with a compaction marker on that same, still-open chain.
 */
class ConversationStoreTranscriptTest {

    /** Store wiring with the real recorder bound as its transcript sink. */
    private class Fixture {
        val mono = FakeClock(startMs = 0L)
        val wall = FakeClock(startMs = RunnerFixture.WALL_EPOCH_MS)
        private val prefs = FakeSharedPreferences()
        val settings: AssistantSettings = AssistantSettings(prefs)
        val screen = FakeScreen()
        val transcriptStore = SessionTranscriptStore(file = null, executor = Executor { it.run() })
        val recorder = SessionTranscriptRecorder(transcriptStore, clock = { wall.nowMs() })
        private var conversationCounter = 0
        val assembler = ContextAssembler(
            settings = settings,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            screenState = screen,
            powertrainProvider = { Powertrain.ELECTRIC },
            carPassportProvider = { "" },
            phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, RunnerFixture.UTC),
        )
        val store = ConversationStore(
            settings = settings,
            screenState = screen,
            assembler = assembler,
            earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = RunnerFixture.UTC),
            clock = { mono.nowMs() },
            wallClock = { wall.nowMs() },
            idGenerator = { "conv-${++conversationCounter}" },
            transcript = recorder,
        )

        /** Publishes the bound chain through a round of [sessionId], like a first LLM round. */
        fun publishRound(sessionId: String) {
            val capture = LlmRoundCapture(sessionId = sessionId, atWallMs = wall.nowMs(), text = "round text")
            recorder.onRoundCaptured(capture)
        }
    }

    @Test
    fun `fresh conversation starts a chain named by its own id and binds its rounds there`() {
        val fixture = Fixture()

        val conversation = fixture.store.acquire(fixture.mono.nowMs())
        assertEquals("conv-1", conversation.id)
        assertEquals("a conversation that opens a context starts a fresh chain", conversation.id, conversation.chainId)

        fixture.publishRound(conversation.id)

        val chain = checkNotNull(fixture.transcriptStore.getChain("conv-1"))
        assertEquals(listOf("conv-1"), chain.sessionIds)
        assertFalse(chain.finalized)
    }

    @Test
    fun `acquiring inside the idle window keeps the same conversation and chain`() {
        val fixture = Fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.mono.advance(9 * 60_000L)
        fixture.wall.advance(9 * 60_000L)

        val again = fixture.store.acquire(fixture.mono.nowMs())

        assertEquals(first.id, again.id)
        assertEquals(first.chainId, again.chainId)
    }

    @Test
    fun `idle expiry closes the old chain and the new conversation starts a fresh chain`() {
        val fixture = Fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.publishRound(first.id)
        fixture.mono.advance(600_001L)
        fixture.wall.advance(600_001L)

        val fresh = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, fresh.id)
        assertEquals(fresh.id, fresh.chainId)
        val expired = checkNotNull(fixture.transcriptStore.getChain(first.chainId))
        assertTrue("idle expiry finalizes the previous chain", expired.finalized)
        fixture.publishRound(fresh.id)
        assertEquals(listOf(fresh.id), checkNotNull(fixture.transcriptStore.getChain(fresh.chainId)).sessionIds)
    }

    @Test
    fun `model facing settings change closes the old chain and starts a fresh one`() {
        val fixture = Fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.publishRound(first.id)
        fixture.settings.setCardsEnabled(false)

        val fresh = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, fresh.id)
        assertEquals(fresh.id, fresh.chainId)
        assertTrue(
            "a model-facing change finalizes the previous chain",
            checkNotNull(fixture.transcriptStore.getChain(first.chainId)).finalized,
        )
    }

    @Test
    fun `compaction successor inherits the chain and the marker lands on the still open chain`() {
        val fixture = Fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.publishRound(first.id)
        first.append(LlmMessage.User("<context time=\"x\"/>\n<driver>Is it open?</driver>"))
        first.append(LlmMessage.Assistant(content = "Yes, until ten."))
        repeat(51) { index -> first.append(LlmMessage.User("filler $index")) }

        val successor = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, successor.id)
        assertEquals("compaction keeps the same transcript chain", first.chainId, successor.chainId)
        val compacted = checkNotNull(fixture.transcriptStore.getChain(first.chainId))
        assertFalse("compaction does not finalize the parent chain", compacted.finalized)
        assertEquals(1, compacted.compactions.size)
        assertTrue(
            "the marker carries the compaction digest: ${compacted.compactions.single().digest}",
            compacted.compactions.single().digest.contains("CONVERSATION SO FAR"),
        )

        // The successor was bound to the inherited chain: its first round lands there.
        fixture.publishRound(successor.id)
        val afterRound = checkNotNull(fixture.transcriptStore.getChain(first.chainId))
        assertTrue(first.id in afterRound.sessionIds)
        assertTrue(successor.id in afterRound.sessionIds)
        assertFalse(afterRound.finalized)
        assertEquals(1, afterRound.compactions.size)
    }
}
