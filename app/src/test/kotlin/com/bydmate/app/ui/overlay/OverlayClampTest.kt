package com.bydmate.app.ui.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * Pure clamp contract of the floating assistant overlay (U4-A): the pill+dialog block and any
 * card rectangle stay inside the 16dp safe margins/insets for arbitrary positions, sizes,
 * densities and degenerate geometries. These are the exact functions ListeningOverlay's
 * restore / first-layout / dialog-growth / display-change / drag paths call with the measured
 * window sizes, so the re-clamp triggers themselves (private lambdas inside `realAttach`, which
 * need real ComposeViews/WindowManager and stay on-device scope) reduce to the calls pinned here.
 *
 * Accepted limitation (U4-A criterion 3): the `realAttach` wiring itself -- settings-only
 * restore, first-layout centering, drag persist on drag end, the layout-change and
 * display-change re-clamp triggers, fresh display-metrics reads and the equality guard in
 * `reclampFromViews` -- is private and only reachable by replacing the whole attach through
 * the `attachWindow` seam, so no JVM test here exercises it. A regression there (direct
 * SharedPreferences access creeping back, a dropped attach-time clamp, a dropped or
 * per-frame drag-end persist) would not be caught by this suite and must be caught by the
 * on-device check; pinning it here would need new production injection seams, out of scope.
 */
class OverlayClampTest {

    private fun defaultGeometry(
        screenWidthPx: Int = 400,
        screenHeightPx: Int = 800,
        density: Float = 1f,
        insetTopPx: Int = 0,
        insetBottomPx: Int = 0,
    ): OverlayGeometry = OverlayGeometry(
        x = 0,
        pillBottomY = 0,
        dialogBottomY = 0,
        screenHeightPx = screenHeightPx,
        screenWidthPx = screenWidthPx,
        density = density,
        insetTopPx = insetTopPx,
        insetBottomPx = insetBottomPx,
    )

    // One coordinate/size per overlay window edge, mirrors OverlayClamp.clampPillPosition.
    @Suppress("LongParameterList")
    private fun clampPill(
        x: Int,
        y: Int,
        pillWidthPx: Int = 100,
        pillHeightPx: Int = 40,
        dialogWidthPx: Int = 200,
        dialogHeightPx: Int = 100,
        geo: OverlayGeometry = defaultGeometry(),
    ): OverlayPosition = OverlayClamp.clampPillPosition(
        x = x,
        y = y,
        pillWidthPx = pillWidthPx,
        pillHeightPx = pillHeightPx,
        dialogWidthPx = dialogWidthPx,
        dialogHeightPx = dialogHeightPx,
        geometry = geo,
    )

    private data class Block(
        val pillWidthPx: Int,
        val pillHeightPx: Int,
        val dialogWidthPx: Int,
        val dialogHeightPx: Int,
    )

    private data class GeoCase(
        val overlayGeometry: OverlayGeometry,
        val marginPx: Int,
    )

    // --- Shared constants ---

    @Test
    fun `clamp constants are the shared contract values`() {
        assertEquals(16, OverlayClamp.MARGIN_DP)
        assertEquals(8, OverlayClamp.GAP_DP)
        assertEquals(48, OverlayClamp.PILL_DIALOG_OFFSET_DP)
    }

    // --- clampPillPosition: happy path and screen edges ---

    @Test
    fun `pill position inside the safe area is unchanged`() {
        assertEquals(OverlayPosition(100, 100), clampPill(x = 100, y = 100))
    }

    @Test
    fun `pill position exactly on the safe bounds is unchanged`() {
        // Density 1: margin 16, right edge 384, bottom 784. Block is 200 wide (dialog) and
        // 148 tall (48 offset + 100 dialog), so the max corner is (184, 636).
        assertEquals(OverlayPosition(184, 636), clampPill(x = 184, y = 636))
        assertEquals(OverlayPosition(16, 16), clampPill(x = 16, y = 16))
    }

