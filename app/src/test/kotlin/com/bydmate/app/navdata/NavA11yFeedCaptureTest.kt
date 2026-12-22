package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.cluster.SteeringWheelKeyService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit N wiring guard: the Google a11y read path in [NavA11yFeed] feeds the extractor's
 * texts into [NavigatorTextCapture] under [NavigatorTextCapture.SOURCE_A11Y_PANEL], so the
 * per-source dedup and the a11y-first ring eviction key off the same tag the holder uses.
 * Reads taken while [NavigatorTextCapture] is inactive must not record: the observer is
 * passed only while capture is active at read start.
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

    private fun guidanceRoot(): AccessibilityNodeInfo = googleRoot(
        node(null, null, node("Turn left"), node("200 m")),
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

    @Test
    fun `google read with capture inactive records nothing`() {
        assertFalse("capture starts inactive after reset", NavigatorTextCapture.isActive())

        deliver(guidanceRoot())

        // Positive control: the read really ran and fed the hub, so the empty ring
        // below is the gate working, not an inert delivery.
        val snapshot = NavGuidanceHub.snapshot()
        assertTrue("guidance read fed the hub", snapshot.active)
        assertEquals(NavGuidanceHub.GuidanceFamily.GOOGLE, NavGuidanceHub.activeFamily())
        assertEquals(NavManeuverCodes.GAODE_LEFT, snapshot.maneuverGaode)
        assertTrue("no capture recorded", NavigatorTextCapture.entries().isEmpty())
        assertTrue("no dump lines either", NavigatorTextCapture.lines().isEmpty())
    }

    @Test
    fun `google read with capture inactive passes no text observer`() {
        // The literal-null half of the gate: with capture inactive the extractor must
        // receive no observer at all, so it builds no text list. Behavioural tests
        // cannot see an unconditional lambda that checks a captured isActive()
        // snapshot itself; this verify can.
        mockkObject(GoogleMapsA11yExtractor)
        try {
            every { GoogleMapsA11yExtractor.read(any(), any()) } returns
                GoogleMapsA11yExtractor.Result.Panel(NavManeuverCodes.GAODE_LEFT)

            deliver(panelRoot())

            verify(exactly = 1) {
                GoogleMapsA11yExtractor.read(any(), isNull())
            }
        } finally {
            unmockkObject(GoogleMapsA11yExtractor)
        }
    }

    @Test
    fun `capture started during the walk does not record the in-flight read`() {
        // The read decides onTexts from isActive() before the walk. Starting capture from a
        // node text read mid-walk must therefore not record this read: with a lambda passed
        // unconditionally, the extractor would invoke it after the walk into a now-active
        // capture and append an entry, which is exactly what the gate prevents.
        val flipped = AtomicBoolean(false)
        val flipNode = node("aankomst 19:42")
        // A later stub on the same property replaces the helper's plain text answer.
        every { flipNode.text } answers {
            if (flipped.compareAndSet(false, true)) NavigatorTextCapture.start()
            "aankomst 19:42"
        }

        deliver(googleRoot(flipNode))

        assertTrue("capture was started mid-walk", NavigatorTextCapture.isActive())
        assertTrue(
            "in-flight read not recorded: ${NavigatorTextCapture.entries()}",
            NavigatorTextCapture.entries().isEmpty(),
        )
    }

    @Test
    fun `capture starting between reads records the next google read`() {
        deliver(panelRoot())
        assertTrue(NavigatorTextCapture.entries().isEmpty())

        NavigatorTextCapture.start()
        deliver(panelRoot())

        val entry = NavigatorTextCapture.entries().single()
        assertEquals(NavigatorTextCapture.SOURCE_A11Y_PANEL, entry.source)
        assertTrue("node texts captured: ${entry.texts}", entry.texts.any { it.second == "aankomst 19:42" })
    }
}
