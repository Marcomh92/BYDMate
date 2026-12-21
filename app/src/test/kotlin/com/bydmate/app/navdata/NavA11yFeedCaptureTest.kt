package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.cluster.SteeringWheelKeyService
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit N wiring guard: the Google a11y read path in [NavA11yFeed] feeds the extractor's
 * texts into [NavigatorTextCapture] under [NavigatorTextCapture.SOURCE_A11Y_PANEL], so the
 * per-source dedup and the a11y-first ring eviction key off the same tag the holder uses.
 * The node mock pattern mirrors `NavA11yFeedGoogleOwnershipTest`.
 */
@RunWith(RobolectricTestRunner::class)
class NavA11yFeedCaptureTest {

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

    private fun panelRoot(): AccessibilityNodeInfo = googleRoot(
        node(null, null, node("Поверните налево")),
        node("aankomst 19:42"),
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

    @Before
    fun setUp() {
        NavigatorTextCapture.resetForTest()
        NavGuidanceHub.reset()
        NavA11yFeed.enabled = false
        NavA11yFeed.enabled = true
    }

    @After
    fun tearDown() {
        NavA11yFeed.enabled = false
        NavGuidanceHub.reset()
        NavigatorTextCapture.resetForTest()
    }

    @Test
    fun `google a11y reads record under the a11y panel source`() {
        NavigatorTextCapture.start()
        deliver(panelRoot())

        val entry = NavigatorTextCapture.entries().single()
        assertEquals(NavigatorTextCapture.SOURCE_A11Y_PANEL, entry.source)
        assertEquals("a11y_panel_texts", entry.source)
        assertTrue("node texts captured: ${entry.texts}", entry.texts.any { it.second == "aankomst 19:42" })
        assertTrue(
            "texts are keyed by node id: ${entry.texts}",
            entry.texts.all { it.first.startsWith("node_") },
        )

        // A second identical read cleans to the same snapshot under the same source and
        // is suppressed end-to-end, leaving the single captured entry.
        deliver(panelRoot())
        assertEquals(1, NavigatorTextCapture.entries().size)
    }
}
