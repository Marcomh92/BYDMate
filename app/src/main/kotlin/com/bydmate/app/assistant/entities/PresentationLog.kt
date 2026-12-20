package com.bydmate.app.assistant.entities

import java.util.Locale

/** How an entity was presented to the driver (AV-04). */
enum class PresentationHow {
    /** Shown on a harness-rendered entity card that became visible. */
    CARD,

    /** Shown as a row of a visible list card. */
    LIST_ITEM,

    /** Picked by the driver from a list, by tap or by voice. */
    PICKED,

    /** Named in the reply of a `found` result that played or was displayed. */
    SPOKEN_SINGLE,

    /** Named on a visible confirmation card (a call or another sensitive action). */
    CONFIRM_CARD,
}

/** One recorded presentation: [ref] was presented in [turnId] in [how] form at [atMs]. */
data class Presentation(
    val ref: EntityRef,
    val turnId: Long,
    val how: PresentationHow,
    val atMs: Long,
)

/** The lookup result a reply introduces: `found` with its single entity, or `multiple` matches. */
sealed interface LookupPresentation {
    /** A `found` result naming its single entity; it may be recorded as `SPOKEN_SINGLE`. */
    data class Found(val ref: EntityRef, val name: String) : LookupPresentation

    /**
     * A `multiple` result; its entities count only through a visible card, a pick or — with cards
     * off — the options a played or displayed reply names ([PresentationLog.recordReplyListItems]).
     */
    data class Multiple(val refs: List<EntityRef>) : LookupPresentation
}

/** One option of a `multiple` lookup result: the entity [ref] and the [name] a reply names it by. */
data class LookupMatch(val ref: EntityRef, val name: String)

/**
 * Per-conversation record of which entities the driver actually saw, heard as a single result,
 * picked or confirmed (AV-04, Section 4.8). The sensitive-action gate asks whether a target was
 * presented in an earlier completed turn within 10 minutes.
 *
 * Records are only appended and are never removed; the log survives history compaction and dies
 * with its conversation. Time comes from [clock] in milliseconds of one monotonic domain, so
 * tests can drive the 10-minute window with a fake clock.
 */
@Suppress("TooManyFunctions") // one locked log: card/reply/pick recorders, gate queries and snapshots
class PresentationLog(private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MS }) {
    private val records = mutableListOf<Presentation>()

    /** Records that [ref] was shown on an entity card that became visible in [turnId]. */
    @Synchronized
    fun recordCard(ref: EntityRef, turnId: Long, atMs: Long = clock()) {
        records += Presentation(ref, turnId, PresentationHow.CARD, atMs)
    }

    /** Records that [refs] were shown as rows of a list card that became visible in [turnId]. */
    @Synchronized
    fun recordListItems(refs: Collection<EntityRef>, turnId: Long, atMs: Long = clock()) {
        refs.forEach { records += Presentation(it, turnId, PresentationHow.LIST_ITEM, atMs) }
    }

    /** Records that the driver picked [ref] from a list in [turnId]. */
    @Synchronized
    fun recordPick(ref: EntityRef, turnId: Long, atMs: Long = clock()) {
        records += Presentation(ref, turnId, PresentationHow.PICKED, atMs)
    }

    /** Records that [ref] was named on a confirmation card that became visible in [turnId]. */
    @Synchronized
    fun recordConfirmCard(ref: EntityRef, turnId: Long, atMs: Long = clock()) {
        records += Presentation(ref, turnId, PresentationHow.CONFIRM_CARD, atMs)
    }

