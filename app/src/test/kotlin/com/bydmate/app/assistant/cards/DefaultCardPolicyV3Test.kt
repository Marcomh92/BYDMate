package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.tools.ToolOrigin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8-U4/H3: [DefaultCardPolicy] selection for the v3 link lookups (`events`, `calls`,
 * `messages`, `reminders`, `saved` reminder, `text` thread) and SYSTEM-turn suppression
 * (plan Sections 4.10 item 1, 4.12; P8-U1 acceptance). Buttons are asserted as typed
 * [CardAction]s, not stringified.
 */
class DefaultCardPolicyV3Test {

    private val now: Long = 1_785_000_000_000L

    private fun event(num: Int, title: String = "Dentist") = Entity.Event(
        ref = EntityRef.of(EntityKind.EVENT, num),
        level = EntityLevel.DETAIL,
        provenance = Provenance("calendar", "phone", 1L),
        instanceBeginMs = now,
        title = title,
        startMs = now + 3_600_000L,
        location = "Clinic",
        organizerName = "Anna Boss",
        organizerIsDriver = false,
        organizerContactRef = EntityRef.of(EntityKind.CONTACT, 1),
        lat = 52.0,
        lon = 5.0,
    )

    private fun thread(num: Int, sender: String = "Anna") = Entity.Thread(
        ref = EntityRef.of(EntityKind.THREAD, num),
        level = EntityLevel.SUMMARY,
        provenance = Provenance("messages", "phone", 1L),
        sender = sender,
        app = "WhatsApp",
        unreadCount = 2,
        lastAtMs = now,
    )

    private fun reminder(num: Int) = Entity.Reminder(
        ref = EntityRef.of(EntityKind.REMINDER, num),
        level = EntityLevel.SUMMARY,
        provenance = Provenance("reminders", "phone", 1L),
        text = "Call plumber",
        trigger = "at place",
    )

    private fun storeOf(vararg entities: Entity): EntityStore =
        EntityStore().apply { entities.forEach { put(it) } }

    private fun stager(): CardStager = CardStager().apply { startTurn() }

    private fun input(
        origin: ToolOrigin = ToolOrigin.VOICE,
        event: TurnToolEvent,
    ) = DefaultCardInput(origin = origin, cardsEnabled = true, events = listOf(event))

    private fun refsOf(card: CardSpec?): List<String> =
        (card as? ListCard)?.rows?.mapNotNull { (it as? ListCardRow.Ref)?.ref?.value } ?: emptyList()

    @Test
    fun `calendar events result yields an agenda list of the stored events`() = runTest {
        val store = storeOf(event(1), event(2, "Lunch"))
        val lookup = TurnToolEvent(
            "calendar",
            ok = true,
            status = "events",
            resultJson = """{"ok":true,"status":"events","events":[{"ref":"e1"},{"ref":"e2"}]}""",
        )

        val card = DefaultCardPolicy().cardFor(input(event = lookup), store, stager())

        assertTrue("expected a list card, got $card", card is ListCard)
        assertEquals(listOf("e1", "e2"), refsOf(card))
    }

    @Test
    fun `messages result yields a thread list and reminders result a reminder list`() = runTest {
        val policy = DefaultCardPolicy()
        val threadsCard = policy.cardFor(
            input(
                event = TurnToolEvent(
                    "messages",
                    ok = true,
                    status = "messages",
                    resultJson = """{"ok":true,"status":"messages","chats":[{"ref":"t1"},{"ref":"t2"}]}""",
                ),
            ),
            storeOf(thread(1), thread(2, "Jan")),
            stager(),
        )
        assertEquals(listOf("t1", "t2"), refsOf(threadsCard))

        val remindersCard = policy.cardFor(
            input(
                event = TurnToolEvent(
                    "reminders",
                    ok = true,
                    status = "reminders",
                    resultJson = """{"ok":true,"status":"reminders","reminders":[{"ref":"r1"},{"ref":"r2"}]}""",
                ),
            ),
            storeOf(reminder(1), reminder(2)),
            stager(),
        )
        assertEquals(listOf("r1", "r2"), refsOf(remindersCard))
    }

