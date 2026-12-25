package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.CalendarEventProjection
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.EventItemKind
import com.bydmate.app.assistant.entities.EventStatus
import com.bydmate.app.assistant.entities.ProjectedEvent
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.entities.SelfStatus
import com.bydmate.app.assistant.ports.PhoneAttendee
import com.bydmate.app.assistant.ports.PhoneContact
import com.bydmate.app.assistant.ports.PhoneEvent
import com.bydmate.app.assistant.ports.PhoneEventStatus
import com.bydmate.app.assistant.ports.PhoneItemKind
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.PhoneSelfStatus
import java.time.ZoneId

/**
 * Maps a phone event ([PhoneEvent]) to the event entity `e<n>` of Section 4.4.2.
 *
 * Third-party text (title, place, names, notes) is sanitized here with [ContextSanitizer], so
 * the entity and every model view derived from it carry one-line, capped text. Contact details
 * stay on the head unit: attendee contacts are registered as contact entities with a
 * `link:<contact_id>` lookup key and their numbers; the view shows names and refs only
 * (ADR-018). Emails never arrive from the phone (LP.9).
 */
internal object CalendarEventMapper {
    /** Model-facing tool name recorded in entity provenance. */
    const val TOOL_NAME = "calendar"

    /** Backend name recorded in entity provenance. */
    const val BACKEND = "phone"

    /** The most other attendees carried on one event entity (Section 4.4.2). */
    const val MAX_ATTENDEES = 5

    /** Cap of stored event notes; notes come only with `details:true`. */
    const val MAX_NOTES_CHARS = 500

    /**
     * Builds the entity for [phone] and registers it in [store].
     *
     * [existing] keeps a ref already assigned (the ref a `calendar{ref}` read was asked for);
     * otherwise a stored entity for the same event instance is reused, and a fresh event ref is
     * allocated through [store] when none is stored yet. Attendee contacts are registered as
     * contact entities in the same store.
     */
    fun map(
        phone: PhoneEvent,
        calendarName: String?,
        store: EntityStore,
        turnId: Long,
        existing: EntityRef? = null,
    ): Entity.Event {
        val ref = existing
            ?: findEventRef(store, phone.eventId, phone.beginMs)
            ?: store.allocate(EntityKind.EVENT)
        val mapped = phone.attendees
            .filter { !it.self }
            .take(MAX_ATTENDEES)
            .map { attendee -> mapAttendee(attendee, store, turnId) }
            .filterNotNull()
        return entity(
            phone = phone,
            calendarName = calendarName,
            ref = ref,
            turnId = turnId,
            attendees = mapped,
        )
    }

    /**
     * Projects [phone] at [detailLevel] in [zone] (D-13) through the same mapping as [map] and
     * [CalendarEventProjection], without touching a store: attendee contact refs stay null
     * because the projection carries only names. Read-side filtering (the `calendar` query)
     * uses this view, so a field the projection hides - a `busy` title or place, the title at
     * `time and place` - is never matched or leaked.
     */
    fun project(
        phone: PhoneEvent,
        detailLevel: CalendarDetailLevel,
        zone: ZoneId,
    ): ProjectedEvent {
        val attendees = phone.attendees
            .filter { !it.self }
            .take(MAX_ATTENDEES)
            .mapNotNull { attendee ->
                attendeeRawName(attendee)?.let { name ->
                    MappedAttendee(
                        attendee = Entity.Attendee(name = ContextSanitizer.name(name)),
                        rawName = name,
                    )
                }
            }
        val event = entity(
            phone = phone,
            calendarName = null,
            ref = EntityRef.of(EntityKind.EVENT, 1),
            turnId = 0L,
            attendees = attendees,
        )
        return CalendarEventProjection.project(event, detailLevel, zone)
    }

    /**
     * The event entity of [phone] with its mapped [attendees]; the organizer contact ref is
     * resolved from the first attendee whose name matches the phone's organizer.
     */
    private fun entity(
        phone: PhoneEvent,
        calendarName: String?,
        ref: EntityRef,
        turnId: Long,
        attendees: List<MappedAttendee>,
    ): Entity.Event {
        val organizer = phone.organizer
        val organizerIsDriver = organizer?.self == true
        return Entity.Event(
            ref = ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance(TOOL_NAME, BACKEND, turnId),
            instanceBeginMs = phone.beginMs,
            eventId = phone.eventId,
            calendarId = phone.calendarId,
            calendar = calendarName?.trim()?.takeIf { it.isNotEmpty() }?.let(ContextSanitizer::name),
            title = ContextSanitizer.title(phone.title),
            startMs = phone.beginMs,
            endMs = phone.endMs,
            allDay = phone.allDay,
            location = phone.location?.trim()?.takeIf { it.isNotEmpty() }?.let(ContextSanitizer::location),
            online = CalendarLeaveByResolver.isOnline(phone.location, phone.online),
            organizerName = organizerName(phone),
            organizerIsDriver = organizerIsDriver,
            organizerContactRef = organizerContactRef(phone, attendees),
            attendees = attendees.map { it.attendee },
            attendeeCount = phone.attendeeCount.coerceAtLeast(attendees.size),
            recurring = phone.recurring,
            alertMin = phone.alertMin,
            status = eventStatus(phone.status),
            kind = if (phone.kind == PhoneItemKind.REMINDER) EventItemKind.REMINDER else EventItemKind.EVENT,
            notes = phone.notes?.trim()?.takeIf { it.isNotEmpty() }?.let { ContextSanitizer.clean(it, MAX_NOTES_CHARS) },
            selfStatus = selfStatus(phone.selfStatus),
            organizerKnown = organizer != null,
        )
    }

