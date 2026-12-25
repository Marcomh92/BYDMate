package com.bydmate.app.di

import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.testkit.P2Harness
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The production missed-call sink ([AssistantV3CallsModule.provideCallEventSink]) over the real
 * conversation store (CLL-13 / M4): the event and its caller ref are recorded together in the
 * conversation that the next turn uses, with PHONE origin unless told otherwise (D-9, M7), and
 * a calls switch-off drops what is still queued.
 */
class AssistantV3CallsModuleMissedCallTest {

    private val harness = P2Harness()

    private val sink = AssistantV3CallsModule.provideCallEventSink(harness.engine, harness.store)

    /** The announcer's contact: its ref is only a placeholder from a throw-away store. */
    private val caller: Entity.Contact = contact("Anna de Vries", "phone:+31612345678", EntityStore())

    private fun contact(name: String, key: String, store: EntityStore): Entity.Contact = Entity.Contact(
        ref = store.allocate(EntityKind.CONTACT),
        level = EntityLevel.DETAIL,
        provenance = Provenance("call_history", "link", 0L),
        name = name,
        lookupKey = key,
        numbers = listOf(Entity.ContactNumber(label = null, number = "+31612345678")),
    )

    @After
    fun tearDown() {
        harness.close()
    }

    /** Takes the queued missed-call events of [conversation]. */
    private fun missedEvents(conversation: Conversation): List<ConversationEvent> =
        conversation.drainEvents().filter { it.text.startsWith("missed call") }

    /** The event must name the ref under which [conversation] can resolve the caller. */
    private fun assertResolves(conversation: Conversation, event: ConversationEvent) {
        val stored = conversation.entityStore.contactByLookupKey("phone:+31612345678")!!
        assertEquals("missed call from Anna de Vries (${stored.ref.value})", event.text)
        assertEquals(stored, conversation.entityStore.get(stored.ref))
    }

    @Test
    fun `a missed call takes a free ref of the live conversation`() {
        // The live conversation already holds another contact under the placeholder's ref.
        val live = harness.conversation()
        live.entityStore.put(contact("Jan Bakker", "phone:+31600000000", live.entityStore))

        sink.recordMissedCall("missed call from Anna de Vries (c1)", caller)
        val next = harness.conversation()
        val event = missedEvents(next).single()

        assertEquals(ContentOrigin.PHONE, event.origin)
        assertResolves(next, event)
        val jan = next.entityStore.contactByLookupKey("phone:+31600000000")!!
        assertTrue("Anna may not share Jan's ref", !event.text.contains("(${jan.ref.value})"))
    }

    @Test
    fun `a missed call after the conversation idled out lands in the new conversation`() {
        val expired = harness.conversation()
        harness.advance((harness.settings.idleMinutes() + 1) * 60_000L)

        sink.recordMissedCall("missed call from Anna de Vries (c1)", caller, ContentOrigin.PHONE)
        val next = harness.conversation()

        assertNotSame(expired, next)
        assertResolves(next, missedEvents(next).single())
    }

    @Test
    fun `an explicit origin is preserved`() {
        sink.recordMissedCall("missed call from Anna de Vries (c1)", caller, ContentOrigin.THIRD_PARTY)

        assertEquals(ContentOrigin.THIRD_PARTY, missedEvents(harness.conversation()).single().origin)
    }

    @Test
    fun `dropPending withdraws the queued missed call`() {
        sink.recordMissedCall("missed call from Anna de Vries (c1)", caller)

        sink.dropPending()

        assertTrue(missedEvents(harness.conversation()).isEmpty())
    }
}
