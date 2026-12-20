package com.bydmate.app.assistant.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 (Sections 4.8/4.9/4.10, AV-04): the spoken-presentation recorders of [PresentationLog] and
 * the gate consequences of what they record.
 *
 * Adversary angles: a name that only matches inside a longer word must never count, a `multiple`
 * option the reply does not name must never count, and a presentation in the current turn must
 * never satisfy the gate — each of those would let a sensitive action run on an entity the
 * driver was never actually presented with.
 */
class PresentationLogB4Test {

    private fun ref(kind: EntityKind, id: Int): EntityRef = EntityRef.of(kind, id)

    @Test
    fun `recordReplyListItems records only options named in the reply in input order`() {
        val log = PresentationLog { 1_000L }
        val deVries = ref(EntityKind.CONTACT, 1)
        val bakker = ref(EntityKind.CONTACT, 2)
        val smit = ref(EntityKind.CONTACT, 3)

        val recorded = log.recordReplyListItems(
            matches = listOf(
                LookupMatch(smit, "Jan Smit"),
                LookupMatch(deVries, "Jan de Vries"),
                LookupMatch(bakker, "Jan Bakker"),
            ),
            replyText = "Jan de Vries or Jan Bakker?",
            turnId = 5L,
        )

        assertEquals(listOf(deVries, bakker), recorded)
        assertEquals(PresentationHow.LIST_ITEM, log.latest(deVries)?.how)
        assertEquals(5L, log.latest(deVries)?.turnId)
        assertEquals(PresentationHow.LIST_ITEM, log.latest(bakker)?.how)
        assertNull("an unnamed option is not presented", log.latest(smit))
    }

    @Test
    fun `recordReplyListItems requires a whole-name match bounded by non letters and digits`() {
        val log = PresentationLog { 1_000L }
        val anna = ref(EntityKind.CONTACT, 1)
        val jan = ref(EntityKind.CONTACT, 2)

        assertTrue(
            "Annabelle must not present Anna",
            log.recordReplyListItems(
                listOf(LookupMatch(anna, "Anna"), LookupMatch(jan, "Jan")),
                replyText = "Annabelle and Janitor are both here.",
                turnId = 1L,
            ).isEmpty(),
        )
        assertTrue(
            "a letter before the name must not present Anna either (no deAnna, no BAnna)",
            log.recordReplyListItems(
                listOf(LookupMatch(anna, "Anna")),
                replyText = "deAnna and BAnna are not her.",
                turnId = 1L,
            ).isEmpty(),
        )
        assertTrue(
            "a digit on either side must not present Anna (Anna2, 2Anna)",
            log.recordReplyListItems(
                listOf(LookupMatch(anna, "Anna")),
                replyText = "Anna2 and 2Anna are codes, not her.",
                turnId = 1L,
            ).isEmpty(),
        )
        assertNull(log.latest(anna))
        assertNull(log.latest(jan))

        assertEquals(
            listOf(anna),
            log.recordReplyListItems(
                listOf(LookupMatch(anna, "Anna")),
                replyText = "(Anna) is her name.",
                turnId = 2L,
            ),
        )
    }

    @Test
    fun `recordReplyListItems matches case-insensitively with whitespace normalized`() {
        val log = PresentationLog { 1_000L }
        val anna = ref(EntityKind.CONTACT, 1)

        val recorded = log.recordReplyListItems(
            listOf(LookupMatch(anna, "  Anna   de  Vries ")),
            replyText = "calling anna\nde\tvries now",
            turnId = 1L,
        )

        assertEquals(listOf(anna), recorded)
    }

    @Test
    fun `recordReply for an absent name records nothing and a blank name never matches`() {
        val log = PresentationLog { 1_000L }
        val ref = ref(EntityKind.PLACE, 1)

        assertNull(
            log.recordReply(
                LookupPresentation.Found(ref, "Albert Heijn Damrak"),
                replyText = "It closes at ten.",
                turnId = 1L,
            ),
        )
        assertNull(
            log.recordReply(
                LookupPresentation.Found(ref, "   "),
                replyText = "It closes at ten.",
                turnId = 1L,
            ),
        )
        assertTrue(log.all().isEmpty())
    }

    @Test
    fun `spoken single and spoken list items satisfy the gate only from an earlier turn`() {
        val now = 100_000L
        val log = PresentationLog { now }
        val place = ref(EntityKind.PLACE, 1)
        val bakker = ref(EntityKind.CONTACT, 2)
        log.recordReply(LookupPresentation.Found(place, "Albert Heijn Damrak"), "Albert Heijn Damrak is open.", turnId = 1L)
        log.recordReplyListItems(listOf(LookupMatch(bakker, "Jan Bakker")), "Jan Bakker?", turnId = 1L)

        assertFalse("the presenting turn itself never counts", log.wasPresented(place, currentTurnId = 1L, nowMs = now))
        assertFalse("the presenting turn itself never counts", log.wasPresented(bakker, currentTurnId = 1L, nowMs = now))
        assertTrue("a later turn may use the spoken single", log.wasPresented(place, currentTurnId = 2L, nowMs = now))
        assertTrue("a later turn may use the spoken list item", log.wasPresented(bakker, currentTurnId = 2L, nowMs = now))
        assertFalse(
            "past the ten-minute window the spoken single no longer counts",
            log.wasPresented(place, currentTurnId = 2L, nowMs = now + PresentationLog.PRESENTED_WINDOW_MS + 1),
        )
    }

    @Test
    fun `a pick records PICKED at the pick turn and satisfies the gate from the next turn`() {
        val now = 50_000L
        val log = PresentationLog { now }
        val ref = ref(EntityKind.CONTACT, 2)
        log.recordPick(ref, turnId = 2L)

        val picked = log.presentations(ref).single { it.how == PresentationHow.PICKED }
        assertEquals(2L, picked.turnId)
        assertFalse("the pick turn itself does not count its own pick", log.wasPresented(ref, currentTurnId = 2L, nowMs = now))
        assertTrue(log.wasPresented(ref, currentTurnId = 3L, nowMs = now))
    }
}
