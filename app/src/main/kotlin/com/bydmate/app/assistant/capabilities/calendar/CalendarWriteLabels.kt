package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.ports.PhoneCalendar
import java.util.Locale

/**
 * Distinct display labels for the phone's calendars (CAL-08): two calendars that share a name are
 * told apart by their source (`Calendar (Outlook)`) or by an ordinal (`Calendar 2`). The account
 * e-mail address is never part of a label, so no model-facing text carries it.
 *
 * Labels are capped at [ContextSanitizer.MAX_NAME_CHARS] and never blank: a calendar with a blank
 * or e-mail-shaped name falls back to its provider or `Calendar`.
 */
internal object CalendarWriteLabels {

    /** Stable distinct label of every calendar in [calendars], keyed by `calendarId`. */
    fun labels(calendars: List<PhoneCalendar>): Map<String, String> {
        val baseById = calendars.associate { calendar -> calendar.calendarId to baseName(calendar) }
        val groups = calendars.groupBy { baseById.getValue(it.calendarId).lowercase(Locale.ROOT) }
        val assigned = LinkedHashMap<String, String>()
        for (group in groups.values) {
            if (group.size == 1) {
                val calendar = group.first()
                assigned[calendar.calendarId] = baseById.getValue(calendar.calendarId)
                continue
            }
            assignDistinct(group, baseById, assigned)
        }
        return makeGloballyUnique(calendars, assigned)
    }

    /** The distinct label of [calendarId] in [calendars], or null when no calendar has that id. */
    fun labelFor(calendars: List<PhoneCalendar>, calendarId: String?): String? {
        if (calendarId == null) return null
        return labels(calendars)[calendarId]
    }

    /** The distinct label of [calendar] within [calendars]; falls back to its sanitized name. */
    fun labelOf(calendars: List<PhoneCalendar>, calendar: PhoneCalendar): String {
        val all = if (calendars.any { it.calendarId == calendar.calendarId }) calendars else calendars + calendar
        return labels(all)[calendar.calendarId] ?: ContextSanitizer.name(calendar.name)
    }

    /**
     * Opaque key of the account [calendar] belongs to: the account type plus a hash of the
     * account name. Never contains the e-mail address itself; used to remember which accounts
     * had a restricted detail level across a re-added account (G6).
     */
    fun accountKey(calendar: PhoneCalendar): String {
        val type = calendar.accountType.trim().lowercase(Locale.ROOT)
        val nameHash = Integer.toHexString(calendar.accountName.trim().lowercase(Locale.ROOT).hashCode())
        return "$type#$nameHash"
    }

    /** Friendly source of [calendar] from its account type, or null when the type is unknown. */
    fun providerLabel(calendar: PhoneCalendar): String? = providerForType(calendar.accountType)

    private fun assignDistinct(
        group: List<PhoneCalendar>,
        baseById: Map<String, String>,
        assigned: MutableMap<String, String>,
    ) {
        val providers = group.map { providerLabel(it) }
        val usedProviders = HashSet<String>()
        group.forEachIndexed { index, calendar ->
            val base = baseById.getValue(calendar.calendarId)
            val provider = providers[index]?.takeIf { candidate ->
                val key = candidate.lowercase(Locale.ROOT)
                usedProviders.add(key) && providers.count { it.equals(candidate, ignoreCase = true) } == 1
            }
            val suffix = if (provider != null) "($provider)" else "${index + 1}"
            assigned[calendar.calendarId] = withSuffix(base, suffix)
        }
    }

    private fun makeGloballyUnique(
        calendars: List<PhoneCalendar>,
        assigned: Map<String, String>,
    ): Map<String, String> {
        val used = HashSet<String>()
        val unique = LinkedHashMap<String, String>()
        for (calendar in calendars) {
            val base = assigned.getValue(calendar.calendarId)
            var label = base
            var ordinal = FIRST_EXTRA_ORDINAL
            while (used.any { it.equals(label, ignoreCase = true) }) {
                label = withSuffix(base, (ordinal++).toString())
            }
            used += label
            unique[calendar.calendarId] = label
        }
        return unique
    }

    private fun baseName(calendar: PhoneCalendar): String {
        val raw = calendar.name.trim()
        if (raw.isEmpty() || EMAIL_PATTERN.containsMatchIn(raw)) {
            return providerLabel(calendar) ?: FALLBACK_BASE
        }
        val cleaned = ContextSanitizer.name(raw)
        if (cleaned.isEmpty() || EMAIL_PATTERN.containsMatchIn(cleaned)) {
            return providerLabel(calendar) ?: FALLBACK_BASE
        }
        return cleaned
    }