    /** The non-driver organizer's sanitized name, or null when the organizer is the driver or unnamed. */
    private fun organizerName(phone: PhoneEvent): String? = phone.organizer
        ?.takeIf { !it.self }
        ?.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(ContextSanitizer::name)

    /**
     * Contact ref of the first mapped attendee whose raw name is the phone's organizer, or
     * null when the organizer is the driver or has no name.
     */
    private fun organizerContactRef(phone: PhoneEvent, mapped: List<MappedAttendee>): EntityRef? {
        val organizer = phone.organizer
        val organizerIsDriver = organizer?.self == true
        return if (organizerIsDriver || organizerName(phone) == null) {
            null
        } else {
            mapped.firstOrNull { it.rawName?.equals(organizer?.name, ignoreCase = true) == true }
                ?.attendee
                ?.contactRef
        }
    }

    /** The stored entity ref of the same event instance, or null when none is in [store]. */
    fun findEventRef(store: EntityStore, eventId: String, instanceBeginMs: Long): EntityRef? =
        store.all()
            .filterIsInstance<Entity.Event>()
            .firstOrNull { it.eventId == eventId && it.instanceBeginMs == instanceBeginMs }
            ?.ref

    private data class MappedAttendee(val attendee: Entity.Attendee, val rawName: String?)

    private fun mapAttendee(
        attendee: PhoneAttendee,
        store: EntityStore,
        turnId: Long,
    ): MappedAttendee? {
        val contact = attendee.contact
        val rawName = attendeeRawName(attendee) ?: return null
        val contactRef = if (contact != null && contact.numbers.isNotEmpty()) {
            registerContact(contact, store, turnId)
        } else {
            null
        }
        return MappedAttendee(
            attendee = Entity.Attendee(name = ContextSanitizer.name(rawName), contactRef = contactRef),
            rawName = rawName,
        )
    }

    /** The attendee's own name, or the linked contact's name when the phone omitted it. */
    private fun attendeeRawName(attendee: PhoneAttendee): String? =
        attendee.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: attendee.contact?.name?.trim()?.takeIf { it.isNotEmpty() }

    private fun registerContact(
        contact: PhoneContact,
        store: EntityStore,
        turnId: Long,
    ): EntityRef? {
        val lookupKey = PhoneLinkContract.contactLookupKey(contact.contactId)
        store.contactByLookupKey(lookupKey)?.let { return it.ref }
        val ref = store.allocate(EntityKind.CONTACT)
        val entity = Entity.Contact(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(TOOL_NAME, BACKEND, turnId),
            name = ContextSanitizer.name(contact.name),
            lookupKey = lookupKey,
            numbers = contact.numbers.map { number -> Entity.ContactNumber(number.kind.wire, number.number) },
        )
        store.put(entity)
        return ref
    }
}

private fun eventStatus(status: PhoneEventStatus): EventStatus = when (status) {
    PhoneEventStatus.CONFIRMED -> EventStatus.CONFIRMED
    PhoneEventStatus.TENTATIVE -> EventStatus.TENTATIVE
    PhoneEventStatus.CANCELLED -> EventStatus.CANCELLED
    PhoneEventStatus.OTHER -> EventStatus.CONFIRMED
}

private fun selfStatus(status: PhoneSelfStatus): SelfStatus = when (status) {
    PhoneSelfStatus.ORGANIZER -> SelfStatus.ORGANIZER
    PhoneSelfStatus.ACCEPTED -> SelfStatus.ACCEPTED
    PhoneSelfStatus.TENTATIVE -> SelfStatus.TENTATIVE
    PhoneSelfStatus.DECLINED -> SelfStatus.DECLINED
    PhoneSelfStatus.INVITED -> SelfStatus.INVITED
    PhoneSelfStatus.NONE -> SelfStatus.NONE
    PhoneSelfStatus.OTHER -> SelfStatus.OTHER
}

/**
 * Content-free instance key of [event] (`<eventId>@<instanceBeginMs>`), recorded as the
 * `sourceRef` of a route started from the event (Section 4.4.4); null when the entity carries
 * no phone event id.
 */
internal fun eventInstanceKey(event: Entity.Event): String? =
    event.eventId?.let { id -> "$id@${event.instanceBeginMs}" }
