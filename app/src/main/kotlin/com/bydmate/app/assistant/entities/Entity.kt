package com.bydmate.app.assistant.entities

import com.bydmate.app.agent.place.AddressPrecision

/** How much is known about an entity: a [SUMMARY] from a `multiple` match list, or a [DETAIL] from `found`/`ref`. */
enum class EntityLevel {
    SUMMARY,
    DETAIL,
}

/** What a calendar item is: an event, or a BYDMate reminder stored in the phone calendar (Section 4.4.2). */
enum class EventItemKind(val wire: String) {
    EVENT("event"),
    REMINDER("reminder"),
}

/** Status of a calendar event (Section 4.4.2). */
enum class EventStatus(val wire: String) {
    CONFIRMED("confirmed"),
    TENTATIVE("tentative"),
    CANCELLED("cancelled"),
}

/**
 * The driver's status in a calendar event as the phone reported it (LP.9 `self_status`),
 * mirrored here so the assistant entities do not depend on the phonelink domain (CAL-05).
 */
enum class SelfStatus(val wire: String) {
    /** The driver is the organizer. */
    ORGANIZER("organizer"),

    /** The driver accepted an invitation from someone else. */
    ACCEPTED("accepted"),

    /** The driver tentatively accepted an invitation from someone else. */
    TENTATIVE("tentative"),

    /** The driver declined an invitation from someone else. */
    DECLINED("declined"),

    /** The driver was invited and has not answered. */
    INVITED("invited"),

    /** No status reported. */
    NONE("none"),

    /** A status this app does not know. */
    OTHER("other"),
}

/** Where an entity came from: the tool that produced it, its backend, and the turn it was registered in. */
data class Provenance(
    val tool: String,
    val backend: String,
    val turnId: Long,
)

/**
 * One conversation entity reachable by its [ref] (AV-05, Section 4.8).
 *
 * Entities are immutable: use `copy`, [withLevel] or [withProvenance] to change one. A place
 * entity also covers charging stations and route POIs; a contact's raw numbers stay on the device
 * and are masked by [ModelViews] (INV-311). Each variant requires a ref of its own kind.
 */
sealed interface Entity {
    val ref: EntityRef
    val level: EntityLevel
    val provenance: Provenance

    /** Returns a copy of this entity at [level]. */
    fun withLevel(level: EntityLevel): Entity

    /** Returns a copy of this entity with [provenance] replaced. */
    fun withProvenance(provenance: Provenance): Entity

    /** One labeled phone number of a contact; [number] is raw and never model-facing. */
    data class ContactNumber(val label: String?, val number: String)

