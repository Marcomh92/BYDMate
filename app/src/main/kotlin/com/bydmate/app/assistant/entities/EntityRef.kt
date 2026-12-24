package com.bydmate.app.assistant.entities

/** The kinds of entity a conversation ref can name; each kind owns one ref prefix (Section 4.8). */
enum class EntityKind(val prefix: Char) {
    /** A place, charging station or route POI. */
    PLACE('p'),

    /** A phone-book contact. */
    CONTACT('c'),

    /** A street address or location candidate. */
    ADDRESS('a'),

    /** A weather report. */
    WEATHER('w'),

    /** A calendar event instance (Section 4.4.2). */
    EVENT('e'),

    /** A reminder (Section 4.5). */
    REMINDER('r'),

    /** A message thread (Section 4.6). */
    THREAD('t');

    companion object {
        /** The kind whose ref prefix is [prefix], or null for an unknown prefix. */
        fun fromPrefix(prefix: Char): EntityKind? = entries.firstOrNull { it.prefix == prefix }
    }
}

/**
 * A per-conversation entity reference: a kind prefix plus a 1-based counter (`p3`, `c1`, `a2`,
 * `w1`), or the reserved [ROUTE] pseudo-ref for the active route (Section 4.8).
 *
 * Refs are allocated by [EntityStore], are never reused within a conversation, and die with it.
 * Card ids (`k<n>`) are not refs and are rejected by [parseOrNull]. Every instance is canonical:
 * construction rejects malformed input, so a sensitive-action target can only ever carry a
 * well-formed entity ref, never a model-supplied string such as a phone number. Whether a ref
 * names a stored entity is checked by [EntityStore] at resolution.
 */
@JvmInline
value class EntityRef(val value: String) {
    init {
        require(isValidEntityRefValue(value)) { "invalid entity ref" }
    }

    /** The entity kind; null for the reserved [ROUTE] pseudo-ref. */
    val kind: EntityKind?
        get() = if (isRoute) null else EntityKind.fromPrefix(value[0])

    /** The 1-based per-kind ordinal; null for the reserved [ROUTE] pseudo-ref. */
    val ordinal: Int?
        get() = if (isRoute) null else value.substring(1).toInt()

    /** True for the reserved `route` pseudo-ref, which names the active route and is not an entity. */
    val isRoute: Boolean
        get() = value == ROUTE_VALUE

    companion object {
        /** Wire form of [ROUTE]. */
        const val ROUTE_VALUE = "route"

        /** The reserved pseudo-ref for the active route; not an entity and never stored. */
        val ROUTE = EntityRef(ROUTE_VALUE)

        /**
         * Returns the ref for [kind] at a 1-based [ordinal], e.g. `of(EntityKind.PLACE, 3)` is
         * `p3`. Prefer [EntityStore.allocate] so counters stay monotonic within a conversation.
         */
        fun of(kind: EntityKind, ordinal: Int): EntityRef {
            require(ordinal in 1..MAX_ORDINAL) { "ordinal must be between 1 and $MAX_ORDINAL" }
            return EntityRef("${kind.prefix}$ordinal")
        }

        /**
         * Parses [raw] (trimmed) into a ref, or returns null when it is not one: an unknown
         * prefix, a `k<n>` card id, a zero or leading-zero ordinal, or junk.
         */
        fun parseOrNull(raw: String?): EntityRef? {
            val trimmed = raw?.trim() ?: return null
            if (!isValidEntityRefValue(trimmed)) return null
            return EntityRef(trimmed)
        }

        /** True when [raw] (trimmed) is a valid kind ref or the reserved [ROUTE_VALUE] pseudo-ref. */
        fun isValid(raw: String?): Boolean = raw != null && isValidEntityRefValue(raw.trim())
    }
}

private const val MIN_REF_LENGTH = 2
private const val MAX_REF_LENGTH = 10

// Nine digits: MAX_REF_LENGTH minus the one-character kind prefix.
private const val MAX_ORDINAL = 999_999_999

private fun isValidEntityRefValue(value: String): Boolean {
    if (value == EntityRef.ROUTE_VALUE) return true
    if (value.length !in MIN_REF_LENGTH..MAX_REF_LENGTH) return false
    if (EntityKind.fromPrefix(value[0]) == null) return false
    val digits = value.substring(1)
    if (!digits.all { it in '0'..'9' }) return false
    if (digits[0] == '0') return false
    val ordinal = digits.toIntOrNull() ?: return false
    return ordinal >= 1
}
