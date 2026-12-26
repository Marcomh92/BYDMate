package com.bydmate.app.phonelink

/*
 * Domain models the phonelink layer exposes to the assistant capability units (plan section
 * 4.3.5). They carry phone content in memory only (AV-16) and deliberately hide the protocol
 * wire types and LinkRpc.
 */

// --- Messages (LP.9 messages.*, LP.6 messages.posted / messages.removed) ---

/** What the media of a message is (LP.9 `media.kind`). */
enum class PhoneMediaKind {
    IMAGE,
    AUDIO,

    /** Any other or unknown kind. */
    OTHER,
}

/**
 * The picture or recording a message carries. It says that there is media, not that its bytes are
 * available: fetch them with [LinkMessagesSource.media].
 */
data class PhoneMedia(
    val mediaId: String,
    val kind: PhoneMediaKind,
    val mime: String? = null,
    val durationMs: Long? = null,
)

/** One message inside a thread; [media] isn't part of the message's identity (LP.9). */
data class PhoneMessage(
    val tsMs: Long,
    val from: String,
    val text: String,
    val truncated: Boolean = false,
    val media: PhoneMedia? = null,
)

/** The known sender of a one-to-one thread. */
data class PhoneMessageSender(
    val name: String? = null,
    val number: String? = null,
    val e164: String? = null,
)

/** A conversation notified on the phone (LP.9 Thread object). */
data class PhoneMessageThread(
    val threadId: String,
    val app: String,
    val appLabel: String,
    val group: Boolean,
    val title: String,
    val messages: List<PhoneMessage>,
    val canReply: Boolean,
    val canMarkRead: Boolean,
    val sender: PhoneMessageSender? = null,
)

/** Why a thread's notification left the phone (LP.9 `messages.removed`). */
enum class PhoneRemovedReason(val wire: String) {
    READ("read"),
    DISMISSED("dismissed"),
    REPLIED("replied"),
    OTHER("other"),
}

/** A `messages.removed` push. */
data class PhoneMessagesRemoved(val threadId: String, val reason: PhoneRemovedReason)

/** Result status of `messages.reply` (LP.9). */
enum class PhoneSendStatus(val wire: String) {
    /** The phone handed the text to the messaging app. */
    SENT("sent"),

    /** The text was handed to the radio without confirmation (SMS partial result). */
    SUBMITTED("submitted"),

    /** A status a newer phone app added that this car doesn't know. */
    OTHER("other"),
}

/** How a route reaches the person (LP.9 `messages.routes`). */
enum class PhoneRouteKind(val wire: String) {
    /** An active notification with a reply action. */
    ACTIVE("active"),

    /** A saved reply link. */
    SAVED("saved"),

    /** A value added by a newer phone app. */
    OTHER("other"),
}

/** What a route matched on (LP.9 `messages.routes`). */
enum class PhoneRouteMatch(val wire: String) {
    NUMBER("number"),
    NAME("name"),
    OTHER("other"),
}

/** One way to reach a person through the phone's messaging apps. */
data class PhoneRoute(
    val threadId: String,
    val app: String,
    val appLabel: String,
    val kind: PhoneRouteKind,
    val match: PhoneRouteMatch,
    val ageMin: Int,
)

/** One messaging app the phone knows, for the car's settings (LP.9 `messages.apps`). */
data class PhoneMessageApp(
    val app: String,
    val appLabel: String,
    val installed: Boolean,
    val allowed: Boolean,
)

// --- Contacts (LP.9 contacts.lookup) ---

/** Kind of a contact number (LP.9). */
enum class PhoneNumberKind(val wire: String) {
    MOBILE("mobile"),
    HOME("home"),
    WORK("work"),
    OTHER("other"),
}

/** A phone number of a contact or attendee. */
data class PhoneContactNumber(
    val number: String,
    val kind: PhoneNumberKind,
    val primary: Boolean,
    val e164: String? = null,
)

