package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.PhoneContentKind
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

/** Outcomes of the Appendix B proposal event lines: `proposal xN (<summary>) <outcome>`. */
enum class ProposalEventOutcome(val wire: String) {
    CONFIRMED_BY_TAP("confirmed by tap"),
    CANCELLED("cancelled"),
    EXPIRED("expired"),
    SUPERSEDED("superseded"),
}

/**
 * One Appendix B proposal event line with the provenance of the proposal that produced it
 * (D-9): [text] is the line, [origin] the content mark of its summary, and [phoneKind] the
 * phone capability the content belongs to (null when it is not phone content).
 */
data class ProposalEvent(
    val text: String,
    val origin: ContentOrigin = ContentOrigin.CAR,
    val phoneKind: PhoneContentKind? = null,
)

/**
 * Formats the Appendix B event line of a registered proposal:
 * `proposal xN (<summary>) confirmed by tap | cancelled | expired | superseded`. A proposal
 * without a summary omits the parenthesised part.
 */
fun proposalEventLine(proposal: Proposal, outcome: ProposalEventOutcome): String =
    proposalLine(proposal, outcome.wire)

/**
 * The event of [proposal] with [outcome] and its content origin, for callers that record the
 * line with its provenance (D-9).
 */
fun proposalEvent(proposal: Proposal, outcome: ProposalEventOutcome): ProposalEvent = ProposalEvent(
    text = proposalEventLine(proposal, outcome),
    origin = proposal.contentOrigin,
    phoneKind = lineContentKind(proposal),
)

/**
 * Formats the settlement event line of a background or awaited write (D-6):
 * `proposal xN (<summary>) done | already_done | outcome_unknown | failed`. A proposal without a
 * summary omits the parenthesised part.
 */
fun proposalSettlementLine(proposal: Proposal, outcome: ProposalOutcome): String =
    proposalLine(proposal, outcome.wire)

/**
 * The settlement event of [proposal] with [outcome] and its content origin, for callers that
 * record the line with its provenance (D-9).
 */
fun proposalSettlementEvent(proposal: Proposal, outcome: ProposalOutcome): ProposalEvent = ProposalEvent(
    text = proposalSettlementLine(proposal, outcome),
    origin = proposal.contentOrigin,
    phoneKind = lineContentKind(proposal),
)

/** The phone capability of [proposal]'s content; null when the proposal carries none (D-9). */
private fun lineContentKind(proposal: Proposal): PhoneContentKind? =
    if (proposal.contentOrigin.isPhoneContent) proposalPhoneContentKind(proposal.action) else null

/**
 * The summary a lifecycle line may quote: the title of an existing appointment may be somebody
 * else's text, so changing or cancelling one is named by its start instead (D-9). The spoken
 * question and the card keep the real title.
 */
private fun lineSummary(proposal: Proposal): String {
    val summary = proposal.summary?.trim().orEmpty()
    if (summary.isEmpty() || proposal.action != SensitiveActionKind.CALENDAR_WRITE) return summary
    val args = parseArguments(proposal.normalizedArguments) ?: return summary
    val verb = when (args.optString(ProposalArguments.ACTION)) {
        "delete" -> "cancel"
        "update" -> "change"
        else -> if (args.optBoolean(ProposalArguments.THIRD_PARTY)) "change" else return summary
    }
    return "$verb the appointment in the phone calendar" + appointmentStart(args)
}

/** ` on <date> [<time>]` of the appointment as it is now, or empty when [args] carry no start. */
private fun appointmentStart(args: JSONObject): String {
    val moved = args.has(ProposalArguments.PREVIOUS_START_MS)
    val startKey = if (moved) ProposalArguments.PREVIOUS_START_MS else ProposalArguments.START_MS
    if (!args.has(startKey)) return ""
    val allDayKey = if (moved) ProposalArguments.PREVIOUS_ALL_DAY else ProposalArguments.ALL_DAY
    val allDay = args.optBoolean(allDayKey)
    val pattern = if (allDay) "yyyy-MM-dd" else "yyyy-MM-dd HH:mm"
    // All-day instants are UTC midnights.
    val zone = if (allDay) ZoneOffset.UTC else phoneZone(args)
    val start = Instant.ofEpochMilli(args.optLong(startKey)).atZone(zone)
    return " on " + DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format(start)
}

/** The phone zone the times were resolved in; the head unit's zone when [args] name none. */
private fun phoneZone(args: JSONObject): ZoneId =
    args.optString(ProposalArguments.ZONE).takeIf { it.isNotEmpty() }
        ?.let { id -> runCatching { ZoneId.of(id) }.getOrNull() }
        ?: ZoneId.systemDefault()

private fun proposalLine(proposal: Proposal, wire: String): String {
    val ref = proposal.ref ?: proposal.id
    val summary = lineSummary(proposal)
    return if (summary.isEmpty()) {
        "proposal $ref $wire"
    } else {
        "proposal $ref ($summary) $wire"
    }
}