    @Test
    fun `call history result yields a call-log list with the caller names`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "call_history",
                    ok = true,
                    status = "calls",
                    resultJson = """{"ok":true,"status":"calls","calls":[""" +
                        """{"ref":"c1","name":"Anna","type":"missed","at":"14:05","count":2},""" +
                        """{"ref":"c2","name":"Jan","type":"outgoing","at":"13:40","count":1}]}""",
                ),
            ),
            EntityStore(),
            stager(),
        )

        assertTrue("expected a list card, got $card", card is ListCard)
        assertEquals(listOf("Anna", "Jan"), (card as ListCard).rows.map { it.label })
    }

    @Test
    fun `a single-row link list falls through to no card`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "calendar",
                    ok = true,
                    status = "events",
                    resultJson = """{"ok":true,"status":"events","events":[{"ref":"e1"}]}""",
                ),
            ),
            storeOf(event(1)),
            stager(),
        )

        assertNull("a list needs at least two rows to validate", card)
    }

    @Test
    fun `found event yields its entity card with typed navigate and call buttons`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "calendar",
                    ok = true,
                    status = "found",
                    resultJson = """{"ok":true,"status":"found","ref":"e1"}""",
                ),
            ),
            storeOf(event(1)),
            stager(),
        ) as? EntityCard

        assertTrue("expected an entity card, got $card", card != null)
        assertEquals(EntityCardSubject.EVENT, card!!.subject)
        assertEquals(
            listOf(
                CardAction.Navigate(EntityRef.of(EntityKind.EVENT, 1)),
                CardAction.Call(EntityRef.of(EntityKind.CONTACT, 1)),
            ),
            card.buttons.map { it.action },
        )
        assertTrue(card.buttons.first().primary)
    }

    @Test
    fun `saved reminder yields the reminder card with a typed cancel button`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "reminders",
                    ok = true,
                    status = "saved",
                    resultJson = """{"ok":true,"status":"saved","ref":"r1"}""",
                ),
            ),
            storeOf(reminder(1)),
            stager(),
        ) as? EntityCard

        assertTrue("expected an entity card, got $card", card != null)
        assertEquals(EntityCardSubject.REMINDER, card!!.subject)
        assertEquals(
            listOf(CardAction.Reminder(EntityRef.of(EntityKind.REMINDER, 1), ReminderAction.CANCEL)),
            card.buttons.map { it.action },
        )
    }

    @Test
    fun `message text result yields the thread info card with play and reply say-buttons`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "messages",
                    ok = true,
                    status = "text",
                    resultJson = """{"ok":true,"status":"text","ref":"t1"}""",
                ),
            ),
            storeOf(thread(1)),
            stager(),
        ) as? InfoCard

        assertTrue("expected an info card, got $card", card != null)
        assertEquals("Anna", card!!.title)
        assertEquals(
            listOf("Play the message from Anna", "Reply to Anna"),
            card.buttons.map { it.say },
        )
    }

    @Test
    fun `read aloud yields no default card beside the message card`() = runTest {
        val card = DefaultCardPolicy().cardFor(
            input(
                event = TurnToolEvent(
                    "messages",
                    ok = true,
                    status = "read_aloud",
                    resultJson = """{"ok":true,"status":"read_aloud","ref":"t1"}""",
                ),
            ),
            storeOf(thread(1)),
            stager(),
        )

        assertEquals(null, card)
    }

    @Test
    fun `system turns never get a default card for any v3 lookup`() = runTest {
        val policy = DefaultCardPolicy()
        val store = storeOf(event(1), event(2, "Lunch"), thread(1), reminder(1))
        val lookups = listOf(
            TurnToolEvent(
                "calendar",
                ok = true,
                status = "events",
                resultJson = """{"events":[{"ref":"e1"},{"ref":"e2"}]}""",
            ),
            TurnToolEvent(
                "messages",
                ok = true,
                status = "text",
                resultJson = """{"ref":"t1"}""",
            ),
            TurnToolEvent(
                "reminders",
                ok = true,
                status = "saved",
                resultJson = """{"ref":"r1"}""",
            ),
            TurnToolEvent(
                "calendar",
                ok = true,
                status = "found",
                resultJson = """{"ref":"e1"}""",
            ),
        )

        for (lookup in lookups) {
            assertNull(
                "SYSTEM turn must not get a default card for ${lookup.toolName}/${lookup.status}",
                policy.cardFor(input(origin = ToolOrigin.SYSTEM, event = lookup), store, stager()),
            )
            assertNull(
                "AUTOMATION turn must not get a default card for ${lookup.toolName}/${lookup.status}",
                policy.cardFor(input(origin = ToolOrigin.AUTOMATION, event = lookup), store, stager()),
            )
            assertTrue(
                "VOICE control must get a card for ${lookup.toolName}/${lookup.status}",
                policy.cardFor(input(event = lookup), store, stager()) != null,
            )
        }
    }
}
