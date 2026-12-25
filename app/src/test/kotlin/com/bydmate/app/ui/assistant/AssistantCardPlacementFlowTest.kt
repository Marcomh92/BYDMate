package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.ui.overlay.OverlayClamp
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayPosition
import com.bydmate.app.ui.overlay.OverlayRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * Cross-unit flow of item 4 (U4-C settings -> U4-B placement -> U4-A clamp): the value stored
 * under `assistant_card_position` is re-read through a fresh [AssistantSettings] over the same
 * prefs (the exact seam `SettingsViewModel` writes/loads at SettingsViewModel.kt:861 and
 * :1910-1912, and `CardWindow.cardLayoutFor` reads on every layout), feeds
 * [CardPlacementRequest.preferred], and the resulting layout is then dragged through
 * [placeCardLayout] -- the call the `cardDrag` gesture makes at CardWindow.kt:392-398.
 *
 * Each unit is already pinned alone (AssistantSettingsTest, SettingsViewModelConnectionsTest,
 * CardGeometryPlacementTest, CardPlaceLayoutTest, OverlayClampTest, CardWindowAnchorTest);
 * the distinct angles here are the compositions none of them joins: reload -> preferred side,
 * corrupt wire -> BELOW == legacy overload, infeasible preference -> fallback that is neither
 * persisted back nor moved by the clamp, and drag/pill-clamp leaving every stored key intact.
 *
 * Accepted seams: the Compose drag gesture itself needs a live composition and is traced
 * statically; its math is the [placeCardLayout] call exercised here. The ViewModel factory in
 * SettingsViewModelConnectionsTest is private to that class (34-arg constructor), so the
 * ViewModel side stays pinned there and this file chains the shared [AssistantSettings] seam
 * both the ViewModel and the card window actually use.
 */
class AssistantCardPlacementFlowTest {

    private fun profile(widthPx: Int, heightPx: Int) = CardDisplayProfile(widthPx, heightPx, 1f)

    private fun measuredGeometry(
        screenWidthPx: Int,
        screenHeightPx: Int,
        pill: OverlayRect,
        dialog: OverlayRect = OverlayRect(0, 0, 0, 0),
    ) = OverlayGeometry(
        x = pill.x,
        pillBottomY = pill.bottom,
        dialogBottomY = if (dialog.width > 0 && dialog.height > 0) dialog.bottom else pill.bottom,
        screenHeightPx = screenHeightPx,
        screenWidthPx = screenWidthPx,
        density = 1f,
        pillRect = pill,
        dialogRect = dialog,
    )

    /** Placement exactly as `CardWindow.cardLayoutFor` computes it: preferred read from settings. */
    private fun layoutFor(
        settings: AssistantSettings,
        geometry: OverlayGeometry,
        displayProfile: CardDisplayProfile,
        contentHeightPx: Int? = null,
    ): CardWindowLayout = computeAssistantCardLayout(
        CardPlacementRequest(
            geometry = geometry,
            profile = displayProfile,
            kind = VisibleCardKind.ENTITY,
            preferred = settings.cardPosition(),
            contentHeightPx = contentHeightPx,
        ),
    ) ?: error("no feasible card placement for geometry=$geometry")

    private fun assertWithinSafeArea(layout: CardWindowLayout, geometry: OverlayGeometry) {
        val marginPx = (OverlayClamp.MARGIN_DP * geometry.density).roundToInt()
        val topPx = marginPx + geometry.insetTopPx.coerceAtLeast(0)
        val rightPx = geometry.screenWidthPx - marginPx
        val bottomPx = geometry.screenHeightPx - geometry.insetBottomPx.coerceAtLeast(0) - marginPx
        assertTrue("x=${layout.xPx} left of safe area in $layout for $geometry", layout.xPx >= marginPx)
        assertTrue("y=${layout.yPx} above safe area in $layout for $geometry", layout.yPx >= topPx)
        assertTrue(
            "right edge outside safe area in $layout for $geometry",
            layout.xPx + layout.widthPx <= rightPx,
        )
        assertTrue(
            "bottom edge outside safe area in $layout for $geometry",
            layout.yPx + layout.heightPx <= bottomPx,
        )
    }

    private fun assertNoOverlap(layout: CardWindowLayout, geometry: OverlayGeometry) {
        for (rect in listOf(geometry.pillRect, geometry.dialogRect)) {
            if (rect.width <= 0 || rect.height <= 0) continue
            val overlaps = layout.xPx < rect.right && layout.xPx + layout.widthPx > rect.x &&
                layout.yPx < rect.bottom && layout.yPx + layout.maxHeightPx > rect.y
            assertFalse("layout $layout overlaps anchor rect $rect", overlaps)
        }
    }