/**
 * A contact the phone returned: an opaque `contact_id` of up to 128 characters and its numbers.
 * The link never returns email or postal addresses (LP.9). Phone content: memory only (AV-16).
 */
data class PhoneContact(
    val contactId: String,
    val name: String,
    val numbers: List<PhoneContactNumber>,
)

/**
 * Lookup-key helpers for link contacts (plan section 4.3.5).
 *
 * A link contact's lookup key is `link:<contact_id>`; `ContactsService.details` routes those
 * keys to [LinkContactsSource] and every other key to the device contact layers.
 */
object LinkContactKeys {
    /** Prefix of a link contact lookup key. */
    const val PREFIX = "link:"

    /** The lookup key for a link contact id. */
    fun lookupKey(contactId: String): String = "$PREFIX$contactId"

    /** The contact id of a link lookup key, or null when [lookupKey] isn't a link key. */
    fun contactIdOf(lookupKey: String): String? {
        if (!lookupKey.startsWith(PREFIX)) return null
        return lookupKey.removePrefix(PREFIX).takeIf { it.isNotEmpty() }
    }

    /** Whether [lookupKey] names a link contact. */
    fun isLinkKey(lookupKey: String): Boolean = contactIdOf(lookupKey) != null

    /** Whether [lookupKey] names a link contact and needs a phone link lookup. */
    fun isLinkContactId(contactId: String): Boolean = contactId.isNotEmpty()
}

// --- Calendar (LP.9 calendar.*) ---

/** A calendar the phone reported (LP.9 Calendar object). */
data class PhoneCalendar(
    val calendarId: String,
    val name: String,
    val accountName: String,
    val accountType: String,
    val writable: Boolean,
    val visible: Boolean,
    val primary: Boolean,
    val color: String? = null,
)

/** Status of an event occurrence (LP.9). */
enum class PhoneEventStatus(val wire: String) {
    CONFIRMED("confirmed"),
    TENTATIVE("tentative"),
    CANCELLED("cancelled"),
    OTHER("other"),
}

/** The driver's status in an event (LP.9). */
enum class PhoneSelfStatus(val wire: String) {
    ORGANIZER("organizer"),
    ACCEPTED("accepted"),
    TENTATIVE("tentative"),
    DECLINED("declined"),
    INVITED("invited"),
    NONE("none"),
    OTHER("other"),
}

/** An attendee's status (LP.9). */
enum class PhoneAttendeeStatus(val wire: String) {
    ACCEPTED("accepted"),
    TENTATIVE("tentative"),
    DECLINED("declined"),
    INVITED("invited"),
    NONE("none"),
    OTHER("other"),
}

/** Availability of an event (LP.9). */
enum class PhoneAvailability(val wire: String) {
    BUSY("busy"),
    FREE("free"),
    TENTATIVE("tentative"),
    OTHER("other"),
}

/** Whether an item is an ordinary event or a time reminder (LP.9). */
enum class PhoneItemKind(val wire: String) {
    EVENT("event"),
    REMINDER("reminder"),
    OTHER("other"),
}

/** The organizer of an event. */
data class PhoneOrganizer(val name: String?, val self: Boolean)

/** One attendee of an event (at most 10 others per event; LP.9). */
data class PhoneAttendee(
    val name: String?,
    val self: Boolean,
    val status: PhoneAttendeeStatus,
    val contact: PhoneContact? = null,
)

/** One occurrence of a calendar event (LP.9 Event object). Phone content: memory only (AV-16). */
data class PhoneEvent(
    val eventId: String,
    val calendarId: String,
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val tz: String? = null,
    val location: String? = null,
    val online: Boolean,
    val status: PhoneEventStatus,
    val selfStatus: PhoneSelfStatus,
    val organizer: PhoneOrganizer? = null,
    val attendees: List<PhoneAttendee>,
    val attendeeCount: Int,
    val recurring: Boolean,
    val rrule: String? = null,
    val availability: PhoneAvailability,
    val alertMin: Int? = null,
    val kind: PhoneItemKind,
    val hasNotes: Boolean,
    val notes: String? = null,
)

