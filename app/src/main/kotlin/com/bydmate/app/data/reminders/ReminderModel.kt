package com.bydmate.app.data.reminders

import com.bydmate.app.data.local.entity.ReminderEntity

/** Trigger family of a stored reminder (Section 4.5.1); [wire] is the `reminders.kind` column. */
enum class ReminderKind(val wire: String) {
    /** A time reminder: an alarm item in the phone calendar, indexed in the car. */
    TIME("time"),

    /** Car approaching within the arrival distance of a place (Section 4.5.4). */
    ARRIVE("arrive"),

    /** The car starts inside a place radius, or moves beyond the leaving distance after being inside. */
    LEAVE("leave"),

    /** The first car start after creation, or every start with `every_time`. */
    CAR_START("car_start"),

    /** Gear P after at least 2 minutes of driving, at the first of belt, ignition off or P held 60 s. */
    PARK("park"),

    /** State of charge falls below a percentage while the car is on. */
    BATTERY_BELOW("battery_below"),

    /** Odometer reaches a kilometre reading. */
    ODOMETER("odometer");

    /** True for the place triggers that carry a geofenced place. */
    val isPlace: Boolean get() = this == ARRIVE || this == LEAVE

    /** True for the time family (phone calendar item). */
    val isTime: Boolean get() = this == TIME

    companion object {
        /** Maps a stored wire value to a kind, or null when it is unknown. */
        fun fromWire(value: String?): ReminderKind? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/** Lifecycle state of a stored reminder; [wire] is the `reminders.state` column. */
enum class ReminderState(val wire: String) {
    ACTIVE("active"),
    DONE("done"),
    CANCELLED("cancelled");

    companion object {
        /** Maps a stored wire value to a state, or null when it is unknown. */
        fun fromWire(value: String?): ReminderState? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/**
 * Repeat rule of a reminder; [wire] is the `reminders.repeat` column (Appendix A `reminders.repeat`).
 * `daily`..`yearly` are time repeats (an RRULE on the phone item); `every_time` is a car or place
 * reminder that fires on each qualifying event, at most once an hour.
 */
enum class ReminderRepeat(val wire: String) {
    ONCE("once"),
    EVERY_TIME("every_time"),
    DAILY("daily"),
    WEEKDAYS("weekdays"),
    WEEKLY("weekly"),
    MONTHLY("monthly"),
    YEARLY("yearly");

    /** True for the repeating time forms that become an RRULE. */
    val isTimeRepeat: Boolean
        get() = this == DAILY || this == WEEKDAYS || this == WEEKLY || this == MONTHLY || this == YEARLY

    companion object {
        /** Maps a stored or schema wire value to a repeat, or null when it is unknown. */
        fun fromWire(value: String?): ReminderRepeat? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/** The [ReminderKind] of this row, or null when the stored value is unknown. */
fun ReminderEntity.kindEnum(): ReminderKind? = ReminderKind.fromWire(kind)

/** The [ReminderState] of this row, defaulting to [ReminderState.ACTIVE] for an unknown value. */
fun ReminderEntity.stateEnum(): ReminderState = ReminderState.fromWire(state) ?: ReminderState.ACTIVE

/** The [ReminderRepeat] of this row, defaulting to [ReminderRepeat.ONCE] for an unknown value. */
fun ReminderEntity.repeatEnum(): ReminderRepeat = ReminderRepeat.fromWire(repeat) ?: ReminderRepeat.ONCE

/**
 * True when this row recurs: it has a time repeat, or it keeps a phone rule the car cannot
 * express as one, in which case [repeatEnum] may still read [ReminderRepeat.ONCE].
 */
fun ReminderEntity.isSeries(): Boolean = repeatEnum().isTimeRepeat || !rrule.isNullOrBlank()