    /** Screen 2000x1200, pill+dialog union (700,500)-(1000,658); every side fits a 640px card. */
    private val wideGeometry = measuredGeometry(
        screenWidthPx = 2000,
        screenHeightPx = 1200,
        pill = OverlayRect(700, 500, 200, 50),
        dialog = OverlayRect(700, 558, 300, 100),
    )

    @Test
    fun `every stored position reloads from settings and places the card on that side`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        val expected = mapOf(
            AssistantCardPosition.BELOW to CardWindowLayout(700, 666, 640, 518, AssistantCardPosition.BELOW),
            AssistantCardPosition.ABOVE to CardWindowLayout(700, 16, 640, 476, AssistantCardPosition.ABOVE),
            AssistantCardPosition.LEFT to CardWindowLayout(52, 104, 640, 1080, AssistantCardPosition.LEFT),
            AssistantCardPosition.RIGHT to CardWindowLayout(1008, 104, 640, 1080, AssistantCardPosition.RIGHT),
        )

        for ((position, want) in expected) {
            settings.setCardPosition(position)

            // A fresh instance over the same prefs is the reload CardWindow performs per layout.
            val reloaded = AssistantSettings(prefs)
            assertEquals(position.wire, prefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
            assertEquals(position, reloaded.cardPosition())

            val layout = layoutFor(reloaded, wideGeometry, profile(2000, 1200))
            assertEquals("preferred $position", want, layout)
            assertWithinSafeArea(layout, wideGeometry)
            assertNoOverlap(layout, wideGeometry)
        }
    }

    @Test
    fun `missing unknown and non-string wires place below exactly like the legacy overload`() {
        val legacy = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1280)
        val legacyLayout = computeAssistantCardLayout(legacy, profile(1000, 1280), VisibleCardKind.ENTITY)
        assertEquals(CardWindowLayout(16, 328, 480, 936, AssistantCardPosition.BELOW), legacyLayout)

