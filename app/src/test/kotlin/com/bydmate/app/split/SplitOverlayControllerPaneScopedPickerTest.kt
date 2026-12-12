package com.bydmate.app.split

import io.mockk.coVerify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pane-scoped picker geometry and dismiss semantics: a pill-menu pick draws the overlay
 * over the target pane only, and with no closed package both Cancel and back dismiss
 * without restoring anything.
 *
 * The `showCancel = closedPkg == null` widget rule itself is a composable predicate with
 * no unit-observable seam (see `SplitMenuSwitcherLogicTest`): what is pinned here is the
 * controller half — the mode that reaches the view carries `closedPkg == null`, so the
 * Cancel affordance the view derives from it is shown and both dismiss paths restore
 * nothing.
 *
 * Fixture and reflection seams live in `SplitOverlayFixtures.kt`, shared with the
 * switcher and gate classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitOverlayControllerPaneScopedPickerTest {

    private val fixture = SplitOverlayFixture()

    // ── Pill-menu pick geometry ─────────────────────────────────────────────

    @Test fun `a PICK_LEFT menu tap opens the picker over the wide pane bounds`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())

        // The real pill-menu path: the view callback the controller wires to handleMenuAction.
        controller.pillView!!.onMenuAction(MenuAction.PICK_LEFT)

        assertEquals(
            PickerMode.ChangePane(Pane.WIDE, closedPkg = null, paneScoped = true),
            controller.logic.pickerMode,
        )
        assertEquals(
            "the overlay covers only the target pane, so the other pane stays visible",
            boundsFor(SplitSide.RIGHT).first,
            controller.pillView!!.readSplitField("pickerBounds"),
        )
    }

    @Test fun `a PICK_RIGHT menu tap opens the picker over the narrow pane bounds`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())

        controller.pillView!!.onMenuAction(MenuAction.PICK_RIGHT)

        assertEquals(
            PickerMode.ChangePane(Pane.NARROW, closedPkg = null, paneScoped = true),
            controller.logic.pickerMode,
        )
        assertEquals(
            "the overlay covers only the target pane, so the other pane stays visible",
            boundsFor(SplitSide.RIGHT).second,
            controller.pillView!!.readSplitField("pickerBounds"),
        )
    }

    // ── Voluntary dismiss semantics (closedPkg == null) ─────────────────────

    @Test fun `cancel dismisses the voluntary pane-scoped picker and brings the buttons back`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())
        controller.handleSwitchTap(Pane.NARROW)

        controller.handlePickerCancelled()

        assertNull(controller.logic.pickerMode)
        assertEquals(2, controller.pillView!!.splitSwitchWindowCount())
    }

    @Test fun `back in the voluntary pane-scoped picker dismisses without restoring`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())
        controller.handleSwitchTap(Pane.NARROW)
        assertNull(
            "no closed package: there is nothing to restore",
            (controller.logic.pickerMode as PickerMode.ChangePane).closedPkg,
        )

        controller.handlePickerBack()

        assertNull(controller.logic.pickerMode)
        coVerify(exactly = 0) { fixture.sessionManager.changeApp(any(), any()) }
    }
}
