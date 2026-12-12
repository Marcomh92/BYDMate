package com.bydmate.app.split

import io.mockk.coVerify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Settings switch-button toggle leg of [SplitOverlayController.syncSwitchButtons]:
 * the preference off hides the per-pane buttons over a live session, on shows them,
 * and closing a pane-scoped picker after the toggle was turned off must not resurrect
 * them — the buttons' bounds are established first, so a close path that re-showed
 * unconditionally would recreate the windows and fail here.
 *
 * The non-preference legs (foreground, native panes, Dormant, SessionEnded, picker open)
 * are pinned in `SplitOverlayControllerSwitcherTest`; this class only adds the angles
 * that turn on the toggle leg — plus the native leg, which needs no toggle variation
 * but belongs to the same gate.
 *
 * Fixture and reflection seams live in `SplitOverlayFixtures.kt`, shared with the
 * switcher and pane-scoped-picker classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitOverlayControllerSwitchButtonsGateTest {

    private val fixture = SplitOverlayFixture()

    // ── Preference leg ──────────────────────────────────────────────────────

    @Test fun `with the preference on a live freeform session shows both switch buttons`() {
        val controller = fixture.startActive()

        assertNotNull("the pill itself is unaffected by the toggle", controller.pillView)
        assertEquals(2, controller.pillView!!.splitSwitchWindowCount())
    }

    @Test fun `with the preference off the buttons stay hidden on a live session`() {
        fixture.switchButtonsEnabled = false
        val controller = fixture.startActive()

        assertNotNull("only the buttons go away, not the pill", controller.pillView)
        assertEquals(0, controller.pillView!!.splitSwitchWindowCount())
    }

    @Test fun `a native session attaches no pill and therefore no buttons even with the preference on`() {
        val controller = fixture.startActive(nativePanes = true)

        assertNull("the firmware draws its own panes", controller.pillView)
    }

    // ── Foreground restore reads the toggle live ────────────────────────────

    @Test fun `our app leaving the foreground does not restore buttons the toggle turned off`() {
        val controller = fixture.startActive()
        controller.setOwnAppForegrounded(true)
        assertNull("precondition: no overlay window may float over our own UI", controller.pillView)

        // The Settings toggle is flipped while our UI is in front; the restore path
        // must read it live instead of re-attaching what it remembered.
        fixture.switchButtonsEnabled = false
        controller.setOwnAppForegrounded(false)

        val restored = controller.pillView
        assertNotNull("a live session still gets its pill back", restored)
        assertEquals("the toggle, not the foreground edge, decides the buttons", 0, restored!!.splitSwitchWindowCount())
    }

    // ── Close-path regression: off must stay off ────────────────────────────
    //
    // The buttons are established first (2 windows, bounds remembered) and the toggle
    // is flipped only afterwards, while the picker holds them hidden. A close path that
    // re-showed unconditionally would recreate the windows from the remembered bounds —
    // `assertEquals(0, …)` catches exactly that. Starting with the toggle off would
    // leave the bounds map empty and prove nothing.

    @Test fun `cancelling a pane-scoped picker does not resurrect buttons the toggle turned off`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())
        val view = controller.pillView!!
        assertEquals("precondition: the buttons are live and their bounds are remembered", 2, view.splitSwitchWindowCount())

        controller.handleSwitchTap(Pane.NARROW)
        assertEquals("the picker owns the pane while open", 0, view.splitSwitchWindowCount())

        // The only Settings path flips the toggle while our UI is up: the close path
        // under test must read it live.
        fixture.switchButtonsEnabled = false
        controller.handlePickerCancelled()

        assertNull(controller.logic.pickerMode)
        assertEquals("the close path re-runs the full predicate, so off stays off", 0, view.splitSwitchWindowCount())
    }

    @Test fun `dismissing a pane-scoped picker with back does not resurrect buttons the toggle turned off`() {
        val controller = fixture.startActive()
        controller.injectSplitApps(switcherCatalogApps())
        val view = controller.pillView!!
        assertEquals("precondition: the buttons are live and their bounds are remembered", 2, view.splitSwitchWindowCount())

        controller.handleSwitchTap(Pane.NARROW)
        fixture.switchButtonsEnabled = false
        controller.handlePickerBack()

        assertNull("a voluntary picker dismisses on back", controller.logic.pickerMode)
        assertEquals("the close path re-runs the full predicate, so off stays off", 0, view.splitSwitchWindowCount())
        coVerify(exactly = 0) { fixture.sessionManager.changeApp(any(), any()) }
    }
}
