package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.ui.overlay.OverlayGeometry
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Drag-offset contract of [placeCardLayout], the pure seam behind the card window's
 * in-memory drag: the offset is applied to the geometry-derived base layout and clamped by
 * `OverlayClamp.clampCardPosition` inside the safe area (16 dp margins plus insets, so on a
 * 1000x1000 density-1 screen the safe area is 16..984). The returned offset is the clamped
 * one — drag slack absorbed by the clamp is dropped, so a later anchor update cannot jump
 * by the stale excess. Screen 1000x1000, base card 480x450 at (100,400) unless stated.
 */
class CardPlaceLayoutTest {

    private val base = CardWindowLayout(100, 400, 480, 450, AssistantCardPosition.BELOW)

    private fun profile(density: Float = 1f) = CardDisplayProfile(1000, 1000, density)

    private fun anchor(
        screenWidthPx: Int = 1000,
        screenHeightPx: Int = 1000,
        density: Float = 1f,
        insetTopPx: Int = 0,
        insetBottomPx: Int = 0,
    ) = OverlayGeometry(
        x = 100,
        pillBottomY = 400,
        dialogBottomY = 400,
        screenHeightPx = screenHeightPx,
        screenWidthPx = screenWidthPx,
        density = density,
        insetTopPx = insetTopPx,
        insetBottomPx = insetBottomPx,
    )

    private fun place(
        offsetXPx: Float,
        offsetYPx: Float,
        baseLayout: CardWindowLayout = base,
        anchorGeometry: OverlayGeometry = anchor(),
        displayProfile: CardDisplayProfile = profile(),
    ): CardPlacement = placeCardLayout(baseLayout, anchorGeometry, displayProfile, offsetXPx, offsetYPx)

