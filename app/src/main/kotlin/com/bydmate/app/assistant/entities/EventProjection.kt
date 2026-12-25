package com.bydmate.app.assistant.entities

import com.bydmate.app.assistant.core.CalendarDetailLevel
import java.time.ZoneId

/**
 * One calendar event with its calendar's detail level applied (D-13): the single representation
 * every surface renders — `<context next>`, the calendar tools, conflict results, change and
 * delete summaries, the briefing, proactive alerts, navigation labels and cards.
 *
 * [CalendarDetailLevel.FULL] keeps the title, place, people and notes. [CalendarDetailLevel.TIME_PLACE]
 * hides the title and people and keeps the place. [CalendarDetailLevel.BUSY] keeps only the
 * generic [BUSY_LABEL], the ref and the time: every text field is null or empty.
 */
data class ProjectedEvent(
    /** The event entity the projection was built from; its ref and instants resolve through it. */
    val event: Entity.Event,
    val detailLevel: CalendarDetailLevel,
    /** The zone the event's clock times are shown in (the phone's zone, D-4). */
    val zone: ZoneId,
    /** Title to show or speak, or null when the detail level hides it. */
    val title: String?,
    /** Place to show or speak, or null at `busy`, for online events, and when none is set. */
    val location: String?,
    /** True for an online meeting shown with its place: the place is replaced by the online label; false at `busy`. */
    val online: Boolean,
    /** Organizer name when someone other than the driver organized it and the detail allows people. */
    val organizerName: String?,
    /** Listed attendees; empty unless the detail level is [CalendarDetailLevel.FULL]. */
    val attendees: List<Entity.Attendee>,
    /** Notes when they were requested and the detail level is [CalendarDetailLevel.FULL]; null otherwise. */
    val notes: String?,
) {
    /** True when the detail level hides the title. */
    val titleHidden: Boolean get() = title == null

    /** True at [CalendarDetailLevel.BUSY]: only the generic label and the time may be shown. */
    val isBusyOnly: Boolean get() = detailLevel == CalendarDetailLevel.BUSY

    /** True for an invitation organized by someone else (third-party text). */
    val isInvitation: Boolean get() = event.isThirdParty

    /** Title for cards and speech: the real title, or [BUSY_LABEL] when the detail level hides it. */
    fun displayTitle(): String = title ?: BUSY_LABEL

    companion object {
        /** Generic label shown instead of a hidden title (D-13). */
        const val BUSY_LABEL = "Busy"
    }
}

/** Applies a calendar's detail level once (D-13). */
object CalendarEventProjection {
    /**
     * Projects [event] for [detailLevel] with clock times in [zone].
     *
     * At `busy` only the generic label and the time remain: [ProjectedEvent.online] is false
     * and every text field except the generic title is null or empty. [includeNotes] keeps the
     * event notes only at `full`, because free text can name the title and people the other
     * levels hide; notes are third-party text and stay untrusted.
     */
    fun project(
        event: Entity.Event,
        detailLevel: CalendarDetailLevel,
        zone: ZoneId,
        includeNotes: Boolean = false,
    ): ProjectedEvent {
        val full = detailLevel == CalendarDetailLevel.FULL
        val busy = detailLevel == CalendarDetailLevel.BUSY
        val location = if (busy || event.online) {
            null
        } else {
            event.location?.trim()?.takeIf { it.isNotEmpty() }
        }
        val organizer = if (full && !event.organizerIsDriver) {
            event.organizerName?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return ProjectedEvent(
            event = event,
            detailLevel = detailLevel,
            zone = zone,
            title = if (full) event.title else null,
            location = location,
            online = !busy && event.online,
            organizerName = organizer,
            attendees = if (full) event.attendees.take(ModelViews.MAX_EVENT_ATTENDEES) else emptyList(),
            notes = if (full && includeNotes) event.notes?.trim()?.takeIf { it.isNotEmpty() } else null,
        )
    }
}