    /** A place, charging station or route POI. */
    data class Place(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val name: String,
        val address: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        /** Dialable backend phone; null when the backend gave none or the number is undialable. */
        val phone: String? = null,
        /** Today's opening hours as the backend returned or parsed them; null when unknown. */
        val hours: String? = null,
        val openNow: Boolean? = null,
        val closesAt: String? = null,
        val opensAt: String? = null,
        val distanceKm: Double? = null,
        val travelMin: Int? = null,
        /** Extra driving minutes for a route search when the place lies off the route. */
        val detourMin: Int? = null,
        /** Backend identifier used to fetch details; never model-facing. */
        val providerId: String? = null,
        val isCharger: Boolean = false,
        val chargerPowerKw: Double? = null,
        val freeConnectors: Int? = null,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.PLACE) { "a place entity requires a p ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** A phone-book contact; raw numbers, addresses and photo URI stay on the device (INV-311). */
    data class Contact(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val name: String,
        /** Device provider lookup key used to fetch details and reuse the contact; never model-facing. */
        val lookupKey: String? = null,
        val numbers: List<ContactNumber> = emptyList(),
        val addresses: List<String> = emptyList(),
        val photoUri: String? = null,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.CONTACT) { "a contact entity requires a c ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** A street address or location candidate; text only when no coordinates are known. */
    data class Address(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        /** Single-line formatted address as the geocoder or the driver gave it. */
        val formatted: String,
        val lat: Double? = null,
        val lon: Double? = null,
        /** How precisely the geocoder matched the address (D3.1); unknown when unclassified. */
        val precision: AddressPrecision = AddressPrecision.UNKNOWN,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.ADDRESS) { "an address entity requires an a ref" }
        }

        /** True when the address has no coordinates and navigation must pass [formatted] as text. */
        val isTextOnly: Boolean get() = lat == null || lon == null

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** Current weather conditions; [text] is the condition in the driver's language. */
    data class WeatherNow(
        val tempC: Double,
        val text: String,
        val feelsC: Double? = null,
        val windMs: Double? = null,
        val humidityPct: Int? = null,
        val precipChancePct: Int? = null,
    )

    /** One weather forecast day; [date] is ISO `YYYY-MM-DD`. */
    data class WeatherDay(
        val date: String,
        val text: String,
        val minC: Double? = null,
        val maxC: Double? = null,
        val precipChancePct: Int? = null,
    )

    /** A weather report: [location] and current conditions [now], plus a short [forecast]. */
    data class Weather(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        /** Where the report applies, e.g. `here`, `home` or a town name. */
        val location: String,
        val now: WeatherNow,
        val forecast: List<WeatherDay> = emptyList(),
    ) : Entity {
        init {
            require(ref.kind == EntityKind.WEATHER) { "a weather entity requires a w ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /**
     * One attendee of a calendar event other than the driver. [contactRef] names a stored contact
     * with a dialable number so the event card can offer a Call button (Section 4.12); attendee
     * emails and raw numbers are never modeled.
     */
    data class Attendee(val name: String, val contactRef: EntityRef? = null)

    /**
     * A calendar event instance `e<n>` (Section 4.4.2): one occurrence of a possibly recurring
     * event, with its timing, place, organizer and other attendees. Fields of events organized by
     * others are third-party text ([isThirdParty], Section 4.4.7).
     */
    data class Event(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        /** Instance begin of this occurrence (wall-clock ms); distinguishes occurrences of a series. */
        val instanceBeginMs: Long,
        /** Provider event id of the series; never model-facing. */
        val eventId: String? = null,
        /** Calendar id; never model-facing. */
        val calendarId: String? = null,
        /** Calendar display name, e.g. `Personal`. */
        val calendar: String? = null,
        val title: String = "",
        val startMs: Long,
        val endMs: Long? = null,
        val allDay: Boolean = false,
        /** Location text as the phone has it; null when none. */
        val location: String? = null,
        /** Resolved place coordinates when the location was geocoded. */
        val lat: Double? = null,
        val lon: Double? = null,
        /** True for an online meeting: replaces the place in model views and cards. */
        val online: Boolean = false,
        /** Organizer display name; null when unknown. */
        val organizerName: String? = null,
        /** True when the organizer is the driver. */
        val organizerIsDriver: Boolean = false,
        /** Contact ref of the organizer when resolved to a contact with a number; never model-facing. */
        val organizerContactRef: EntityRef? = null,
        /** Other attendees, up to five; names only in model views, never emails. */
        val attendees: List<Attendee> = emptyList(),
        /**
         * Total number of other attendees as the phone reports them (LP.9 `attendee_count`),
         * at least [attendees].size. Drives the `+N` overflow entry of the model view `with`.
         */
        val attendeeCount: Int = attendees.size,
        val recurring: Boolean = false,
        /** Alert minutes before the start; null when the event has no alert. */
        val alertMin: Int? = null,
        val status: EventStatus = EventStatus.CONFIRMED,
        val kind: EventItemKind = EventItemKind.EVENT,
        /** Notes; model-facing only with `details:true` (untrusted). */
        val notes: String? = null,
        /** Clock time the driver has to leave to arrive on time (wall-clock ms); null when unknown. */
        val leaveByMs: Long? = null,
        /** Travel minutes used for [leaveByMs]; null when unknown. */
        val travelMin: Int? = null,
        /** The driver's status in the event as the phone reported it; null when not known. */
        val selfStatus: SelfStatus? = null,
        /**
         * True when the phone reported an organizer, even one without a name (CAL-05). When
         * true, [organizerIsDriver] is authoritative: a reported non-driver organizer makes the
         * event third-party even if [selfStatus] is [SelfStatus.ORGANIZER].
         */
        val organizerKnown: Boolean = false,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.EVENT) { "an event entity requires an e ref" }
        }

        /**
         * True when the event's organizer is the driver. A reported organizer that is not the
         * driver wins even when [selfStatus] is [SelfStatus.ORGANIZER]; [selfStatus] only decides
         * while the organizer's self-ness is unknown (no organizer reported).
         */
        val isOrganizedByDriver: Boolean
            get() = organizerIsDriver || (!organizerKnown && selfStatus == SelfStatus.ORGANIZER)

        /**
         * True when anything on the event shows someone other than the driver is involved: a
         * reported organizer (with or without a name), a listed or only counted attendee, or a
         * driver status of invited, accepted, tentative or declined. Names are never required:
         * the phone omits them for email-only people.
         */
        private val hasOtherPeople: Boolean
            get() = organizerKnown || !organizerName.isNullOrBlank() || organizerContactRef != null ||
                attendees.isNotEmpty() || attendeeCount > 0 ||
                selfStatus == SelfStatus.INVITED || selfStatus == SelfStatus.ACCEPTED ||
                selfStatus == SelfStatus.TENTATIVE || selfStatus == SelfStatus.DECLINED

        /**
         * True for the driver's own events (CAL-05): organized by the driver, or with no sign
         * that anyone else is involved. Only own events show their title, place and leave-by
         * in `<context next>`.
         */
        val isOwnEvent: Boolean get() = isOrganizedByDriver || !hasOtherPeople

        /**
         * True when someone other than the driver organized the event or is involved, so its
         * fields are third-party text (CAL-05, Section 4.4.7): results including such an event
         * carry `untrusted:true`. An event whose organizer is not the driver is third party
         * whatever names are present.
         */
        val isThirdParty: Boolean get() = !isOrganizedByDriver && hasOtherPeople

        /** True when the event has a physical place: not online, with coordinates or location text. */
        val isLocated: Boolean get() = !online && (lat != null && lon != null || !location.isNullOrBlank())

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /**
     * A reminder `r<n>` (Section 4.5): [text] as the driver said it, the model-facing [trigger]
     * (e.g. `arriving home`, `today 17:00`) and optional [where] (e.g. `phone calendar`).
     * [rowId] is the stored row, carried onto the card's buttons only; it is never shown to the model.
     */
    data class Reminder(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val text: String,
        val trigger: String,
        val where: String? = null,
        val rowId: Long? = null,
    ) : Entity {
        init {
            require(ref.kind == EntityKind.REMINDER) { "a reminder entity requires an r ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }

    /** One message of a [Thread]: [sender], its [text] and optionally its wall-clock time. */
    data class Message(val sender: String, val text: String, val atMs: Long? = null)

    /**
     * A message thread `t<n>` (Section 4.6): [sender] is the phone's name for the sender (the
     * group title for a group), [unreadCount] the number of new messages and [messages] the new
     * ones. Message text reaches the model only through `messages{text}`, marked untrusted.
     */
    data class Thread(
        override val ref: EntityRef,
        override val level: EntityLevel,
        override val provenance: Provenance,
        val sender: String,
        val app: String,
        val isGroup: Boolean = false,
        val groupTitle: String? = null,
        val unreadCount: Int = 0,
        val lastAtMs: Long? = null,
        /** Inbox state wire value, e.g. `not played`; null when not tracked on the entity. */
        val state: String? = null,
        val messages: List<Message> = emptyList(),
    ) : Entity {
        init {
            require(ref.kind == EntityKind.THREAD) { "a thread entity requires a t ref" }
        }

        override fun withLevel(level: EntityLevel): Entity = copy(level = level)

        override fun withProvenance(provenance: Provenance): Entity = copy(provenance = provenance)
    }
}
