package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.llm.LlmToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic compaction digests (Section 4.14): exchanges, refs, open items, memory deltas. */
class CompactorTest {

    private fun fixtureWithConversation(): RunnerFixture {
        val fixture = RunnerFixture(realTools(FakePorts()))
        fixture.store.acquire(fixture.mono.nowMs())
        return fixture
    }

    private fun user(driverText: String) =
        LlmMessage.User("<context time=\"x\"/>\n<driver>$driverText</driver>")

    @Test
    fun `digest keeps the final answer when show_card text rides with the note`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        val ref = conversation.entityStore.allocate(EntityKind.PLACE)
        conversation.entityStore.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake", turnId = 1L),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = "+31 20 555 0102",
                openNow = true,
            ),
        )
        conversation.presentationLog.recordCard(ref, turnId = 1L, atMs = 1_000L)
        conversation.append(
            listOf(
                user("Is the Albert Heijn on Damrak open?"),
                LlmMessage.Assistant(
                    content = "Yes, until ten.",
                    toolCalls = listOf(LlmToolCall("c1", "show_card", """{"ref":"p1"}""")),
                ),
                LlmMessage.Tool("c1", """{"ok":true,"status":"staged","card":"k4"}"""),
                LlmMessage.User(ContextAssembler.TIME_UP_NOTE),
                LlmMessage.Assistant(content = "Yes, until ten, six minutes away.", toolCalls = emptyList()),
            ),
        )

        val digest = Compactor().digest(conversation)

        assertTrue(digest.contains("Is the Albert Heijn on Damrak open?"))
        assertTrue(
            "final reply wins over the lead-in text: $digest",
            digest.contains("six minutes away"),
        )
        assertTrue("refs still known lists the stored place: $digest", digest.contains("p1"))
        assertTrue(digest.contains("Albert Heijn Damrak"))
        assertFalse("the deadline note never becomes the answer", digest.contains("you: \"Time is up"))
    }

    @Test
    fun `digest carries this conversation memory changes`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(listOf(user("My wife is Anna"), LlmMessage.Assistant("Noted.")))
        conversation.recordMemoryChange("Saved fact m5: Wife: Anna")

        val digest = Compactor().digest(conversation)

        assertTrue(digest.contains("Memory changes in this conversation:"))
        assertTrue(digest.contains("Saved fact m5: Wife: Anna"))
    }

    @Test
    fun `digest lists a pending confirmation as an open item`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        val ref = conversation.entityStore.allocate(EntityKind.PLACE)
        conversation.entityStore.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake", turnId = 1L),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = "+31 20 555 0102",
            ),
        )
        conversation.gate.check(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(ref),
            com.bydmate.app.assistant.safety.GateContext(
                origin = com.bydmate.app.assistant.safety.ActionOrigin.VOICE,
                turnId = 1L,
            ),
        )
        conversation.append(listOf(user("call them"), LlmMessage.Assistant("Call Albert Heijn Damrak?")))

        val digest = Compactor().digest(conversation)

        assertTrue(digest.contains("Open items:"))
        assertTrue(digest.contains("confirmation pending for call p1"))
    }

    @Test
    fun `digest of an untouched conversation is empty`() {
        val fixture = fixtureWithConversation()
        assertEquals("", Compactor().digest(fixture.store.current()!!))
    }

    @Test
    fun `compaction triggers past fifty messages or forty kilobytes`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        assertFalse(Compactor().shouldCompact(conversation))
        repeat(50) { index ->
            conversation.append(LlmMessage.User("message $index"))
        }
        assertFalse("exactly fifty messages do not compact yet", Compactor().shouldCompact(conversation))
        conversation.append(LlmMessage.User("message 51"))
        assertTrue(Compactor().shouldCompact(conversation))
    }

    @Test
    fun `compaction triggers on forty kilobytes below the message limit`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(LlmMessage.User("x".repeat(21_000)))
        assertFalse("one 21 KB message stays under the byte limit", Compactor().shouldCompact(conversation))
        conversation.append(LlmMessage.User("x".repeat(21_000)))
        assertTrue(Compactor().shouldCompact(conversation))
    }

    @Test
    fun `exchange clipping bounds a very long answer`() {
        val fixture = fixtureWithConversation()
        val conversation = fixture.store.current()!!
        conversation.append(
            listOf(
                user("tell me everything"),
                LlmMessage.Assistant(content = "word ".repeat(200)),
            ),
        )
        val digest = Compactor().digest(conversation)
        assertTrue(digest.length < 1_200)
        assertTrue(digest.contains("tell me everything"))
    }
}