    @Test
    fun `pill overflowing the left and top edges clamps to the margin`() {
        assertEquals(OverlayPosition(16, 16), clampPill(x = -50, y = -10))
    }

    @Test
    fun `pill overflowing the right edge clamps by the wider dialog width`() {
        // Dialog (300) is wider than the pill (100): the block extent is the dialog's.
        val result = clampPill(x = 350, y = 100, dialogWidthPx = 300)

        assertEquals(OverlayPosition(84, 100), result)
        assertTrue(result.x + 300 <= 400 - OverlayClamp.MARGIN_DP)
    }

    @Test
    fun `pill overflowing the right edge clamps by the wider pill width`() {
        // Pill (300) is wider than the dialog (100): the block extent is the pill's.
        val result = clampPill(x = 350, y = 100, pillWidthPx = 300, dialogWidthPx = 100)

        assertEquals(OverlayPosition(84, 100), result)
    }

    @Test
    fun `pill dragged toward the bottom clamps by the grown dialog block`() {
        // The dialog-growth re-clamp: the dialog measured 100px tall after the answer rows
        // appeared, so the block is 48 + 100 tall and the pill must move up from y=700.
        val result = clampPill(x = 100, y = 700)

        assertEquals(OverlayPosition(100, 636), result)
        assertTrue(result.y + OverlayClamp.PILL_DIALOG_OFFSET_DP + 100 <= 800 - OverlayClamp.MARGIN_DP)
    }

    @Test
    fun `pill overflowing the bottom clamps by the pill height when the dialog is empty`() {
        // Empty dialog still reserves the 48dp offset, but a 200px pill is taller than that,
        // so the block height is the pill's 200 and the max y is 784 - 200.
        val result = clampPill(x = 100, y = 700, pillHeightPx = 200, dialogHeightPx = 0)

        assertEquals(OverlayPosition(100, 584), result)
    }

    @Test
    fun `pill block larger than the safe area keeps the top-left bound visible`() {
        // Block wider and taller than the whole safe area: top/left wins over right/bottom.
        val result = clampPill(
            x = 200,
            y = 200,
            pillWidthPx = 500,
            pillHeightPx = 40,
            dialogWidthPx = 500,
            dialogHeightPx = 1000,
        )

        assertEquals(OverlayPosition(16, 16), result)
    }

    @Test
    fun `negative pill and dialog sizes are treated as zero`() {
        // Start past both max bounds so the clamp actually engages: widths coerce to 0
        // (max x = right edge 384), heights to 0, but the 48px dialog offset still counts
        // toward the block height, so max y = 784 - 48 = 736. An uncoerced negative size
        // would instead allow (394, 746), so these bounds pin the zero coercion.
        val result = clampPill(
            x = 500,
            y = 1000,
            pillWidthPx = -10,
            pillHeightPx = -10,
            dialogWidthPx = -10,
            dialogHeightPx = -10,
        )

        assertEquals(OverlayPosition(384, 736), result)
    }

    // --- clampPillPosition: density, insets, small screens, degenerate geometry ---

    @Test
    fun `pill clamp scales margins and dialog offset with density`() {
        // Density 2: margin 32, dialog offset 96, block height 96 + 100 = 196.
        val result = clampPill(x = 10, y = 700, geo = defaultGeometry(density = 2f))

        assertEquals(OverlayPosition(32, 572), result)
    }

    @Test
    fun `pill clamp rounds fractional density margins`() {
        // 16dp at density 1.3 is 20.8px, rounded to 21px.
        val result = clampPill(x = 0, y = 100, geo = defaultGeometry(density = 1.3f))

        assertEquals(21, result.x)
    }

