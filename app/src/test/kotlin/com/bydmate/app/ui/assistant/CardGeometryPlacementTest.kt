package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure placement contract of [computeAssistantCardLayout]: the card wraps its content up to
 * 90 % (entity/info) or 100 % (list/confirmation) of the screen, bounded by the safe area. The
 * preferred side wins when the content fits there, otherwise the side with the most room, ties
 * broken BELOW, ABOVE, LEFT, RIGHT. Under 320 dp of room everywhere a taller card may overlap the
 * anchor inside the safe area; null is returned only when no side has at least 120 dp.
 * All scenarios use density 1f (16 px margins, 8 px gap) unless stated otherwise.
 */
class CardGeometryPlacementTest {

    private fun profile(widthPx: Int = 1000, heightPx: Int = 1000, density: Float = 1f) =
        CardDisplayProfile(widthPx, heightPx, density)

    /** Density and system-bar insets for [measured], grouped so its list stays within bounds. */
    private data class MeasuredOptions(
        val density: Float = 1f,
        val insetTopPx: Int = 0,
        val insetBottomPx: Int = 0,
    )

    /** Geometry with measured rects; the anchor is the union of [pill] and [dialog]. */
    private fun measured(
        screenWidthPx: Int,
        screenHeightPx: Int,
        pill: OverlayRect,
        dialog: OverlayRect = OverlayRect(0, 0, 0, 0),
        options: MeasuredOptions = MeasuredOptions(),
    ) = OverlayGeometry(
        x = pill.x,
        pillBottomY = pill.bottom,
        dialogBottomY = if (dialog.width > 0 && dialog.height > 0) dialog.bottom else pill.bottom,
        screenHeightPx = screenHeightPx,
        screenWidthPx = screenWidthPx,
        density = options.density,
        pillRect = pill,
        dialogRect = dialog,
        insetTopPx = options.insetTopPx,
        insetBottomPx = options.insetBottomPx,
    )

    private fun layout(
        geometry: OverlayGeometry,
        profile: CardDisplayProfile,
        preferred: AssistantCardPosition,
        kind: VisibleCardKind = VisibleCardKind.ENTITY,
        contentHeightPx: Int? = null,
    ): CardWindowLayout? = computeAssistantCardLayout(
        CardPlacementRequest(
            geometry = geometry,
            profile = profile,
            kind = kind,
            preferred = preferred,
            contentHeightPx = contentHeightPx,
        ),
    )

    /** Screen 1000x1000, anchor pill (100,400,200,50): 526 px below, 376 px above. */
    private val centerAnchor = measured(1000, 1000, OverlayRect(100, 400, 200, 50))

    /** Pill (300,600,400,50) on 1000x1000: no room left or right, 576 px above, 326 px below. */
    private val lowWideAnchor = measured(1000, 1000, OverlayRect(300, 600, 400, 50))

    /** Screen 2000x1200; union of pill and dialog is (700,500)-(1000,658), 640 px card. */
    private val wideAnchor = measured(
        2000, 1200, OverlayRect(700, 500, 200, 50), OverlayRect(700, 558, 300, 100),
    )

    @Test
    fun `preferred above wins even when below has the larger free area`() {
        val result = layout(centerAnchor, profile(), AssistantCardPosition.ABOVE)

        assertEquals(CardWindowLayout(100, 16, 480, 376, AssistantCardPosition.ABOVE), result)
    }

    @Test
    fun `fallback picks the side with the most room when the preferred side has none`() {
        // Above has 576 px, below 326 px, left and right are off-screen.
        val result = layout(lowWideAnchor, profile(), AssistantCardPosition.LEFT)

        assertEquals(CardWindowLayout(300, 16, 480, 576, AssistantCardPosition.ABOVE), result)
    }

    @Test
    fun `fallback prefers a side card with the full safe height over below and above`() {
        // Below 526, above 376, right can slide up and use the whole 900 px cap.
        val result = layout(centerAnchor, profile(), AssistantCardPosition.LEFT)

        assertEquals(CardWindowLayout(308, 84, 480, 900, AssistantCardPosition.RIGHT), result)
    }