/** Result of `calendar.events`; [truncated] is true when the phone shortened the list. */
data class PhoneEventsPage(val events: List<PhoneEvent>, val truncated: Boolean)

/** Whether a calendar write applies to one occurrence or the whole series (LP.9). */
enum class PhoneWriteScope(val wire: String) {
    THIS("this"),
    ALL("all"),
}

/** The fields `calendar.update` can clear (LP.9). */
enum class PhoneClearableField(val wire: String) {
    LOCATION("location"),
    ALERT_MIN("alert_min"),
    DESCRIPTION("description"),
}

/** The fields of a new event for `calendar.create` (LP.9). */
data class PhoneEventDraft(
    val calendarId: String,
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val tz: String,
    val allDay: Boolean = false,
    val location: String? = null,
    val rrule: String? = null,
    val alertMin: Int? = null,
    val availability: PhoneAvailability = PhoneAvailability.BUSY,
    val kind: PhoneItemKind = PhoneItemKind.EVENT,
    val description: String? = null,
)

/**
 * The changes of a `calendar.update` request: non-null members are set, [clear] lists fields to
 * clear. A field may not be both set and cleared; `beginMs` and `endMs` are set together.
 */
data class PhoneEventChanges(
    val title: String? = null,
    val beginMs: Long? = null,
    val endMs: Long? = null,
    val allDay: Boolean? = null,
    val tz: String? = null,
    val location: String? = null,
    val alertMin: Int? = null,
    val availability: PhoneAvailability? = null,
    val description: String? = null,
    val rrule: String? = null,
    val clear: List<PhoneClearableField> = emptyList(),
) {
    /** Whether nothing is set and nothing is cleared. */
    val isEmpty: Boolean
        get() = title == null && beginMs == null && endMs == null && allDay == null && tz == null &&
            location == null && alertMin == null && availability == null && description == null &&
            rrule == null && clear.isEmpty()
}

/** A `calendar.update` request for the occurrence at [instanceBeginMs] of [eventId]. */
data class PhoneEventUpdateRequest(
    val eventId: String,
    val scope: PhoneWriteScope,
    val instanceBeginMs: Long,
    val changes: PhoneEventChanges,
)

/** The event id a calendar write returned. */
data class PhoneEventRef(val eventId: String)

// --- Calls (LP.9 calls.*, call_log.*, call_control.*) ---

/** Type of a call-log entry (LP.9). */
enum class PhoneCallType(val wire: String) {
    MISSED("missed"),
    INCOMING("incoming"),
    OUTGOING("outgoing"),
    REJECTED("rejected"),
    OTHER("other"),
}

/** A `call_log.query` request; [types] defaults to missed calls only (LP.9). */
data class PhoneCallLogQuery(
    val types: List<PhoneCallType> = listOf(PhoneCallType.MISSED),
    val limit: Int = DEFAULT_LIMIT,
    val sinceMs: Long? = null,
) {
    companion object {
        const val DEFAULT_LIMIT = 20
    }
}

/** One call-log entry (LP.9); [number] is null for hidden numbers. Phone content: memory only (AV-16). */
data class PhoneCallLogEntry(
    val callId: String,
    val type: PhoneCallType,
    val tsMs: Long,
    val durationS: Int,
    val isNew: Boolean,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** The phone's call state (LP.9 `calls.state`). */
enum class PhoneCallState(val wire: String) {
    IDLE("idle"),
    RINGING("ringing"),
    OFFHOOK("offhook"),
    OTHER("other"),
}

/** A `calls.state` push. */
data class PhoneCallStateEvent(
    val state: PhoneCallState,
    val tsMs: Long,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** A `calls.missed` push. */
data class PhoneMissedCall(
    val tsMs: Long,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)