    @Test
    fun `pill clamp rounds fractional density dialog offset`() {
        // Density 1.45: margin 16dp = 23.2px rounds/truncates to 23 either way, but the
        // 48dp dialog offset is 69.6px, which rounds to 70 (truncation would give 69).
        // Block height is 70 + 100 = 170, bottom bound is 800 - 23 = 777, so max y is 607.
        val result = clampPill(x = 100, y = 700, geo = defaultGeometry(density = 1.45f))

        assertEquals(OverlayPosition(100, 607), result)
    }

    @Test
    fun `invalid densities fall back to density one`() {
        for (density in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val result = clampPill(x = -50, y = -50, geo = defaultGeometry(density = density))

            assertEquals("density $density must use the 1dp-per-px fallback", OverlayPosition(16, 16), result)
        }
    }

    @Test
    fun `top inset pushes the pill below the system bar`() {
        // Top bound is margin + insetTop = 16 + 24; bottom bound loses the bottom inset too:
        // block bottom max y = 800 - 48 - 16 - 148 = 588.
        val geo = defaultGeometry(insetTopPx = 24, insetBottomPx = 48)

        assertEquals(OverlayPosition(100, 40), clampPill(x = 100, y = 0, geo = geo))
        assertEquals(OverlayPosition(100, 588), clampPill(x = 100, y = 700, geo = geo))
    }

    @Test
    fun `negative insets are treated as zero`() {
        val geo = defaultGeometry(insetTopPx = -100, insetBottomPx = -100)

        // Top-edge start pins insetTopPx.coerceAtLeast(0); the bottom-edge starts pin
        // insetBottomPx.coerceAtLeast(0) (without it the bottom bound would be 884 and
        // y=700 would pass through unclamped).
        assertEquals(OverlayPosition(16, 16), clampPill(x = -50, y = -50, geo = geo))
        assertEquals(OverlayPosition(100, 636), clampPill(x = 100, y = 700, geo = geo))
        assertEquals(OverlayPosition(100, 684), clampCard(x = 100, y = 700, geo = geo))
    }

    @Test
    fun `small screen keeps the pill visible at the top-left bound`() {
        // 48x64 screen at density 1: safe right edge 32, so a 10px block clamps to x=22,
        // while the 48px block height does not fit the safe height and the top bound wins.
        val geo = defaultGeometry(screenWidthPx = 48, screenHeightPx = 64)
        val result = clampPill(
            x = 100,
            y = 100,
            pillWidthPx = 10,
            pillHeightPx = 10,
            dialogWidthPx = 10,
            dialogHeightPx = 0,
            geo = geo,
        )

        assertEquals(OverlayPosition(22, 16), result)
    }

    @Test
    fun `pill clamp returns the input unchanged when the display is unknown`() {
        // Pre-layout geometry (no usable screen size) must never teleport the overlay.
        assertEquals(
            OverlayPosition(-999, 12345),
            clampPill(x = -999, y = 12345, geo = defaultGeometry(screenWidthPx = 0)),
        )
        assertEquals(
            OverlayPosition(-999, 12345),
            clampPill(x = -999, y = 12345, geo = defaultGeometry(screenHeightPx = 0)),
        )
        assertEquals(
            OverlayPosition(-999, 12345),
            clampPill(x = -999, y = 12345, geo = defaultGeometry(screenWidthPx = -400, screenHeightPx = -800)),
        )
    }

    @Test
    fun `pill clamp is idempotent so reclamp passes settle instead of looping`() {
        // reclampFromViews applies a moved position and re-enters on the relayout; the second
        // pass must observe the same position (publish-only branch), which requires the pure
        // clamp to be a fixpoint on its own output.
        val once = clampPill(x = 350, y = 700)
        val twice = clampPill(x = once.x, y = once.y)

        assertEquals(OverlayPosition(184, 636), once)
        assertEquals(once, twice)
    }