    @Test
    fun `fallback tie between below and right picks below`() {
        // Pill at the top: below has 910 px and right 900, both capped at 900.
        val geometry = measured(1000, 1000, OverlayRect(100, 16, 200, 50))

        val result = layout(geometry, profile(), AssistantCardPosition.LEFT)

        assertEquals(CardWindowLayout(100, 74, 480, 900, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `fallback tie between above and left picks above`() {
        // 1200x800: above and left both reach the 720 px cap, right is off-screen.
        val geometry = measured(1200, 800, OverlayRect(700, 744, 200, 30))

        val result = layout(geometry, profile(1200, 800), AssistantCardPosition.RIGHT)

        assertEquals(CardWindowLayout(700, 16, 480, 720, AssistantCardPosition.ABOVE), result)
    }

    @Test
    fun `fallback tie between left and right picks left when below and above have under 120dp`() {
        val geometry = measured(1600, 1000, OverlayRect(700, 100, 200, 800))

        val result = layout(geometry, profile(1600, 1000), AssistantCardPosition.BELOW)

        assertEquals(CardWindowLayout(52, 84, 640, 900, AssistantCardPosition.LEFT), result)
    }

    @Test
    fun `each preferred side returns its exact rectangle overlapping neither pill nor dialog`() {
        val expected = mapOf(
            AssistantCardPosition.BELOW to CardWindowLayout(700, 666, 640, 518, AssistantCardPosition.BELOW),
            AssistantCardPosition.ABOVE to CardWindowLayout(700, 16, 640, 476, AssistantCardPosition.ABOVE),
            AssistantCardPosition.LEFT to CardWindowLayout(52, 104, 640, 1080, AssistantCardPosition.LEFT),
            AssistantCardPosition.RIGHT to CardWindowLayout(1008, 104, 640, 1080, AssistantCardPosition.RIGHT),
        )

        for ((preferred, want) in expected) {
            val result = layout(wideAnchor, profile(2000, 1200), preferred)

            assertEquals("preferred $preferred", want, result)
            assertNotNull(result)
            val placed = result!!
            assertFalse("preferred $preferred overlaps the pill", intersects(placed, wideAnchor.pillRect))
            assertFalse("preferred $preferred overlaps the dialog", intersects(placed, wideAnchor.dialogRect))
        }
    }

    private fun intersects(layout: CardWindowLayout, rect: OverlayRect): Boolean =
        layout.xPx < rect.right && layout.xPx + layout.widthPx > rect.x &&
            layout.yPx < rect.bottom && layout.yPx + layout.heightPx > rect.y

    @Test
    fun `short card sits right next to the anchor on every side`() {
        val expected = mapOf(
            AssistantCardPosition.BELOW to CardWindowLayout(700, 666, 640, 518, AssistantCardPosition.BELOW, 150),
            // Bottom edge 492 = anchor top 500 - 8 px gap.
            AssistantCardPosition.ABOVE to CardWindowLayout(700, 342, 640, 476, AssistantCardPosition.ABOVE, 150),
            AssistantCardPosition.LEFT to CardWindowLayout(52, 500, 640, 1080, AssistantCardPosition.LEFT, 150),
            AssistantCardPosition.RIGHT to CardWindowLayout(1008, 500, 640, 1080, AssistantCardPosition.RIGHT, 150),
        )

        for ((preferred, want) in expected) {
            val result = layout(wideAnchor, profile(2000, 1200), preferred, contentHeightPx = 150)

            assertEquals("preferred $preferred", want, result)
        }
    }

    @Test
    fun `content exactly filling the preferred side stays and one pixel more moves to the roomier side`() {
        val anchor = measured(1000, 1000, OverlayRect(300, 400, 400, 50))

        assertEquals(
            CardWindowLayout(300, 16, 480, 376, AssistantCardPosition.ABOVE, 376),
            layout(anchor, profile(), AssistantCardPosition.ABOVE, contentHeightPx = 376),
        )
        assertEquals(
            CardWindowLayout(300, 458, 480, 526, AssistantCardPosition.BELOW, 377),
            layout(anchor, profile(), AssistantCardPosition.ABOVE, contentHeightPx = 377),
        )
    }

    @Test
    fun `content taller than every side scrolls on the roomiest one without covering the anchor`() {
        val result = layout(lowWideAnchor, profile(), AssistantCardPosition.BELOW, contentHeightPx = 800)

        assertEquals(CardWindowLayout(300, 16, 480, 576, AssistantCardPosition.ABOVE, 576), result)
    }

    @Test
    fun `tall card covers the anchor only when every side has under 320dp`() {
        // 320 px above and below: scroll next to the anchor.
        val comfortable = measured(1000, 1000, OverlayRect(300, 344, 400, 312))
        assertEquals(
            CardWindowLayout(300, 664, 480, 320, AssistantCardPosition.BELOW, 320),
            layout(comfortable, profile(), AssistantCardPosition.BELOW, contentHeightPx = 500),
        )

        // 319 px above and below: the card takes its content height and overlaps.
        val cramped = measured(1000, 1000, OverlayRect(300, 343, 400, 314))
        assertEquals(
            CardWindowLayout(300, 484, 480, 900, AssistantCardPosition.BELOW, 500),
            layout(cramped, profile(), AssistantCardPosition.BELOW, contentHeightPx = 500),
        )
    }

    @Test
    fun `short card stays beside the anchor even when every side has under 320dp`() {
        val cramped = measured(1000, 1000, OverlayRect(300, 343, 400, 314))

        val result = layout(cramped, profile(), AssistantCardPosition.BELOW, contentHeightPx = 200)

        assertEquals(CardWindowLayout(300, 665, 480, 319, AssistantCardPosition.BELOW, 200), result)
    }

    @Test
    fun `no side with at least 120dp returns null for every preferred side`() {
        // Full-width tall anchor: above 76 px, below 111 px, left/right off-screen.
        val geometry = measured(1000, 1000, OverlayRect(16, 100, 968, 765))

        for (preferred in AssistantCardPosition.entries) {
            assertNull(
                "preferred $preferred must not rescue a placement with no feasible side",
                layout(geometry, profile(), preferred),
            )
        }
    }

    @Test
    fun `below with exactly 120dp is a candidate and an unmeasured card overlaps within the safe area`() {
        // Legacy rect-less anchor ending at 856 of 1000: y = 856 + 8, available = 984 - 864 = 120.
        val geometry = OverlayGeometry(x = 16, pillBottomY = 800, dialogBottomY = 856, screenHeightPx = 1000)

        assertEquals(
            CardWindowLayout(16, 84, 480, 900, AssistantCardPosition.BELOW),
            layout(geometry, profile(), AssistantCardPosition.BELOW),
        )
        assertEquals(
            CardWindowLayout(16, 864, 480, 120, AssistantCardPosition.BELOW, 100),
            layout(geometry, profile(), AssistantCardPosition.BELOW, contentHeightPx = 100),
        )
    }

    @Test
    fun `below with 119dp available and no measured rects returns null`() {
        val geometry = OverlayGeometry(x = 16, pillBottomY = 800, dialogBottomY = 857, screenHeightPx = 1000)

        assertNull(layout(geometry, profile(), AssistantCardPosition.BELOW))
    }

    @Test
    fun `legacy geometry without measured rects offers below for above left and right preferences`() {
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1280)
        val below = CardWindowLayout(16, 328, 480, 936, AssistantCardPosition.BELOW)

        for (preferred in listOf(
            AssistantCardPosition.ABOVE,
            AssistantCardPosition.LEFT,
            AssistantCardPosition.RIGHT,
        )) {
            assertEquals("preferred $preferred", below, layout(geometry, profile(1000, 1280), preferred))
        }
    }

    @Test
    fun `legacy overload returns the below layout for a roomy anchor`() {
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1280)

        val result = computeAssistantCardLayout(geometry, profile(1000, 1280), VisibleCardKind.ENTITY)

        assertEquals(CardWindowLayout(16, 328, 480, 936, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `anchor left edge outside the safe area is clamped to the margins`() {
        // Left bound: anchor x = 0 lands on the 16 px margin, not on the anchor edge.
        val leftEdge = measured(1000, 1000, OverlayRect(0, 400, 200, 50))
        assertEquals(16, layout(leftEdge, profile(), AssistantCardPosition.BELOW)?.xPx)

        // Right bound: anchor x = 900 lands on safeRight - width = 984 - 480 = 504.
        val rightEdge = measured(1000, 1000, OverlayRect(900, 400, 80, 50))
        assertEquals(504, layout(rightEdge, profile(), AssistantCardPosition.BELOW)?.xPx)
    }

    @Test
    fun `top inset raises the safe top for an above placement`() {
        // Inset 50: safe top is 66, so above has exactly 126 px.
        val geometry = measured(
            1000, 1000, OverlayRect(100, 200, 200, 50),
            options = MeasuredOptions(insetTopPx = 50),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.ABOVE, contentHeightPx = 126)

        assertEquals(CardWindowLayout(100, 66, 480, 126, AssistantCardPosition.ABOVE), result)
    }

    @Test
    fun `bottom inset shrinks the height available below the anchor`() {
        // Inset 100: safe bottom is 884; below starts at 658 with 226 px left.
        val geometry = measured(
            1000, 1000, OverlayRect(100, 600, 200, 50),
            options = MeasuredOptions(insetBottomPx = 100),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.BELOW, contentHeightPx = 226)

        assertEquals(CardWindowLayout(100, 658, 480, 226, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `negative insets are treated as zero`() {
        val geometry = measured(
            1000, 1000, OverlayRect(100, 400, 200, 50),
            options = MeasuredOptions(insetTopPx = -50, insetBottomPx = -50),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.BELOW)

        assertEquals(CardWindowLayout(100, 458, 480, 526, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `density scales margins gap and card width`() {
        // Density 2 on 2000x2000: 480 dp card is 960 px, margin 32 px, gap 16 px below y900.
        val geometry = measured(
            2000, 2000, OverlayRect(200, 800, 400, 100),
            options = MeasuredOptions(density = 2f),
        )

        val result = layout(geometry, profile(2000, 2000, 2f), AssistantCardPosition.BELOW)

        assertEquals(CardWindowLayout(200, 916, 960, 1052, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `height cap is 90 percent for entity and info and the safe area for list and confirmation`() {
        val geometry = measured(1000, 1000, OverlayRect(100, 100, 200, 50))
        val caps = mapOf(
            VisibleCardKind.ENTITY to 900,
            VisibleCardKind.INFO to 900,
            VisibleCardKind.LIST to 968,
            VisibleCardKind.CONFIRMATION to 968,
        )

        for ((kind, cap) in caps) {
            val result = layout(geometry, profile(), AssistantCardPosition.RIGHT, kind, contentHeightPx = 5_000)

            assertEquals("kind $kind", cap, result?.maxHeightPx)
            assertEquals("kind $kind", cap, result?.heightPx)
        }
    }

    @Test
    fun `system bar insets bound every height cap`() {
        val geometry = measured(
            1000, 1000, OverlayRect(100, 100, 200, 50),
            options = MeasuredOptions(insetTopPx = 50, insetBottomPx = 50),
        )

        for (kind in VisibleCardKind.entries) {
            val result = layout(geometry, profile(), AssistantCardPosition.RIGHT, kind)

            assertEquals("kind $kind", 868, result?.maxHeightPx)
            assertEquals("kind $kind", 66, result?.yPx)
        }
    }

    @Test
    fun `screen narrower than the side margins returns null`() {
        val geometry = OverlayGeometry(x = 0, pillBottomY = 100, dialogBottomY = 100, screenHeightPx = 1000)

        assertNull(layout(geometry, profile(20, 1000), AssistantCardPosition.BELOW))
    }

    @Test
    fun `window layout defaults to below and full height when built without placement`() {
        val layout = CardWindowLayout(0, 0, 10, 20)

        assertEquals(AssistantCardPosition.BELOW, layout.position)
        assertEquals(20, layout.heightPx)
    }

    @Test
    fun `layout profile switches from compact to roomy at exactly 1000dp`() {
        assertEquals(CardLayoutProfile.COMPACT, CardLayoutProfile.of(profile(1000, 999)))
        assertEquals(CardLayoutProfile.ROOMY, CardLayoutProfile.of(profile(1000, 1000)))
    }

    @Test
    fun `card width is capped by the safe width on narrow screens`() {
        // 500 dp screen: the 480 dp floor is capped to the safe width 500-32=468 px.
        val fiveHundred = measured(500, 1000, OverlayRect(16, 400, 200, 50))
        assertEquals(
            CardWindowLayout(16, 458, 468, 526, AssistantCardPosition.BELOW),
            layout(fiveHundred, profile(500, 1000), AssistantCardPosition.BELOW),
        )

        // 400 dp screen: safe width is 400-32=368 px, below the 480 dp floor.
        val fourHundred = measured(400, 1000, OverlayRect(16, 400, 200, 50))
        assertEquals(
            CardWindowLayout(16, 458, 368, 526, AssistantCardPosition.BELOW),
            layout(fourHundred, profile(400, 1000), AssistantCardPosition.BELOW),
        )
    }

    @Test
    fun `legacy geometry falls back to the profile density for placement`() {
        // No published screen width: the profile density 2 rules (32 px margins, 16 px gap).
        val geometry = OverlayGeometry(x = 64, pillBottomY = 800, dialogBottomY = 900, screenHeightPx = 2000)

        val result = layout(geometry, profile(2000, 2000, 2f), AssistantCardPosition.BELOW)

        assertEquals(CardWindowLayout(64, 916, 960, 1052, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `placement falls back to density 1 when geometry and profile densities are invalid`() {
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1000)

        val result = layout(geometry, profile(1000, 1000, Float.NaN), AssistantCardPosition.BELOW)

        assertEquals(CardWindowLayout(16, 328, 480, 656, AssistantCardPosition.BELOW), result)
    }

    @Test
    fun `side placements are rejected when the safe height is under 120dp`() {
        val geometry = measured(1600, 140, OverlayRect(700, 60, 200, 40))

        assertNull(layout(geometry, profile(1600, 140), AssistantCardPosition.LEFT))
        assertNull(layout(geometry, profile(1600, 140), AssistantCardPosition.RIGHT))
    }

    /** One screen of the sweep below. */
    private data class Screen(val width: Int, val height: Int, val insetTop: Int = 0, val insetBottom: Int = 0)

    @Suppress("NestedBlockDepth") // a sweep over every combination
    @Test
    fun `every placement stays in the safe area and covers the anchor only when no side is comfortable`() {
        val screens = listOf(Screen(1000, 1000), Screen(1000, 600), Screen(1600, 900, 40, 60))
        val sizes = listOf(200 to 50, 400 to 314, 700 to 400)
        for (screen in screens) {
            val top = 16 + screen.insetTop
            val bottom = screen.height - 16 - screen.insetBottom
            for ((width, height) in sizes.filter { it.second <= bottom - top }) {
                for (x in listOf(16, 300, screen.width - 16 - width)) {
                    for (y in listOf(top, (top + bottom - height) / 2, bottom - height)) {
                        val geometry = measured(
                            screen.width, screen.height, OverlayRect(x, y, width, height),
                            options = MeasuredOptions(insetTopPx = screen.insetTop, insetBottomPx = screen.insetBottom),
                        )
                        assertSweepAnchor(geometry, screen)
                    }
                }
            }
        }
    }

    @Suppress("NestedBlockDepth") // a sweep over every combination
    private fun assertSweepAnchor(geometry: OverlayGeometry, screen: Screen) {
        val display = profile(screen.width, screen.height)
        val top = 16 + screen.insetTop
        val right = screen.width - 16
        val bottom = screen.height - 16 - screen.insetBottom
        val pill = geometry.pillRect
        for (kind in VisibleCardKind.entries) {
            for (preferred in AssistantCardPosition.entries) {
                for (content in listOf(null, 1, 150, 319, 320, 600, 5_000)) {
                    val case = "$screen pill=$pill kind=$kind preferred=$preferred content=$content"
                    val result = layout(geometry, display, preferred, kind, content)
                    val cardWidth = minOf(maxOf((screen.width * 0.4f).toInt(), 480), 640)
                    val sideFits = pill.x - 8 - cardWidth >= 16 || pill.right + 8 + cardWidth <= right
                    val bestRoom = maxOf(
                        pill.y - 8 - top,
                        bottom - pill.bottom - 8,
                        if (sideFits) bottom - top else 0,
                    )
                    assertEquals("null only without 120 px anywhere: $case", bestRoom < 120, result == null)
                    if (result == null) continue
                    assertInside(result, top, right, bottom, case)
                    assertEquals("occupied height: $case", minOf(content ?: result.maxHeightPx, result.maxHeightPx), result.heightPx)
                    if (intersects(result, pill)) {
                        assertTrue("covers the anchor despite room $bestRoom: $case", bestRoom < minOf(content ?: 320, 320))
                    }
                    for (drag in listOf(-5_000f, 5_000f)) {
                        val dragged = placeCardLayout(result, geometry, display, drag, drag).layout
                        assertInside(dragged, top, right, bottom, "drag $drag: $case")
                    }
                }
            }
        }
    }

    private fun assertInside(layout: CardWindowLayout, top: Int, right: Int, bottom: Int, case: String) {
        assertTrue("left of safe area $layout: $case", layout.xPx >= 16)
        assertTrue("above safe area $layout: $case", layout.yPx >= top)
        assertTrue("right of safe area $layout: $case", layout.xPx + layout.widthPx <= right)
        assertTrue("below safe area $layout: $case", layout.yPx + layout.heightPx <= bottom)
    }
}
