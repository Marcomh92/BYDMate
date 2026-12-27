package com.bydmate.app.ui.assistant.strip

import android.content.Context
import android.content.res.Resources
import com.bydmate.app.R
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.util.appLocalizedContext

/**
 * Resolved localized texts of one strip presentation (Section 4.15: RU in `values/`, EN in
 * `values-en/`).
 *
 * [sender] is the primary title text and gets the row's width first; [secondary] (the app name
 * or the earlier-messages headline) is only shown after the sender fits and never pushes the
 * sender out. [detail] is the smaller second line. Blank senders render the localized fallback.
 */
internal data class StripLabels(
    val sender: String,
    val secondary: String?,
    val detail: String?,
    val action: String?,
    val closeDescription: String,
    /** Texts of the mute control; null on a strip without one. */
    val mute: StripMuteLabels? = null,
) {
    /** Combined one-line title for accessibility and simple consumers. */
    val title: String get() = joinParts(sender, secondary)
}

/** Texts of the split mute button and its panel; [durations] has an entry for every [MuteDuration]. */
internal data class StripMuteLabels(
    val trip: String,
    val tripDescription: String,
    val openPanelDescription: String,
    val closePanelDescription: String,
    val everyone: String,
    val durations: Map<MuteDuration, String>,
)

internal const val STRIP_PART_SEPARATOR = " \u00b7 "

/**
 * Builds the strip texts for [view] from the app-localized resources:
 * - message: `Anna · WhatsApp` / `2 new · 14:05` with Play; [StripLabels.sender] is the
 *   sender/number, [StripLabels.secondary] the app label;
 * - earlier messages: `Anna, Jan · 2 earlier messages` (or just the headline without senders)
 *   with Play; [StripLabels.sender] is the sender list so it gets width first;
 * - missed call: sender/number on the first line and `Missed call · 14:05` on the detail line,
 *   with Call back (only when the strip offers it).
 * A blank sender renders the localized "unknown sender" label on a message or missed-call strip
 * so their title is never empty; the earlier-messages summary simply omits it. The "+N" badge of
 * absorbed other-thread notifications joins the last line of each kind.
 */
internal fun stripLabels(context: Context, view: StripView): StripLabels {
    val resources = context.appLocalizedContext().resources
    val close = resources.getString(R.string.assistant_strip_close)
    return when (view.kind) {
        VisibleStripKind.MESSAGE -> StripLabels(
            sender = senderLabel(resources, view.sender),
            secondary = view.app?.takeIf { it.isNotBlank() },
            detail = messageDetail(resources, view),
            action = playLabel(resources, view),
            closeDescription = close,
            mute = if (view.hasMute) muteLabels(resources) else null,
        )
        VisibleStripKind.EARLIER_MESSAGES -> {
            val headline = earlierHeadline(resources, view.count)
            val senders = view.sender.takeIf { it.isNotBlank() }
            StripLabels(
                sender = senders ?: headline,
                secondary = headline.takeIf { senders != null },
                detail = joinParts(view.time, moreBadge(resources, view.extra)).takeIf { it.isNotEmpty() },
                action = playLabel(resources, view),
                closeDescription = close,
            )
        }
        VisibleStripKind.MISSED_CALL -> StripLabels(
            sender = senderLabel(resources, view.sender),
            secondary = null,
            detail = joinParts(
                resources.getString(R.string.assistant_strip_missed_call),
                view.time,
                moreBadge(resources, view.extra),
            ).takeIf { it.isNotEmpty() },
            action = if (view.hasCallBack) resources.getString(R.string.assistant_strip_call_back) else null,
            closeDescription = close,
        )
    }
}

private fun muteLabels(resources: Resources): StripMuteLabels = StripMuteLabels(
    trip = resources.getString(R.string.assistant_strip_mute_trip),
    tripDescription = resources.getString(R.string.assistant_strip_mute_trip_description),
    openPanelDescription = resources.getString(R.string.assistant_strip_mute_open),
    closePanelDescription = resources.getString(R.string.assistant_strip_mute_close),
    everyone = resources.getString(R.string.assistant_strip_mute_everyone),
    durations = MuteDuration.entries.associateWith { resources.getString(durationLabelOf(it)) },
)

private fun durationLabelOf(duration: MuteDuration): Int = when (duration) {
    MuteDuration.TRIP -> R.string.assistant_strip_mute_trip
    MuteDuration.ONE_HOUR -> R.string.assistant_strip_mute_one_hour
    MuteDuration.FOUR_HOURS -> R.string.assistant_strip_mute_four_hours
    MuteDuration.TWELVE_HOURS -> R.string.assistant_strip_mute_twelve_hours
    MuteDuration.ALWAYS -> R.string.assistant_strip_mute_always
}

private fun joinParts(vararg parts: String?): String =
    parts.filterNotNull().filter { it.isNotEmpty() }.joinToString(STRIP_PART_SEPARATOR)

private fun senderLabel(resources: Resources, sender: String): String =
    sender.ifEmpty { resources.getString(R.string.assistant_strip_unknown_sender) }

private fun playLabel(resources: Resources, view: StripView): String? =
    if (view.hasPlay) resources.getString(R.string.assistant_strip_play) else null

private fun moreBadge(resources: Resources, extra: Int): String? =
    if (extra > 0) resources.getString(R.string.assistant_strip_more, extra) else null

private fun messageDetail(resources: Resources, view: StripView): String? {
    val count = resources.getQuantityString(R.plurals.assistant_strip_new_count, view.count, view.count)
    return joinParts(count, view.time, moreBadge(resources, view.extra)).takeIf { it.isNotEmpty() }
}

private fun earlierHeadline(resources: Resources, count: Int): String =
    resources.getQuantityString(R.plurals.assistant_strip_earlier_messages, count, count)
