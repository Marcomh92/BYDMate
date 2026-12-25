package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.cards.EntityCardFactory
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Take-over read views: L1 (day on list rows), L4 (notes level) and D12 (all-day end day). */
class CalendarViewTakeoverTest {

    private val zone: ZoneId = ZoneId.systemDefault()

    private fun event(
        number: Int,
        startMs: Long,
        endMs: Long? = null,
        allDay: Boolean = false,
        notes: String? = null,
    ): Entity.Event = Entity.Event(
        ref = EntityRef.of(EntityKind.EVENT, number),
        level = EntityLevel.DETAIL,
        provenance = Provenance(tool = "calendar", backend = "phone", turnId = 1L),
        title = "Tandarts",
        instanceBeginMs = startMs,
        startMs = startMs,
        endMs = endMs,
        allDay = allDay,
        notes = notes,
    )

    private fun noon(day: Int): Long = LocalDateTime.of(2026, 12, day, 12, 0).atZone(zone).toInstant().toEpochMilli()

    private fun rowNames(events: List<Entity.Event>): List<String> {
        val factory = EntityCardFactory()
        val showDay = factory.spansDays(events)
        return events.mapIndexed { index, item ->
            (factory.listRow(index + 1, item, showDay) as ListCardRow.Ref).name
        }
    }

    @Test
    fun `L1 list rows name the day only when the events are on different days`() {
        val twoDays = rowNames(listOf(event(1, noon(22)), event(2, noon(23))))
        assertTrue(twoDays[0], twoDays[0].contains("22"))
        assertTrue(twoDays[1], twoDays[1].contains("23"))

        val oneDay = rowNames(listOf(event(1, noon(22)), event(2, noon(22) + 3_600_000L)))
        assertFalse(oneDay.toString(), oneDay.any { it.contains("22") })
    }

    @Test
    fun `L4 notes are returned at full detail only`() {
        val withNotes = event(1, noon(22), notes = "Tandarts met Jan")

        val full = CalendarEventProjection.project(withNotes, CalendarDetailLevel.FULL, zone, includeNotes = true)
        val timeAndPlace = CalendarEventProjection.project(
            withNotes,
            CalendarDetailLevel.TIME_PLACE,
            zone,
            includeNotes = true,
        )

        assertEquals("Tandarts met Jan", full.notes)
        assertNull(timeAndPlace.notes)
    }

    @Test
    fun `D12 an all-day item from Monday to Wednesday ends on Wednesday in the model view`() {
        fun utcMidnight(day: Int): Long =
            LocalDate.of(2026, 12, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val holiday = event(1, utcMidnight(21), endMs = utcMidnight(24), allDay = true)

        val end = ModelViews.eventView(holiday, CalendarDetailLevel.FULL, includeNotes = false, zone = zone)
            .getString("end")

        assertTrue(end, end.contains("23"))
        assertFalse(end, end.contains("24"))
    }
}