    @Test
    fun `zero offset keeps the base layout and reports zero offsets`() {
        val placement = place(0f, 0f)

        assertEquals(base, placement.layout)
        assertEquals(0f, placement.offsetXPx, 0.001f)
        assertEquals(0f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `offset inside the safe area moves the layout and keeps the raw offset and position`() {
        val placement = place(30f, -20f)

        assertEquals(
            CardWindowLayout(130, 380, 480, 450, AssistantCardPosition.BELOW),
            placement.layout,
        )
        assertEquals(30f, placement.offsetXPx, 0.001f)
        assertEquals(-20f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `fractional offset rounds the layout position but keeps the raw offset when unclamped`() {
        // 10.6 px rounds to 11 px on screen; the stored offset stays fractional so repeated
        // drag events accumulate against the same base instead of drifting by rounding.
        val placement = place(10.6f, 5.4f)

        assertEquals(111, placement.layout.xPx)
        assertEquals(405, placement.layout.yPx)
        assertEquals(10.6f, placement.offsetXPx, 0.001f)
        assertEquals(5.4f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `offset beyond the right and bottom edges clamps and drops the absorbed slack`() {
        // Max corner is (984-480, 984-450) = (504,534); returned offsets are that corner
        // relative to the base, not the requested 1000 px.
        val placement = place(1000f, 1000f)

        assertEquals(504, placement.layout.xPx)
        assertEquals(534, placement.layout.yPx)
        assertEquals(404f, placement.offsetXPx, 0.001f)
        assertEquals(134f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `drag clamp uses the occupied height of a short card, not its height cap`() {
        val short = CardWindowLayout(100, 400, 480, 900, AssistantCardPosition.BELOW, heightPx = 200)

        val placement = place(0f, 1000f, baseLayout = short)

        assertEquals(784, placement.layout.yPx)
        assertEquals(384f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `offset beyond the left and top edges clamps to the margins and renormalizes`() {
        val placement = place(-1000f, -1000f)

        assertEquals(16, placement.layout.xPx)
        assertEquals(16, placement.layout.yPx)
        assertEquals(-84f, placement.offsetXPx, 0.001f)
        assertEquals(-384f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `stored offset reapplies to the new base after an anchor geometry update`() {
        // Mirrors CardWindow.onAnchor: the base moves with the anchor, the drag offset follows.
        val shown = place(40f, 20f)
        assertEquals(140, shown.layout.xPx)
        assertEquals(420, shown.layout.yPx)

        val movedBase = CardWindowLayout(300, 200, 480, 450, AssistantCardPosition.BELOW)
        val afterAnchorMove = place(shown.offsetXPx, shown.offsetYPx, baseLayout = movedBase)

        assertEquals(340, afterAnchorMove.layout.xPx)
        assertEquals(220, afterAnchorMove.layout.yPx)
        assertEquals(40f, afterAnchorMove.offsetXPx, 0.001f)
        assertEquals(20f, afterAnchorMove.offsetYPx, 0.001f)
    }

    @Test
    fun `legacy anchor without a published screen size is completed from the profile before clamping`() {
        // OverlayClamp leaves an unknown display unclamped; placeCardLayout must complete the
        // legacy geometry from the profile so a huge drag still stops at the safe corner.
        val legacy = anchor(screenWidthPx = 0, screenHeightPx = 0)

        val placement = place(1000f, 1000f, anchorGeometry = legacy)

        assertEquals(504, placement.layout.xPx)
        assertEquals(534, placement.layout.yPx)
        assertEquals(404f, placement.offsetXPx, 0.001f)
        assertEquals(134f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `invalid anchor density falls back to the profile density for the clamp`() {
        // NaN density (as a corrupt published geometry could carry) must not clamp with
        // density-1 margins (16 px): the profile density 2 gives 32 px margins, corner (488,518).
        val corrupt = anchor(density = Float.NaN)

        val placement = place(1000f, 1000f, anchorGeometry = corrupt, displayProfile = profile(2f))

        assertEquals(488, placement.layout.xPx)
        assertEquals(518, placement.layout.yPx)
        assertEquals(388f, placement.offsetXPx, 0.001f)
        assertEquals(118f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `insets bound the clamped drag position on every edge`() {
        // Top inset 50: safe top 66; bottom inset 100: safe bottom 884, so max y = 884-450.
        val insetAnchor = anchor(insetTopPx = 50, insetBottomPx = 100)

        val placement = place(-1000f, 1000f, anchorGeometry = insetAnchor)

        assertEquals(16, placement.layout.xPx)
        assertEquals(434, placement.layout.yPx)
        assertEquals(-84f, placement.offsetXPx, 0.001f)
        assertEquals(34f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `out of bounds base with zero offset is clamped and the offset renormalized`() {
        // Base x=900 is past the safe corner 504 even before any drag: the clamped layout
        // wins and the returned offset is 504-900=-396, so no stale slack survives.
        val outside = CardWindowLayout(900, 400, 480, 450, AssistantCardPosition.BELOW)

        val placement = place(0f, 0f, baseLayout = outside)

        assertEquals(
            CardWindowLayout(504, 400, 480, 450, AssistantCardPosition.BELOW),
            placement.layout,
        )
        assertEquals(-396f, placement.offsetXPx, 0.001f)
        assertEquals(0f, placement.offsetYPx, 0.001f)
    }

    @Test
    fun `oversized card keeps its top-left safe bound at zero offset`() {
        // A card larger than the safe area cannot fit anywhere: OverlayClamp keeps the
        // top-left bound (16,16) and preserves the oversized width/height untouched.
        val oversized = CardWindowLayout(100, 400, 2000, 2000, AssistantCardPosition.BELOW)

        val placement = place(0f, 0f, baseLayout = oversized)

        assertEquals(
            CardWindowLayout(16, 16, 2000, 2000, AssistantCardPosition.BELOW),
            placement.layout,
        )
        assertEquals(-84f, placement.offsetXPx, 0.001f)
        assertEquals(-384f, placement.offsetYPx, 0.001f)
    }
}

/*
 * Logic Verified: zero and in-bounds offsets (including fractional accumulation) apply to
 * the base layout with the placement position preserved; offsets past any safe edge clamp
 * and return the renormalized offset with drag slack dropped; a stored offset reapplies to
 * a moved base (anchor update); legacy geometry without a screen size is completed from the
 * profile before clamping; an invalid anchor density falls back to the profile density;
 * system-bar insets bound the clamp; an out-of-bounds base and an oversized card are
 * clamped to the top-left safe bound with renormalized offsets. Persistence/reset wiring
 * in CardWindow itself is covered by CardWindowAnchorTest (reflection-seeded drag offset
 * driven through onAnchor/showCard/dismiss); the Compose drag gesture is not drivable
 * without a composition, so its gesture recognition is only traced statically.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none (pure functions over value objects).
 * Review Status: reviewed round 1; findings fixed in the fix round.
 */
