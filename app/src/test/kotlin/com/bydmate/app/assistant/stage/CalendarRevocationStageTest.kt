package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeStageSpeech
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-1 calendar revocation at the Stage (W-24 re-review fix 2c): switching phone calendar off
 * withdraws the calendar-derived cards that are on screen or still queued — leave, briefing
 * and running-late cards, event entity/list cards, and calendar-write or running-late
 * confirmation cards — while every other card stays untouched. A visible card hides as
 * CLOSED; a still-pending candidate drops as INTERRUPTED so a confirmation proposal that
 * never rendered is cancelled by the bridge, not left confirmable.
 *
 * Logic verified: `Stage.withdrawCalendarCards` over the shared testkit fakes.
 * Bugs documented: none.
 */
class CalendarRevocationStageTest {

    private class Fixture {
        val mono = FakeClock(startMs = 0L)
        val surface = FakeCardSurface()
        val surfaceEvents: MutableList<SurfaceEvent> = ArrayList()
        val settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()).also {
            it.setVoiceLanguage(VoiceLanguage.EN)
        }
        val stage: Stage = Stage(
            settings = settings,
            speech = FakeStageSpeech(),
            cardSurface = surface,
            scheduler = VirtualStageScheduler(mono),
            clock = mono::nowMs,
            wallClock = mono::nowMs,
            onSurfaceEvent = { event -> surfaceEvents += event },
        )
    }

    private fun calendarCards(): List<Pair<String, CardSpec>> = listOf(
        "leave info card" to InfoCard(id = "leave-card-1", title = "Leave now"),
        "briefing info card" to InfoCard(id = "briefing-card-1", title = "Briefing"),
        "event entity card" to EntityCard(
            id = "k-event",
            subject = EntityCardSubject.EVENT,
            ref = EntityRef.of(EntityKind.EVENT, 1),
            title = "Dentist",
        ),
        "event list card" to ListCard(
            id = "k-list",
            title = "Which event?",
            rows = listOf(ListCardRow.Ref(1, EntityRef.of(EntityKind.EVENT, 1), "Dentist")),
        ),
        "calendar-write confirmation card" to ConfirmationCard(
            id = "k-cal-write",
            title = "Delete the event?",
            buttons = listOf(
                ConfirmationCardButton("Delete", ConfirmationAction.Confirm()),
                ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
            ),
            action = SensitiveActionKind.CALENDAR_WRITE,
            target = ActionTarget.Entity(EntityRef.of(EntityKind.EVENT, 1)),
        ),
        "running-late confirmation card" to ConfirmationCard(
            id = "late-card-1",
            title = "Send the late message?",
            buttons = listOf(
                ConfirmationCardButton("Send", ConfirmationAction.Confirm()),
                ConfirmationCardButton("Cancel", ConfirmationAction.Cancel),
            ),
            action = SensitiveActionKind.MESSAGE_WRITE,
            target = ActionTarget.MessageWrite("sms:+31612345678"),
        ),
    )

    @Test
    fun `withdrawCalendarCards hides every calendar-derived visible card`() {
        for ((name, card) in calendarCards()) {
            val f = Fixture()
            assertTrue("$name: the held card is shown", f.stage.showHeldCard(card))
            assertEquals("$name: visible before revocation", card.id, f.stage.visibleCard()?.id)

            f.stage.withdrawCalendarCards()

            assertNull("$name: withdrawn on calendar switch-off", f.stage.visibleCard())
            assertEquals(
                "$name: the surface was told to hide it",
                listOf(card.id),
                f.surface.hidden.map { it.first },
            )
            assertEquals(
                "$name: one Hidden event",
                listOf(card.id),
                f.surfaceEvents.filterIsInstance<SurfaceEvent.Hidden>().map { it.cardId },
            )
        }
    }

    @Test
    fun `withdrawCalendarCards drops a pending calendar card as interrupted`() {
        val f = Fixture()
        f.surface.deferAttach = true
        val card = InfoCard(id = "leave-card-pending", title = "Leave now")
        assertTrue("the held card is accepted as pending", f.stage.showHeldCard(card))
        assertNull("nothing is visible while the attach is deferred", f.stage.visibleCard())

        f.stage.withdrawCalendarCards()

        val dropped = f.surfaceEvents.filterIsInstance<SurfaceEvent.Dropped>()
        assertEquals(listOf(card.id), dropped.map { it.cardId })
        assertEquals(
            "INTERRUPTED cancels a never-shown confirmation proposal at the bridge",
            SurfaceDropReason.INTERRUPTED,
            dropped.single().reason,
        )
        assertEquals(listOf(card.id), f.surface.hidden.map { it.first })
        assertNull(f.stage.visibleCard())
    }

    @Test
    fun `withdrawCalendarCards leaves a non-calendar card on screen untouched`() {
        val f = Fixture()
        val card = EntityCard(
            id = "k-place",
            subject = EntityCardSubject.PLACE,
            ref = EntityRef.of(EntityKind.PLACE, 1),
            title = "Albert Heijn Damrak",
        )
        assertTrue(f.stage.showHeldCard(card))
        assertEquals(card.id, f.stage.visibleCard()?.id)

        f.stage.withdrawCalendarCards()

        assertEquals("a place card is not calendar content", card.id, f.stage.visibleCard()?.id)
        assertTrue("the surface was never told to hide it", f.surface.hidden.isEmpty())
        assertTrue(
            "no hidden or dropped event for the place card",
            f.surfaceEvents.none { it is SurfaceEvent.Hidden || it is SurfaceEvent.Dropped },
        )
    }
}
