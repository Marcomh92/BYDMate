package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.cluster.SteeringWheelKeyService
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * U3/M2: `googleOwnsHub()` gating in the Google a11y read path. A Panel/None read may feed
 * facts, keep the route alive, or count a missed read only while the hub is empty or
 * Google-owned; a Yandex-owned hub must stay untouched by Google panel reads, and a panel
 * seen long after the last Google guidance read must not feed facts either.
 */
@RunWith(RobolectricTestRunner::class)
class NavA11yFeedGoogleOwnershipTest {

    private fun node(
        text: String? = null,
        pkg: String? = null,
        vararg children: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo {
        val node = mockk<AccessibilityNodeInfo>(relaxed = true)
        every { node.text } returns text
        every { node.contentDescription } returns null
        every { node.packageName } returns pkg
        every { node.isVisibleToUser } returns true
        every { node.isScrollable } returns false
        every { node.childCount } returns children.size
        every { node.getChild(any()) } answers { children[firstArg()] }
        return node
    }

    private fun googleRoot(vararg children: AccessibilityNodeInfo): AccessibilityNodeInfo =
        node(null, NavPackages.GOOGLE_MAPS_ORIGINAL, *children)

    private fun guidanceRoot(arrival: String = "19:42"): AccessibilityNodeInfo = googleRoot(
        node(null, null, node("Поверните направо"), node("200 м")),
        node("12 мин · 5,4 км · Прибытие $arrival"),
    )

    private fun panelRoot(arrival: String): AccessibilityNodeInfo = googleRoot(
        node(null, null, node("Поверните налево")),
        node("Прибытие $arrival"),
    )

    private fun deliver(root: AccessibilityNodeInfo) {
        val service = mockk<SteeringWheelKeyService> {
            every { findNavigatorRoot() } returns root
        }
        val event = mockk<AccessibilityEvent> {
            every { packageName } returns NavPackages.GOOGLE_MAPS_ORIGINAL
            every { eventType } returns AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        }
        // Bypass the 500 ms debounce: each delivery is a fresh read decision.
        NavA11yFeed.lastProcessMs = 0L
        NavA11yFeed.onEvent(service, event)
    }

    @Before fun setUp() {
        NavGuidanceHub.reset()
        NavA11yFeed.enabled = false
        NavA11yFeed.enabled = true
    }

    @After fun tearDown() {
        NavA11yFeed.enabled = false
        NavGuidanceHub.reset()
    }

    @Test fun `panel facts feed the hub while google guidance was read recently`() {
        deliver(guidanceRoot())
        val guided = NavGuidanceHub.snapshot()
        assertTrue(guided.active)
        assertEquals(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily())
        assertEquals("19:42", guided.routeFacts.arrivalTime)

        deliver(panelRoot(arrival = "20:15"))

        val afterPanel = NavGuidanceHub.snapshot()
        assertEquals("panel arrival adopted within the keep-alive window", "20:15", afterPanel.routeFacts.arrivalTime)
        assertTrue(afterPanel.active)
    }

    @Test fun `panel facts do not feed a yandex-owned hub`() {
        val realNow = System.currentTimeMillis()
        NavGuidanceHub.update(
            NavGuidance(maneuverGaode = 2, distanceMeters = 300, road = "ул. Ленина"),
            NavGuidanceHub.Source.A11Y,
            nowMs = realNow,
        )
        assertEquals(NavGuidanceHub.GuidanceFamily.YANDEX, NavGuidanceHub.activeFamily())

        deliver(panelRoot(arrival = "20:15"))

        val s = NavGuidanceHub.snapshot()
        assertTrue(s.active)
        assertEquals("ul. Lenina road untouched", "ул. Ленина", s.road)
        assertFalse("foreign panel must not feed google facts", s.routeFacts.hasData)
        assertEquals(NavGuidanceHub.GuidanceFamily.YANDEX, NavGuidanceHub.activeFamily())
    }

    @Test fun `none read leaves a yandex-owned hub untouched`() {
        val realNow = System.currentTimeMillis()
        NavGuidanceHub.update(
            NavGuidance(maneuverGaode = 2, distanceMeters = 300, road = "ул. Ленина"),
            NavGuidanceHub.Source.A11Y,
            nowMs = realNow,
        )
        deliver(googleRoot(node("12 мин · 5,4 км")))

        val s = NavGuidanceHub.snapshot()
        assertTrue(s.active)
        assertEquals("ул. Ленина", s.road)
        assertFalse(s.routeFacts.hasData)
    }

    @Test fun `panel without a recent guidance read does not feed facts even when google owns the hub`() {
        val realNow = System.currentTimeMillis()
        NavGuidanceHub.updateRouteFacts(
            NavRouteFacts("", 600, 4000, "19:00", "google_notification", realNow),
            NavGuidanceHub.GuidanceFamily.GOOGLE,
            nowMs = realNow,
        )
        // No guidance read happened in this episode (lastGoogleGuidanceMs == 0), so the
        // panel is outside the keep-alive window and must not replace the facts.
        deliver(panelRoot(arrival = "20:15"))

        val s = NavGuidanceHub.snapshot()
        assertEquals("19:00", s.routeFacts.arrivalTime)
        assertEquals(600, s.routeFacts.remainingTimeSec)
    }
}