    @Test
    fun `pill block stays inside the safe area across densities screens and insets`() {
        val blocks = listOf(
            Block(pillWidthPx = 0, pillHeightPx = 0, dialogWidthPx = 0, dialogHeightPx = 0),
            Block(pillWidthPx = 80, pillHeightPx = 40, dialogWidthPx = 120, dialogHeightPx = 200),
            Block(pillWidthPx = 200, pillHeightPx = 120, dialogWidthPx = 60, dialogHeightPx = 40),
        )
        val starts = listOf(-100 to -100, 0 to 0, 100 to 100, 10_000 to 10_000)

        for (case in geoCases()) {
            for (block in blocks) {
                assertBlockContained(case, block, starts)
            }
        }
    }

    private fun geoCases(): List<GeoCase> {
        val cases = mutableListOf<GeoCase>()
        for (density in listOf(1f, 2f, 2.625f)) {
            val marginPx = (OverlayClamp.MARGIN_DP * density).roundToInt()
            for ((width, height) in listOf(360 to 640, 800 to 1280, 1920 to 1080)) {
                for ((insetTop, insetBottom) in listOf(0 to 0, 24 to 48)) {
                    val geo = defaultGeometry(
                        screenWidthPx = width,
                        screenHeightPx = height,
                        density = density,
                        insetTopPx = insetTop,
                        insetBottomPx = insetBottom,
                    )
                    cases += GeoCase(overlayGeometry = geo, marginPx = marginPx)
                }
            }
        }
        return cases
    }

    private fun assertBlockContained(case: GeoCase, block: Block, starts: List<Pair<Int, Int>>) {
        val geo = case.overlayGeometry
        val marginPx = case.marginPx
        val topPx = marginPx + geo.insetTopPx.coerceAtLeast(0)
        val rightPx = geo.screenWidthPx - marginPx
        val bottomPx = geo.screenHeightPx - geo.insetBottomPx.coerceAtLeast(0) - marginPx
        val offsetPx = (OverlayClamp.PILL_DIALOG_OFFSET_DP * geo.density).roundToInt()
        val blockWidthPx = maxOf(block.pillWidthPx, block.dialogWidthPx)
        val blockHeightPx = maxOf(block.pillHeightPx, offsetPx + block.dialogHeightPx)
        // Only assert containment where the block fits the safe area at all.
        if (blockWidthPx > rightPx - marginPx || blockHeightPx > bottomPx - topPx) return
        for ((startX, startY) in starts) {
            val result = clampPill(
                x = startX,
                y = startY,
                pillWidthPx = block.pillWidthPx,
                pillHeightPx = block.pillHeightPx,
                dialogWidthPx = block.dialogWidthPx,
                dialogHeightPx = block.dialogHeightPx,
                geo = geo,
            )
            assertTrue(
                "x=${result.x} blockW=$blockWidthPx outside [$marginPx,$rightPx] geo=$geo",
                result.x >= marginPx && result.x + blockWidthPx <= rightPx,
            )
            assertTrue(
                "y=${result.y} blockH=$blockHeightPx outside [$topPx,$bottomPx] geo=$geo",
                result.y >= topPx && result.y + blockHeightPx <= bottomPx,
            )
        }
    }

    // --- clampCardPosition ---

    private fun clampCard(
        x: Int,
        y: Int,
        widthPx: Int = 100,
        heightPx: Int = 100,
        geo: OverlayGeometry = defaultGeometry(),
    ): OverlayPosition = OverlayClamp.clampCardPosition(
        x = x,
        y = y,
        widthPx = widthPx,
        heightPx = heightPx,
        geometry = geo,
    )

    @Test
    fun `card position inside the safe area is unchanged`() {
        assertEquals(OverlayPosition(100, 100), clampCard(x = 100, y = 100))
    }

    @Test
    fun `card position exactly on the safe bounds is unchanged`() {
        // 100x100 card on a 400x800 density-1 geometry: max corner (284, 684).
        assertEquals(OverlayPosition(284, 684), clampCard(x = 284, y = 684))
        assertEquals(OverlayPosition(16, 16), clampCard(x = 16, y = 16))
    }