        val cases = listOf(
            "absent" to FakeSharedPreferences(),
            "unknown" to FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, "diagonal"),
            "blank" to FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, "   "),
            "non-string" to FakeSharedPreferences().seed(AssistantSettings.KEY_CARD_POSITION, 3),
        )
        for ((label, prefs) in cases) {
            val settings = AssistantSettings(prefs)
            assertEquals("$label wire must read as BELOW", AssistantCardPosition.BELOW, settings.cardPosition())
            assertEquals(
                "$label wire must place exactly like the legacy BELOW overload",
                legacyLayout,
                layoutFor(settings, legacy, profile(1000, 1280)),
            )
        }
    }

    @Test
    fun `infeasible preferred left falls back to the roomiest side without persisting the fallback`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        settings.setCardPosition(AssistantCardPosition.LEFT)
        // Anchor at (100,600) on 1000x1000: left is off-screen; a right card can use 900 px,
        // more than the 576 px above and the 326 px below.
        val geometry = measuredGeometry(1000, 1000, OverlayRect(100, 600, 200, 50))
        val displayProfile = profile(1000, 1000)

        val layout = layoutFor(settings, geometry, displayProfile)

        assertEquals(CardWindowLayout(308, 84, 480, 900, AssistantCardPosition.RIGHT), layout)
        assertWithinSafeArea(layout, geometry)
        assertNoOverlap(layout, geometry)
        // The clamp must not move a zero-offset placement: placement and clamp share margins/gap.
        val clamped = placeCardLayout(layout, geometry, displayProfile, 0f, 0f)
        assertEquals(layout, clamped.layout)
        assertEquals(0f, clamped.offsetXPx, 0.001f)
        assertEquals(0f, clamped.offsetYPx, 0.001f)
        // Falling back is a placement decision only: the stored preference stays LEFT.
        assertEquals("left", prefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
        assertEquals(AssistantCardPosition.LEFT, AssistantSettings(prefs).cardPosition())
    }

    @Test
    fun `card drag clamps in memory and leaves card and pill preferences untouched`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        settings.setCardPosition(AssistantCardPosition.RIGHT)
        settings.setPillPosition(123, 456)
        val displayProfile = profile(2000, 1200)
        val base = layoutFor(settings, wideGeometry, displayProfile, contentHeightPx = 540)
        assertEquals(CardWindowLayout(1008, 500, 640, 1080, AssistantCardPosition.RIGHT, 540), base)
        val storedBefore = prefs.values

        // Two drag ticks as cardDrag accumulates them: in-bounds, then far past the safe corner
        // (max corner (1984-640, 1184-540) = (1344,644); offsets renormalize to (336,144)).
        val first = placeCardLayout(base, wideGeometry, displayProfile, 40f, 20f)
        assertEquals(CardWindowLayout(1048, 520, 640, 1080, AssistantCardPosition.RIGHT, 540), first.layout)
        val dragged = placeCardLayout(
            base, wideGeometry, displayProfile,
            first.offsetXPx + 1000f, first.offsetYPx + 1000f,
        )
        assertEquals(CardWindowLayout(1344, 644, 640, 1080, AssistantCardPosition.RIGHT, 540), dragged.layout)
        assertEquals(336f, dragged.offsetXPx, 0.001f)
        assertEquals(144f, dragged.offsetYPx, 0.001f)
        assertWithinSafeArea(dragged.layout, wideGeometry)

        // A new card shows at zero offset (showLocked), and no drag step wrote any preference:
        // a reload still sees RIGHT and the pill position, ready for that next card.
        assertEquals(base, placeCardLayout(base, wideGeometry, displayProfile, 0f, 0f).layout)
        assertEquals(storedBefore, prefs.values)
        val reloaded = AssistantSettings(prefs)
        assertEquals(AssistantCardPosition.RIGHT, reloaded.cardPosition())
        assertEquals(123, reloaded.pillX())
        assertEquals(456, reloaded.pillY())
        assertEquals(base, layoutFor(reloaded, wideGeometry, displayProfile, contentHeightPx = 540))
    }

    @Test
    fun `saved pill position clamps separately and is not rewritten by card placement or drag`() {
        val prefs = FakeSharedPreferences()
        val settings = AssistantSettings(prefs)
        settings.setCardPosition(AssistantCardPosition.RIGHT)
        settings.setPillPosition(10_000, -50)
        val displayProfile = profile(2000, 1200)

        // Restoring the saved pill through the clamp: block is 300 wide and 48+100 tall, so
        // the safe corner is (1984-300, 16) = (1684,16). The raw stored value must survive:
        // clamping on restore is read-side, persistence happens only on an actual pill drag.
        val pillX = settings.pillX()
        val pillY = settings.pillY()
        assertEquals(10_000, pillX)
        assertEquals(-50, pillY)
        val clampedPill = OverlayClamp.clampPillPosition(
            x = pillX ?: 0,
            y = pillY ?: 0,
            pillWidthPx = 200,
            pillHeightPx = 50,
            dialogWidthPx = 300,
            dialogHeightPx = 100,
            geometry = wideGeometry,
        )
        assertEquals(OverlayPosition(1684, 16), clampedPill)
        assertEquals(10_000, settings.pillX())
        assertEquals(-50, settings.pillY())

        // Card placement and a clamped drag against the same geometry leave the pill keys alone.
        val base = layoutFor(settings, wideGeometry, displayProfile, contentHeightPx = 540)
        val dragged = placeCardLayout(base, wideGeometry, displayProfile, 1000f, 1000f)
        assertEquals(CardWindowLayout(1344, 644, 640, 1080, AssistantCardPosition.RIGHT, 540), dragged.layout)
        assertEquals(10_000, prefs.getInt(AssistantSettings.KEY_ORB_X_ABS, -1))
        assertEquals(-50, prefs.getInt(AssistantSettings.KEY_ORB_Y, -1))
        assertEquals("right", prefs.getString(AssistantSettings.KEY_CARD_POSITION, null))
    }
}

/*
 * Logic Verified: stored preference -> fresh AssistantSettings reload -> preferred-side exact
 * rects for all four positions inside the safe area and clear of pill/dialog; absent, unknown,
 * blank and non-string wires -> BELOW placement identical to the legacy 3-arg overload;
 * infeasible LEFT (via settings) -> roomiest side (RIGHT) that is clamp-stable at zero offset and
 * never persisted back over the preference; accumulated drag offsets clamp/renormalize through
 * placeCardLayout, reset to the base on a new card, and write neither the card-position nor the
 * pill keys; the saved pill position clamps separately through clampPillPosition while its raw
 * stored value survives card placement and drag.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none (reuses assistant/fakes/FakeSharedPreferences as-is).
 * Review Status: not yet reviewed.
 */
