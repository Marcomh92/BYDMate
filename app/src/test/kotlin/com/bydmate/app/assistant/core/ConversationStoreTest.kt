package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conversation lifetime: idle expiry, suspension, compaction successors, earlier today (Section 4.14). */
class ConversationStoreTest {

    private fun fixture(): RunnerFixture = RunnerFixture(realTools(FakePorts()))

    private fun putPlace(conversation: Conversation): EntityRef {
        val ref = conversation.entityStore.allocate(EntityKind.PLACE)
        conversation.entityStore.put(
            com.bydmate.app.assistant.entities.Entity.Place(
                ref = ref,
                level = com.bydmate.app.assistant.entities.EntityLevel.DETAIL,
                provenance = Provenance("place_details", "fake", turnId = 1L),
                name = "Albert Heijn Damrak",
                address = "Damrak 70, Amsterdam",
                phone = "+31 20 555 0102",
                openNow = true,
            ),
        )
        return ref
    }

    @Test
    fun `acquire reuses the live conversation inside the idle window`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.advanceAll(9 * 60_000L)
        val again = fixture.store.acquire(fixture.mono.nowMs())
        assertEquals(first.id, again.id)
    }

    @Test
    fun `idle expiry starts a fresh conversation and drops entities`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        putPlace(first)
        fixture.advanceAll(600_001L)

        val fresh = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, fresh.id)
        assertTrue("entities die with the conversation", fresh.entityStore.all().isEmpty())
        assertEquals("p1", fresh.entityStore.allocate(EntityKind.PLACE).value)
    }

    @Test
    fun `idle boundary at exactly the setting does not expire`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.advanceAll(600_000L)
        assertEquals(first.id, fixture.store.acquire(fixture.mono.nowMs()).id)
    }

    @Test
    fun `visible list suspends idle expiry`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        val ref = putPlace(first)
        fixture.screen.showList(
            refs = listOf(ref, EntityRef.of(EntityKind.PLACE, 2)),
            labels = mapOf(ref to "Damrak"),
            title = "Which one?",
        )
        fixture.advanceAll(3_600_000L)

        val still = fixture.store.acquire(fixture.mono.nowMs())
        assertEquals(first.id, still.id)
    }

    private fun showConfirmation(conversation: Conversation, ref: EntityRef) {
        conversation.gate.check(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(ref),
            com.bydmate.app.assistant.safety.GateContext(
                origin = com.bydmate.app.assistant.safety.ActionOrigin.VOICE,
                turnId = 1L,
            ),
        )
        conversation.gate.markShown(
            com.bydmate.app.assistant.safety.SensitiveActionKind.CALL,
            com.bydmate.app.assistant.safety.ActionTarget.Entity(ref),
        )
    }

    @Test
    fun `visible confirmation suspends idle expiry through the gate`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        val ref = putPlace(first)
        // Show the confirmation 8 minutes in: idle expiry would fire at t0+10min, so only the
        // visible confirmation can keep the conversation alive at t0+11min.
        fixture.advanceAll(8 * 60_000L)
        showConfirmation(first, ref)
        fixture.advanceAll(3 * 60_000L)

        assertEquals(first.id, fixture.store.acquire(fixture.mono.nowMs()).id)
    }

    @Test
    fun `stale confirmation no longer suspends idle expiry`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        val ref = putPlace(first)
        showConfirmation(first, ref)
        // 11 minutes later both the idle window and the confirmation freshness window are past.
        fixture.advanceAll(660_000L)

        assertNotEquals(first.id, fixture.store.acquire(fixture.mono.nowMs()).id)
    }

    @Test
    fun `model facing settings change starts a fresh conversation`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.settings.setCardsEnabled(false)

        val fresh = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, fresh.id)
    }

    @Test
    fun `compaction successor shares entities gate and carries the digest`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        val ref = putPlace(first)
        first.append(LlmMessage.User("<context time=\"x\"/>\n<driver>Is it open?</driver>"))
        first.append(LlmMessage.Assistant(content = "Yes, until ten."))
        first.recordMemoryChange("Saved fact m5: Wife: Anna")
        repeat(51) { index -> first.append(LlmMessage.User("filler $index")) }

        val successor = fixture.store.acquire(fixture.mono.nowMs())

        assertNotEquals(first.id, successor.id)
        assertEquals("shared entity store", ref, successor.entityStore.place(ref)?.ref)
        assertEquals(first.entityStore, successor.entityStore)
        assertEquals(first.gate, successor.gate)
        val system1 = (successor.systemMessages[1] as LlmMessage.System).content
        assertTrue(
            "successor System[1] carries the digest: $system1",
            system1.contains("CONVERSATION SO FAR"),
        )
        assertTrue(system1.contains("Saved fact m5: Wife: Anna"))
        assertEquals("turn counter carries across compaction", 1L, successor.allocateTurnId())
    }

    @Test
    fun `idle expiry records an earlier today digest when enabled`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        first.append(LlmMessage.User("<context time=\"x\"/>\n<driver>Is the shop open?</driver>"))
        first.append(LlmMessage.Assistant(content = "Yes, until ten."))
        fixture.advanceAll(600_001L)

        fixture.store.acquire(fixture.mono.nowMs())

        val earlier = EarlierTodayStore(fixture.prefs, clock = { fixture.wall.nowMs() }, timeZone = RunnerFixture.UTC)
        assertEquals(1, earlier.entries(fixture.wall.nowMs()).size)
        assertTrue(earlier.promptBlock(fixture.wall.nowMs()).contains("Is the shop open?"))
    }

    @Test
    fun `idle expiry records no earlier today digest when disabled`() {
        val fixture = fixture()
        fixture.settings.setEarlierTodayEnabled(false)
        val first = fixture.store.acquire(fixture.mono.nowMs())
        first.append(LlmMessage.User("<context time=\"x\"/>\n<driver>Is the shop open?</driver>"))
        first.append(LlmMessage.Assistant(content = "Yes, until ten."))
        fixture.advanceAll(600_001L)

        fixture.store.acquire(fixture.mono.nowMs())

        val earlier = EarlierTodayStore(fixture.prefs, clock = { fixture.wall.nowMs() }, timeZone = RunnerFixture.UTC)
        assertTrue("disabled setting records no digest", earlier.entries(fixture.wall.nowMs()).isEmpty())
    }

    @Test
    fun `screen events drain into the live conversation on acquire`() {
        val fixture = fixture()
        val first = fixture.store.acquire(fixture.mono.nowMs())
        fixture.screen.queueEvent("card k1 (list) expired unanswered", atMs = fixture.wall.nowMs())
        fixture.advanceAll(1_000L)

        val again = fixture.store.acquire(fixture.mono.nowMs())

        assertEquals(first.id, again.id)
        assertTrue(again.drainEvents().any { it.text.contains("expired unanswered") })
    }
}
