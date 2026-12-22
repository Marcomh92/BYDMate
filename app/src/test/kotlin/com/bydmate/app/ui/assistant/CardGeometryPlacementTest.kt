package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure placement contract of [computeAssistantCardLayout]: the preferred side wins when it
 * fits, otherwise the feasible side with the largest free area wins with ties broken
 * BELOW, ABOVE, LEFT, RIGHT, and null is returned only when no side has at least 120 dp.
 * All scenarios use density 1f (16 px margins, 8 px gap) unless stated otherwise, so the
 * 40 % width rule clamped to 480..640 dp and the 45 %/60 % height caps give exact pixels.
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
    ): CardWindowLayout? = computeAssistantCardLayout(
        CardPlacementRequest(geometry = geometry, profile = profile, kind = kind, preferred = preferred),
    )

    /** Screen 1000x1000, anchor pill (100,400,200,50): below is 480x450 at y458, above 480x376 at y16. */
    private val centerAnchor = measured(1000, 1000, OverlayRect(100, 400, 200, 50))

    @Test
    fun `preferred above wins even when below has the larger free area`() {
        // Below would be 450 px tall, above only 376 px, but the feasible preference wins.
        val result = layout(centerAnchor, profile(), AssistantCardPosition.ABOVE)

        assertEquals(
            CardWindowLayout(100, 16, 480, 376, AssistantCardPosition.ABOVE),
            result,
        )
    }

    @Test
    fun `fallback picks the largest free area when the preferred side has no room`() {
        // Anchor at y600: below 326 px, above capped at 450 px, right 384 px; left is off-screen.
        val geometry = measured(1000, 1000, OverlayRect(100, 600, 200, 50))

        val result = layout(geometry, profile(), AssistantCardPosition.LEFT)

        assertEquals(
            CardWindowLayout(100, 142, 480, 450, AssistantCardPosition.ABOVE),
            result,
        )
    }

    @Test
    fun `fallback tie between below and right picks below`() {
        // Below and right both allow the full 450 px cap; left is off-screen, above is shorter.
        val result = layout(centerAnchor, profile(), AssistantCardPosition.LEFT)

        assertEquals(
            CardWindowLayout(100, 458, 480, 450, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `fallback tie between above and left picks above when below has under 120dp`() {
        // Screen 1200x800: below has 119 px, above and left both cap at 360 px high, right is off-screen.
        val geometry = measured(1200, 800, OverlayRect(700, 404, 200, 253))

        val result = layout(geometry, profile(1200, 800), AssistantCardPosition.RIGHT)

        assertEquals(
            CardWindowLayout(700, 36, 480, 360, AssistantCardPosition.ABOVE),
            result,
        )
    }

    @Test
    fun `fallback tie between left and right picks left when below and above have under 120dp`() {
        // Tall anchor (700,100,200,800) on 1600x1000: below/above have 76 px, both sides cap at 450 px.
        val geometry = measured(1600, 1000, OverlayRect(700, 100, 200, 800))

        val result = layout(geometry, profile(1600, 1000), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(52, 100, 640, 450, AssistantCardPosition.LEFT),
            result,
        )
    }

    @Test
    fun `each preferred side returns its exact rectangle overlapping neither pill nor dialog`() {
        // Screen 2000x1200, card 640 px wide capped 540 px; union of pill+dialog is (700,500)-(1000,658).
        val pill = OverlayRect(700, 500, 200, 50)
        val dialog = OverlayRect(700, 558, 300, 100)
        val geometry = measured(2000, 1200, pill, dialog)
        val expected = mapOf(
            AssistantCardPosition.BELOW to CardWindowLayout(700, 666, 640, 518, AssistantCardPosition.BELOW),
            AssistantCardPosition.ABOVE to CardWindowLayout(700, 16, 640, 476, AssistantCardPosition.ABOVE),
            AssistantCardPosition.LEFT to CardWindowLayout(52, 500, 640, 540, AssistantCardPosition.LEFT),
            AssistantCardPosition.RIGHT to CardWindowLayout(1008, 500, 640, 540, AssistantCardPosition.RIGHT),
        )

        for ((preferred, want) in expected) {
            val result = layout(geometry, profile(2000, 1200), preferred)

            assertEquals("preferred $preferred", want, result)
            assertNotNull(result)
            val placed = result!!
            assertFalse("preferred $preferred overlaps the pill", intersects(placed, pill))
            assertFalse("preferred $preferred overlaps the dialog", intersects(placed, dialog))
        }
    }

    private fun intersects(layout: CardWindowLayout, rect: OverlayRect): Boolean =
        layout.xPx < rect.right && layout.xPx + layout.widthPx > rect.x &&
            layout.yPx < rect.bottom && layout.yPx + layout.maxHeightPx > rect.y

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
    fun `below with exactly 120dp available fits`() {
        // Legacy rect-less anchor ending at 856 of 1000: y = 856 + 8, available = 984 - 864 = 120.
        val geometry = OverlayGeometry(x = 16, pillBottomY = 800, dialogBottomY = 856, screenHeightPx = 1000)

        val result = layout(geometry, profile(), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(16, 864, 480, 120, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `below with 119dp available and no measured rects returns null`() {
        // One pixel past the boundary: only below exists for rect-less geometry, so nothing fits.
        val geometry = OverlayGeometry(x = 16, pillBottomY = 800, dialogBottomY = 857, screenHeightPx = 1000)

        assertNull(layout(geometry, profile(), AssistantCardPosition.BELOW))
    }

    @Test
    fun `legacy geometry without measured rects offers below for above left and right preferences`() {
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1280)
        val below = CardWindowLayout(16, 328, 480, 576, AssistantCardPosition.BELOW)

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

        assertEquals(
            CardWindowLayout(16, 328, 480, 576, AssistantCardPosition.BELOW),
            result,
        )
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
        // Inset 50: safe top is 66, so above has 126 px and starts exactly at 66.
        val geometry = measured(
            1000, 1000, OverlayRect(100, 200, 200, 50),
            options = MeasuredOptions(insetTopPx = 50),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.ABOVE)

        assertEquals(
            CardWindowLayout(100, 66, 480, 126, AssistantCardPosition.ABOVE),
            result,
        )
    }

    @Test
    fun `bottom inset shrinks the height available below the anchor`() {
        // Inset 100: safe bottom is 884; pill bottom is 600+50=650, so below starts at
        // 650+8=658 and is capped by the 884-658=226 px remaining.
        val geometry = measured(
            1000, 1000, OverlayRect(100, 600, 200, 50),
            options = MeasuredOptions(insetBottomPx = 100),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(100, 658, 480, 226, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `negative insets are treated as zero`() {
        val geometry = measured(
            1000, 1000, OverlayRect(100, 400, 200, 50),
            options = MeasuredOptions(insetTopPx = -50, insetBottomPx = -50),
        )

        val result = layout(geometry, profile(), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(100, 458, 480, 450, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `density scales margins gap and card width`() {
        // Density 2 on 2000x2000: 480 dp card is 960 px, margin 32 px, gap 16 px below y900.
        val geometry = measured(
            2000, 2000, OverlayRect(200, 800, 400, 100),
            options = MeasuredOptions(density = 2f),
        )

        val result = layout(geometry, profile(2000, 2000, 2f), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(200, 916, 960, 900, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `height cap is 45 percent for entity and info and 60 percent for list and confirmation`() {
        val geometry = measured(1000, 1000, OverlayRect(100, 100, 200, 50))
        val caps = mapOf(
            VisibleCardKind.ENTITY to 450,
            VisibleCardKind.INFO to 450,
            VisibleCardKind.LIST to 600,
            VisibleCardKind.CONFIRMATION to 600,
        )

        for ((kind, cap) in caps) {
            val result = layout(geometry, profile(), AssistantCardPosition.BELOW, kind)

            assertEquals("kind $kind", cap, result?.maxHeightPx)
        }
    }

    @Test
    fun `screen narrower than the side margins returns null`() {
        // 20 px wide screen: the safe width is negative, so no candidate can fit horizontally.
        val geometry = OverlayGeometry(x = 0, pillBottomY = 100, dialogBottomY = 100, screenHeightPx = 1000)

        assertNull(layout(geometry, profile(20, 1000), AssistantCardPosition.BELOW))
    }

    @Test
    fun `window layout defaults to below when built without placement`() {
        assertEquals(AssistantCardPosition.BELOW, CardWindowLayout(0, 0, 10, 10).position)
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
            CardWindowLayout(16, 458, 468, 450, AssistantCardPosition.BELOW),
            layout(fiveHundred, profile(500, 1000), AssistantCardPosition.BELOW),
        )

        // 400 dp screen: safe width is 400-32=368 px, below the 480 dp floor.
        val fourHundred = measured(400, 1000, OverlayRect(16, 400, 200, 50))
        assertEquals(
            CardWindowLayout(16, 458, 368, 450, AssistantCardPosition.BELOW),
            layout(fourHundred, profile(400, 1000), AssistantCardPosition.BELOW),
        )
    }

    @Test
    fun `legacy geometry falls back to the profile density for placement`() {
        // No published screen width: the geometry density (default 1f) is ignored and the
        // profile density 2 rules, so margins are 32 px, the gap 16 px, the card 960 px.
        val geometry = OverlayGeometry(x = 64, pillBottomY = 800, dialogBottomY = 900, screenHeightPx = 2000)

        val result = layout(geometry, profile(2000, 2000, 2f), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(64, 916, 960, 900, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `placement falls back to density 1 when geometry and profile densities are invalid`() {
        // Profile density NaN with a rect-less geometry: every dp rule resolves at density 1.
        val geometry = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1000)

        val result = layout(geometry, profile(1000, 1000, Float.NaN), AssistantCardPosition.BELOW)

        assertEquals(
            CardWindowLayout(16, 328, 480, 450, AssistantCardPosition.BELOW),
            result,
        )
    }

    @Test
    fun `list and confirmation heights use the available room between the 45 and 60 percent caps`() {
        // Pill bottom 456: below starts at 464 with 520 px available — above the 450 cap,
        // below the 600 cap, so only the 60 percent kinds grow into the extra room.
        val geometry = measured(1000, 1000, OverlayRect(100, 406, 200, 50))
        val heights = mapOf(
            VisibleCardKind.ENTITY to 450,
            VisibleCardKind.INFO to 450,
            VisibleCardKind.LIST to 520,
            VisibleCardKind.CONFIRMATION to 520,
        )

        for ((kind, height) in heights) {
            val result = layout(geometry, profile(), AssistantCardPosition.BELOW, kind)

            assertEquals("kind $kind", height, result?.maxHeightPx)
        }
    }

    @Test
    fun `side placements are rejected when the safe height is under 120dp`() {
        // 140 px tall screen: safe height is 108 px, so sideAt clamps y to the top yet
        // still has under 120 dp below it — left and right cannot hold the card.
        val geometry = measured(1600, 140, OverlayRect(700, 60, 200, 40))

        assertNull(layout(geometry, profile(1600, 140), AssistantCardPosition.LEFT))
        assertNull(layout(geometry, profile(1600, 140), AssistantCardPosition.RIGHT))
    }
}

/*
 * Logic Verified: preferred side wins when feasible (even with a smaller area); fallback is
 * the largest free area with BELOW, ABOVE, LEFT, RIGHT tie-breaks; null only when no side
 * reaches 120 dp (exact 120 fits, 119 does not) or the width cannot fit the safe area;
 * rect-less legacy geometry offers below only and the 3-arg overload keeps that layout;
 * 16 dp margins clamp the anchor edge, 8 dp gap, insets (negative coerced to zero), density
 * scaling, per-kind height caps, no overlap with measured pill/dialog rects, the BELOW
 * default position, and the 1000 dp roomy threshold. Review-round additions: width capped
 * by the safe width on narrow (400/500 dp) screens, legacy-geometry profile-density
 * fallback and the density-1 fallback when both densities are invalid, LIST/CONFIRMATION
 * growing into room between the 45% and 60% caps, and side rejection when the safe height
 * is under 120 dp.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none (pure functions over value objects).
 * Review Status: reviewed round 1; findings fixed in the fix round.
 */