    /**
     * Records the reply that played or was displayed for a lookup result.
     *
     * Only the single entity of a [LookupPresentation.Found] result whose name appears in
     * [replyText] is recorded, as `SPOKEN_SINGLE`; the name match is case-insensitive,
     * whitespace-normalized and bounded to whole names (the characters around the match must not
     * be letters or digits, so `An` does not match `can't`). A [LookupPresentation.Multiple]
     * result records nothing here: its entities count only through a visible card, a pick or,
     * with cards off, the options a reply names ([recordReplyListItems]). Returns the recorded
     * ref, or null when nothing was recorded.
     */
    @Synchronized
    fun recordReply(
        result: LookupPresentation,
        replyText: String,
        turnId: Long,
        atMs: Long = clock(),
    ): EntityRef? {
        val found = result as? LookupPresentation.Found ?: return null
        if (!replyNamesEntity(found.name, replyText)) return null
        records += Presentation(found.ref, turnId, PresentationHow.SPOKEN_SINGLE, atMs)
        return found.ref
    }

    /**
     * Records the options of a `multiple` lookup result that a played or displayed reply named
     * while cards are off (Section 4.8): each [LookupMatch] whose name appears in [replyText] is
     * recorded as `LIST_ITEM` in [turnId], using the same whole-name match as [recordReply].
     * Options the reply does not name record nothing. Returns the recorded refs in [matches]
     * order.
     */
    @Synchronized
    fun recordReplyListItems(
        matches: List<LookupMatch>,
        replyText: String,
        turnId: Long,
        atMs: Long = clock(),
    ): List<EntityRef> {
        val recorded = ArrayList<EntityRef>()
        for (match in matches) {
            if (!replyNamesEntity(match.name, replyText)) continue
            records += Presentation(match.ref, turnId, PresentationHow.LIST_ITEM, atMs)
            recorded += match.ref
        }
        return recorded
    }

    /**
     * True when [ref] was presented in a turn before [currentTurnId], at most [windowMs] before
     * [nowMs] and not stamped in the future. A presentation recorded in [currentTurnId] never
     * counts (AV-04: earlier completed turn only), so a target first surfaced in this turn still
     * needs confirmation; an inconsistent timestamp fails closed.
     */
    @Synchronized
    fun wasPresented(
        ref: EntityRef,
        currentTurnId: Long,
        nowMs: Long = clock(),
        windowMs: Long = PRESENTED_WINDOW_MS,
    ): Boolean = records.any { record ->
        record.ref == ref && record.turnId < currentTurnId && (nowMs - record.atMs) in 0..windowMs
    }

    /** Every recorded presentation of [ref], oldest first. */
    @Synchronized
    fun presentations(ref: EntityRef): List<Presentation> = records.filter { it.ref == ref }

    /** The most recent presentation of [ref], or null when it was never presented. */
    @Synchronized
    fun latest(ref: EntityRef): Presentation? = records.lastOrNull { it.ref == ref }

    /** Snapshot of every recorded presentation, oldest first. */
    @Synchronized
    fun all(): List<Presentation> = records.toList()

    /** Drops every record; called when the conversation ends. */
    @Synchronized
    fun clear() {
        records.clear()
    }

    companion object {
        /**
         * How long a presentation, or a confirmation proposal shown on a card, stays usable by
         * the sensitive-action gate: 10 minutes (Section 4.9). Single source of truth for both
         * rules; the gate references this constant.
         */
        const val PRESENTED_WINDOW_MS = 10 * 60 * 1000L
    }
}

private const val NANOS_PER_MS = 1_000_000L
private val WHITESPACE = Regex("\\s+")

private fun replyNamesEntity(name: String, replyText: String): Boolean {
    val needle = name.replace(WHITESPACE, " ").trim().lowercase(Locale.ROOT)
    if (needle.isEmpty()) return false
    val haystack = replyText.replace(WHITESPACE, " ").lowercase(Locale.ROOT)
    var fromIndex = 0
    while (fromIndex < haystack.length) {
        val start = haystack.indexOf(needle, fromIndex)
        if (start < 0) return false
        val end = start + needle.length
        val beforeOk = start == 0 || !haystack[start - 1].isLetterOrDigit()
        val afterOk = end == haystack.length || !haystack[end].isLetterOrDigit()
        if (beforeOk && afterOk) return true
        fromIndex = start + 1
    }
    return false
}
