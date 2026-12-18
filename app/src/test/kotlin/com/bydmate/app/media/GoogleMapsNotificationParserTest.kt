package com.bydmate.app.media

import android.app.Notification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * U3: route facts from the Google Maps navigation notification. The subText is the trusted
 * summary slot; title/text/bagText are accepted only when summary-shaped, so a next-turn
 * distance can never be mistaken for the remaining trip distance. Diagnostics are shape-only.
 */
@RunWith(RobolectricTestRunner::class)
class GoogleMapsNotificationParserTest {

    @Suppress("LongParameterList") // fixture builder: one knob per notification slot under test
    private fun notification(
        title: String? = null,
        text: String? = null,
        subText: String? = null,
        bigText: String? = null,
        ongoing: Boolean = true,
        category: String? = null,
        extra: (Notification) -> Unit = {},
    ): Notification {
        val context = RuntimeEnvironment.getApplication()
        val builder = Notification.Builder(context, "nav")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(ongoing)
        if (category != null) builder.setCategory(category)
        if (title != null) builder.setContentTitle(title)
        if (text != null) builder.setContentText(text)
        if (subText != null) builder.setSubText(subText)
        if (bigText != null) builder.setStyle(Notification.BigTextStyle().bigText(bigText))
        val built = builder.build()
        extra(built)
        return built
    }

    @Test fun `ongoing notification is treated as navigation`() {
        assertTrue(GoogleMapsNotificationParser.isNavigationNotification(notification(ongoing = true)))
    }

    @Test fun `navigation category qualifies even without the ongoing flag`() {
        val n = notification(ongoing = false, category = Notification.CATEGORY_NAVIGATION)
        assertTrue(GoogleMapsNotificationParser.isNavigationNotification(n))
    }

    @Test fun `a plain finished notification is not navigation`() {
        assertFalse(GoogleMapsNotificationParser.isNavigationNotification(notification(ongoing = false)))
    }

    @Test fun `trusted subText summary yields time distance and arrival`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(subText = "12 мин · 5,4 км · Прибытие 19:42"),
        )
        assertEquals(720, parsed.remainingTimeSec)
        assertEquals(5400, parsed.remainingDistanceMeters)
        assertEquals("19:42", parsed.arrivalTime)
        assertEquals("", parsed.destination)
        assertTrue(parsed.hasRouteFacts)
    }

    @Test fun `next-turn title is not mistaken for the remaining trip`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(title = "Поверните налево · 200 м", text = "ул. Ленина"),
        )
        assertFalse(parsed.hasRouteFacts)
        assertEquals(0, parsed.remainingDistanceMeters)
    }

    @Test fun `a summary-shaped title is accepted when subText is absent`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(title = "12 мин · 5,4 км"),
        )
        assertEquals(720, parsed.remainingTimeSec)
        assertEquals(5400, parsed.remainingDistanceMeters)
    }

    @Test fun `destination comes only from an explicit destination extra`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(subText = "12 мин · 5,4 км") { it.extras.putString("destination", "ТЦ Европа") },
        )
        assertEquals("ТЦ Европа", parsed.destination)
        assertEquals(720, parsed.remainingTimeSec)
    }

    @Test fun `destination is still reported when no summary text parses`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(title = "ул. Ленина") { it.extras.putString("nav_destination_name", "ТЦ Европа") },
        )
        assertEquals("ТЦ Европа", parsed.destination)
        assertTrue(parsed.hasRouteFacts)
    }

    @Test fun `a street name in the title never becomes the destination`() {
        val parsed = GoogleMapsNotificationParser.parse(
            notification(title = "ул. Ленина", subText = "12 мин · 5,4 км"),
        )
        assertEquals("", parsed.destination)
    }

    @Test fun `parseTexts pure seam rejects a lone next-turn distance`() {
        val parsed = GoogleMapsNotificationParser.parseTexts(listOf("200 м"))
        assertFalse(parsed.hasRouteFacts)
    }

    @Test fun `parseTexts pure seam accepts a shaped summary`() {
        val parsed = GoogleMapsNotificationParser.parseTexts(listOf("1 ч 20 мин · 5,4 км"))
        assertEquals(4800, parsed.remainingTimeSec)
        assertEquals(5400, parsed.remainingDistanceMeters)
    }

    @Test fun `shape line carries keys lengths and icon name but never street text`() {
        val n = notification(title = "ул. Ленина", text = "Поверните направо", subText = "12 мин")
        val line = GoogleMapsNotificationParser.shapeLine("com.google.android.apps.maps", n) { "ic_nav" }
        assertTrue(line.contains("android.title"))
        assertTrue(line.contains("title=10"))
        assertTrue(line.contains("ic_nav"))
        assertFalse("shape diagnostics must not leak street text: $line", line.contains("Ленина"))
        assertFalse("shape diagnostics must not leak maneuver text: $line", line.contains("направо"))
    }
}
