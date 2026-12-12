package com.bydmate.app.split

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Switcher-specific [SplitMenuLogic] angles: the `paneScoped` flag that routes the picker
 * overlay to one pane.
 *
 * The shared picker mechanics (menu hiding, back-to-restore, dismiss) are pinned in
 * `SplitMenuLogicTest`; this class only adds the switcher paths that file does not cover.
 *
 * Gap: the Cancel availability rule (`showCancel = closedPkg == null`, consumed by
 * `SplitPillView.PickerContent`) is a composable predicate with no unit-observable seam —
 * asserting it here would copy the predicate into the test, which passes under any
 * production change. A Compose-node assertion needs `compose-ui-test`, which is not a
 * declared test dependency, so the rule stays covered by review, not by tests.
 */
class SplitMenuSwitcherLogicTest {

    // ── paneScoped ──────────────────────────────────────────────────────────

    @Test fun `openPickerForPane defaults to the full-screen voluntary picker`() {
        val logic = SplitMenuLogic()

        logic.openPickerForPane(Pane.NARROW)

        val mode = logic.pickerMode as? PickerMode.ChangePane
        assertEquals(Pane.NARROW, mode?.pane)
        assertNull(mode?.closedPkg)
        assertFalse("legacy pickers stay full-screen", mode?.paneScoped == true)
    }

    @Test fun `openPickerForPane with paneScoped marks the switch-button picker`() {
        val logic = SplitMenuLogic()

        logic.openPickerForPane(Pane.WIDE, paneScoped = true)

        assertEquals(PickerMode.ChangePane(Pane.WIDE, closedPkg = null, paneScoped = true), logic.pickerMode)
    }

    @Test fun `a pane-closed recovery picker defaults to full-screen`() {
        val logic = SplitMenuLogic()

        logic.openPickerForPane(Pane.NARROW, closedPkg = "pkg.closed")

        val mode = logic.pickerMode as? PickerMode.ChangePane
        assertEquals("pkg.closed", mode?.closedPkg)
        assertFalse("the pane-closed recovery picker stays full-screen on purpose", mode?.paneScoped == true)
    }
}