    @Test
    fun `card overflowing the left and top edges clamps to the margin`() {
        assertEquals(OverlayPosition(16, 16), clampCard(x = -50, y = -10))
    }

    @Test
    fun `card overflowing the right and bottom edges clamps by its own size`() {
        val result = clampCard(x = 350, y = 700)

        assertEquals(OverlayPosition(284, 684), result)
        assertTrue(result.x + 100 <= 400 - OverlayClamp.MARGIN_DP)
        assertTrue(result.y + 100 <= 800 - OverlayClamp.MARGIN_DP)
    }

    @Test
    fun `card larger than the safe area keeps the top-left bound`() {
        assertEquals(
            OverlayPosition(16, 16),
            clampCard(x = 200, y = 200, widthPx = 500, heightPx = 1000),
        )
    }

    @Test
    fun `negative card sizes are treated as zero`() {
        // Start past both max bounds so the clamp actually engages: sizes coerce to 0, so
        // max x is the right edge (384) and max y the bottom edge (784). An uncoerced
        // negative size would instead allow (389, 789), pinning the zero coercion.
        assertEquals(
            OverlayPosition(384, 784),
            clampCard(x = 500, y = 1000, widthPx = -5, heightPx = -5),
        )
    }

    @Test
    fun `card clamp respects insets and density together`() {
        // Density 2: margin 32. Top bound 32 + 20 = 52; right edge 800 - 32 = 768;
        // bottom bound 1600 - 40 - 32 = 1528.
        val geo = defaultGeometry(
            screenWidthPx = 800,
            screenHeightPx = 1600,
            density = 2f,
            insetTopPx = 20,
            insetBottomPx = 40,
        )

        assertEquals(OverlayPosition(32, 52), clampCard(x = 0, y = 0, geo = geo))
        assertEquals(OverlayPosition(668, 1428), clampCard(x = 10_000, y = 10_000, geo = geo))
    }

    @Test
    fun `card clamp falls back to density one for an invalid density`() {
        val geo = defaultGeometry(density = Float.NaN)

        assertEquals(OverlayPosition(16, 16), clampCard(x = -50, y = -50, geo = geo))
    }

    @Test
    fun `card clamp returns the input unchanged when the display is unknown`() {
        assertEquals(
            OverlayPosition(-999, 12345),
            clampCard(x = -999, y = 12345, geo = defaultGeometry(screenWidthPx = 0)),
        )
        assertEquals(
            OverlayPosition(-999, 12345),
            clampCard(x = -999, y = 12345, geo = defaultGeometry(screenHeightPx = 0)),
        )
    }

    @Test
    fun `card clamp is idempotent so drag ticks settle instead of drifting`() {
        val once = clampCard(x = 350, y = 700)
        val twice = clampCard(x = once.x, y = once.y)

        assertEquals(OverlayPosition(284, 684), once)
        assertEquals(once, twice)
    }
}

/*
 * Logic Verified: OverlayClamp constants; clampPillPosition inside/exact-boundary/left/top/
 * right/bottom clamping driven by pill-vs-dialog extents (incl. the dialog-growth and
 * empty-dialog cases), oversized blocks keeping the top-left bound, negative sizes, density
 * scaling/rounding (margin and dialog offset)/fallback, top/bottom insets incl. negative
 * coercions from both edges, small screens, unknown-display passthrough and idempotence
 * (the loop-safety property reclampFromViews relies on); a containment sweep across
 * densities/screens/insets/sizes/starts; the same edge, inset+density, degenerate and
 * idempotence coverage for clampCardPosition.
 * Bugs Documented: none (no production defect found). The reclamp triggers and drag/restore
 * wiring inside realAttach need real windows and are pinned only through the pure calls
 * they make (accepted limitation, see class KDoc); on-device verification remains.
 * Fakes Updated: none (pure functions, no doubles needed).
 * Review Status: not yet reviewed.
 */
