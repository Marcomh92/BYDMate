package com.bydmate.app.media

import android.app.Notification
import android.os.Bundle
import com.bydmate.app.navdata.NavRouteFactsParser
import com.bydmate.app.navdata.UnknownManeuverGate
import java.util.Locale

/**
 * Reads route-level facts from the ongoing Google Maps navigation notification.
 *
 * Google Maps exposes no route API. While navigating, its ongoing notification carries the trip
 * summary in subText/summaryText (usually "12 min · 6.1 km · 19:42" in the device locale) and, on
 * some versions, in summary-shaped extras. Title/text and bigText often hold the next-turn distance
 * and road, so they are accepted only when they themselves carry a complete summary shape
 * (duration plus distance or arrival clock); otherwise the next-turn distance would be mistaken for
 * the remaining trip distance. The destination is read only from an explicit destination extra and
 * stays blank when absent — never guessed from a title. Texts are parsed by [NavRouteFactsParser].
 */
object GoogleMapsNotificationParser {

    data class Parsed(
        val remainingTimeSec: Int = 0,
        val remainingDistanceMeters: Int = 0,
        val arrivalTime: String = "",
        val destination: String = "",
    ) {
        val hasRouteFacts: Boolean
            get() = destination.isNotBlank() || remainingTimeSec > 0 ||
                remainingDistanceMeters > 0 || arrivalTime.isNotBlank()
    }

    /** True when [notification] can be a navigation notification (ongoing or navigation category). */
    fun isNavigationNotification(notification: Notification): Boolean {
        val ongoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val navigationCategory = notification.category == Notification.CATEGORY_NAVIGATION
        return ongoing || navigationCategory
    }

    fun parse(notification: Notification): Parsed {
        val extras = runCatching { notification.extras }.getOrNull() ?: return Parsed()
        val texts = ArrayList<String>()
        addTrustedSummary(texts, extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
        addTrustedSummary(texts, extras.getCharSequence(EXTRA_SUMMARY_TEXT)?.toString())
        addIfSummaryShape(texts, extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        addIfSummaryShape(texts, extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        addIfSummaryShape(texts, extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        val destination = collectExtras(extras, texts)
        val facts = NavRouteFactsParser.parseSummary(texts)
            ?: return Parsed(destination = destination)
        return Parsed(
            remainingTimeSec = facts.remainingTimeSec,
            remainingDistanceMeters = facts.remainingDistanceMeters,
            arrivalTime = facts.arrivalTime,
            destination = destination.ifBlank { facts.destination },
        )
    }

    private fun collectExtras(extras: Bundle, texts: MutableList<String>): String {
        var destination = ""
        for (key in extras.keySet().sorted()) {
            val lower = key.lowercase(Locale.ROOT)
            if (lower in HANDLED_KEYS) continue
            val value = runCatching { extras.get(key) }.getOrNull()
            if (lower.contains("destination")) {
                if (destination.isBlank()) destination = textOf(value).orEmpty()
            } else {
                collectSummaryValues(texts, value)
            }
        }
        return destination
    }

    /** Pure seam for JVM tests: the same shaped text merge as [parse], without Android types. */
    internal fun parseTexts(texts: List<String>): Parsed {
        val facts = NavRouteFactsParser.parseSummary(texts) ?: return Parsed()
        return Parsed(
            remainingTimeSec = facts.remainingTimeSec,
            remainingDistanceMeters = facts.remainingDistanceMeters,
            arrivalTime = facts.arrivalTime,
            destination = facts.destination,
        )
    }

    /** Shape-only diagnostics: extras key names, text lengths and icon name; never the texts. */
    fun shapeLine(pkg: String, notification: Notification, resolveIconName: (Int) -> String?): String =
        runCatching {
            val extras = notification.extras
            val keys = extras.keySet().sorted().joinToString(",")
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
            val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            val icon = runCatching { notification.smallIcon?.resId?.let(resolveIconName) }.getOrNull().orEmpty()
            "google nav shape [$pkg]: extras=[$keys] title=${len(title)} text=${len(text)} " +
                "sub=${len(subText)} big=${len(bigText)} icon=${UnknownManeuverGate.quote(icon)}"
        }.getOrElse { "google nav shape [$pkg]: unreadable" }

    private fun addTrustedSummary(out: MutableList<String>, text: String?) {
        text?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
    }

    private fun addIfSummaryShape(out: MutableList<String>, text: String?) {
        val s = text?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (NavRouteFactsParser.isSummaryMarker(s)) out += s
    }

    private fun collectSummaryValues(out: MutableList<String>, value: Any?) {
        when (value) {
            is CharSequence -> {
                val s = value.toString().trim()
                if (s.isNotEmpty() && NavRouteFactsParser.isSummaryMarker(s)) out += s
            }
            is Array<*> -> value.forEach { item ->
                if (item is CharSequence) collectSummaryValues(out, item)
            }
        }
    }

    private fun textOf(value: Any?): String? = when (value) {
        is CharSequence -> value.toString().trim().takeIf { it.isNotEmpty() }
        is Array<*> -> value.filterIsInstance<CharSequence>()
            .joinToString(" ") { it.toString().trim() }.trim().takeIf { it.isNotEmpty() }
        else -> null
    }

    private fun len(s: String?): String = s?.length?.toString() ?: "-"

    private const val EXTRA_SUMMARY_TEXT = "android.summaryText"
    private val HANDLED_KEYS = setOf(
        "android.title", "android.text", "android.subtext", "android.bigtext", "android.summarytext",
    )
}
