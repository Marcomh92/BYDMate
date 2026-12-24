package com.bydmate.app.ui.assistant.strip

import android.content.Context
import android.content.res.Resources
import com.bydmate.app.R
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.util.appLocalizedContext

/** Resolved localized texts of one strip presentation (Section 4.15: RU in `values/`, EN in `values-en/`). */
internal data class StripLabels(
    val title: String,
    val detail: String?,
    val action: String?,
    val closeDescription: String,
)

/**
 * Builds the strip texts for [view] from the app-localized resources:
 * - message: `Anna · WhatsApp` / `2 new · 14:05` with Play;
 * - earlier messages: `2 earlier messages · Anna, Jan` with Play;
 * - missed call: `Missed call · Anna · 14:05` with Call back (only when the strip offers it).
 * A blank sender renders the localized "unknown sender" label on a message or missed-call strip
 * so their title is never empty; the earlier-messages summary simply omits it. The "+N" badge of
 * absorbed other-thread notifications joins the last line of each kind.
 */
internal fun stripLabels(context: Context, view: StripView): StripLabels {
    val resources = context.appLocalizedContext().resources
    val close = resources.getString(R.string.assistant_strip_close)
    return when (view.kind) {
        VisibleStripKind.MESSAGE -> StripLabels(
            title = joinParts(senderLabel(resources, view.sender), view.app),
            detail = messageDetail(resources, view),
            action = playLabel(resources, view),
            closeDescription = close,
        )
        VisibleStripKind.EARLIER_MESSAGES -> StripLabels(
            title = joinParts(earlierHeadline(resources, view.count), view.sender),
            detail = joinParts(view.time, moreBadge(resources, view.extra)).takeIf { it.isNotEmpty() },
            action = playLabel(resources, view),
            closeDescription = close,
        )
        VisibleStripKind.MISSED_CALL -> StripLabels(
            title = joinParts(
                resources.getString(R.string.assistant_strip_missed_call),
                senderLabel(resources, view.sender),
                view.time,
                moreBadge(resources, view.extra),
            ),
            detail = null,
            action = if (view.hasCallBack) resources.getString(R.string.assistant_strip_call_back) else null,
            closeDescription = close,
        )
    }
}

private const val PART_SEPARATOR = " \u00b7 "

private fun joinParts(vararg parts: String?): String =
    parts.filterNotNull().filter { it.isNotEmpty() }.joinToString(PART_SEPARATOR)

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