    private fun providerForType(accountType: String): String? {
        val type = accountType.trim().lowercase(Locale.ROOT)
        if (type.isEmpty()) return null
        return PROVIDERS.firstOrNull { (needle, _) -> needle in type }?.second
    }

    private fun withSuffix(base: String, suffix: String): String {
        val room = (ContextSanitizer.MAX_NAME_CHARS - suffix.length - SUFFIX_SEPARATOR_CHARS).coerceAtLeast(MIN_BASE_CHARS)
        val trimmed = ContextSanitizer.clean(base, room).ifEmpty { FALLBACK_BASE.take(room) }
        return ContextSanitizer.clean("$trimmed $suffix", ContextSanitizer.MAX_NAME_CHARS)
    }

    private const val FALLBACK_BASE = "Calendar"
    private const val FIRST_EXTRA_ORDINAL = 2
    private const val SUFFIX_SEPARATOR_CHARS = 1
    private const val MIN_BASE_CHARS = 1
    private val EMAIL_PATTERN = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val PROVIDERS = listOf(
        "google" to "Google",
        "gmail" to "Google",
        "outlook" to "Outlook",
        "exchange" to "Outlook",
        "microsoft" to "Outlook",
        "office" to "Outlook",
        "hotmail" to "Outlook",
        "icloud" to "iCloud",
        "apple" to "iCloud",
        "samsung" to "Samsung",
        "yahoo" to "Yahoo",
        "nextcloud" to "Nextcloud",
        "proton" to "Proton",
        "caldav" to "CalDAV",
    )
}

/**
 * The calendars the assistant may show, as the settings page shows them: the [stored] ids the
 * phone still reports in [calendars]. Empty means every phone calendar, which is also the answer
 * when none of the stored calendars exists any more. Without a known calendar list the stored
 * ids are returned unchanged. The phone answers `not_found` for a whole request that names one
 * calendar it doesn't know, so a removed calendar must never be sent.
 */
internal fun effectiveVisibleCalendarIds(stored: Set<String>, calendars: List<PhoneCalendar>): Set<String> {
    if (stored.isEmpty() || calendars.isEmpty()) return stored
    return calendars.mapTo(LinkedHashSet()) { it.calendarId }.intersect(stored)
}

/**
 * Detail level of [calendarId] with the G6 rule applied: a stored level wins, a stored
 * [CalendarDetailLevel.FULL] included; an unconfigured (unknown) calendar id on an account that
 * had a restricted level — including after the phone's calendar ids changed on an account re-add —
 * starts as [CalendarDetailLevel.BUSY] until the driver chooses a level in settings.
 * Without a matching calendar the conservative answer is [CalendarDetailLevel.BUSY] whenever any
 * restricted level is stored.
 */
internal fun effectiveCalendarDetailLevel(
    storedLevels: Map<String, CalendarDetailLevel>,
    restrictedAccounts: Set<String>,
    calendars: List<PhoneCalendar>,
    calendarId: String?,
): CalendarDetailLevel {
    if (calendarId != null) storedLevels[calendarId]?.let { return it }
    val restricted = restrictedAccounts.toMutableSet()
    for (calendar in calendars) {
        val level = storedLevels[calendar.calendarId] ?: continue
        if (level != CalendarDetailLevel.FULL) restricted += CalendarWriteLabels.accountKey(calendar)
    }
    val calendar = calendarId?.let { id -> calendars.firstOrNull { it.calendarId == id } }
    if (calendar != null) {
        return if (CalendarWriteLabels.accountKey(calendar) in restricted) {
            CalendarDetailLevel.BUSY
        } else {
            CalendarDetailLevel.FULL
        }
    }
    val staleRestricted = storedLevels.any { (id, level) ->
        level != CalendarDetailLevel.FULL && calendars.none { it.calendarId == id }
    }
    return if (restricted.isNotEmpty() || staleRestricted) CalendarDetailLevel.BUSY else CalendarDetailLevel.FULL
}

/**
 * Detail level of [calendarId] from the stored settings (G6); see the overload above for the
 * rule. Pass the phone's current [calendars] whenever they are at hand so a known calendar on
 * an unrestricted account stays [CalendarDetailLevel.FULL].
 */
internal fun effectiveCalendarDetailLevel(
    settings: AssistantSettings,
    calendarId: String?,
    calendars: List<PhoneCalendar> = emptyList(),
): CalendarDetailLevel = effectiveCalendarDetailLevel(
    storedLevels = settings.calendarDetailLevels(),
    restrictedAccounts = settings.calendarRestrictedAccounts(),
    calendars = calendars,
    calendarId = calendarId,
)
