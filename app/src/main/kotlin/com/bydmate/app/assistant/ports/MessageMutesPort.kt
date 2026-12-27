package com.bydmate.app.assistant.ports

import kotlinx.coroutines.flow.StateFlow

/** How long a mute lasts; [lengthMs] is null for a mute without a fixed end time. */
enum class MuteDuration(val wire: String, val lengthMs: Long?) {
    /** Until the car switches off or the app restarts. */
    TRIP("trip", null),
    ONE_HOUR("1h", 3_600_000L),
    FOUR_HOURS("4h", 14_400_000L),
    TWELVE_HOURS("12h", 43_200_000L),
    ALWAYS("always", null);

    companion object {
        /** Durations offered for one chat. */
        val FOR_CHAT: List<MuteDuration> = entries

        /** Durations offered for everyone: switching messages off already covers "always". */
        val FOR_EVERYONE: List<MuteDuration> = entries - ALWAYS

        /** Maps a stored wire value to a duration, or null when it is unknown. */
        fun fromWire(value: String?): MuteDuration? = entries.firstOrNull { it.wire == value }
    }
}

/** Whom a mute chosen on the message strip covers. */
enum class MuteScope { CHAT, EVERYONE }

/** What an [ActiveMute] covers. */
enum class MuteKind(val wire: String) { CONTACT("contact"), GROUP("group"), EVERYONE("everyone") }

/**
 * One mute in force, for the settings list. [name] is blank for [MuteKind.EVERYONE]; [untilMs] is
 * phone-aligned epoch milliseconds, null for a trip or permanent mute.
 */
data class ActiveMute(
    val id: String,
    val kind: MuteKind,
    val name: String,
    val duration: MuteDuration,
    val untilMs: Long?,
) {
    /** Names of contacts and groups must not reach logs. */
    override fun toString(): String = "ActiveMute(kind=$kind, duration=$duration)"
}

/** The driver's muted contacts and groups, as the settings screen sees them. */
interface MessageMutesPort {
    /** Mutes in force, everyone first, then by name. Ended mutes leave the list by themselves. */
    val active: StateFlow<List<ActiveMute>>

    /** Mutes the contact [name] with its [numbers] in every message app; replaces its earlier mute. */
    fun muteContact(name: String, numbers: List<String>, duration: MuteDuration)

    /** Ends the mute [id] now; what arrived meanwhile follows the catch-up setting. */
    fun unmute(id: String)
}
