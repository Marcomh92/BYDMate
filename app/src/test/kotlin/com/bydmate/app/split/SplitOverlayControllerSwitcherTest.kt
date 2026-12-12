package com.bydmate.app.split

import androidx.compose.runtime.State
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Switcher-level [SplitOverlayController] behavior: switch-tap dispatch, the ordered
 * settings selection applied to the picker list, the pick → `changeApp` wiring, and the
 * per-pane switch-button gate matrix at the window level.
 *
 * Each gate leg captures the attached view first and asserts the `switchWindows` map
 * through the transition, so a regression that stops detaching the windows (while still
 * removing the pill) fails here. Foreground/native/Dormant pill removal itself is pinned
 * in `SplitPillForegroundTest` / `SplitPillNativePanesTest`.
 *
 * Fixture and reflection seams live in `SplitOverlayFixtures.kt`, shared with the gate
 * and pane-scoped-picker classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitOverlayControllerSwitcherTest {

    private val fixture = SplitOverlayFixture()

    private fun startActive(
        narrowSide: SplitSide = SplitSide.RIGHT,
        nativePanes: Boolean = false,
        selection: List<String> = emptyList(),
    ): SplitOverlayController = fixture.startActive(narrowSide, nativePanes, selection)

    @Suppress("UNCHECKED_CAST")
    private fun SplitPillView.currentApps(): List<LauncherAppEntry> =
        (readSplitField("appsState") as State<List<LauncherAppEntry>>).value

    // ── handleSwitchTap dispatch ────────────────────────────────────────────

    @Test fun `a switch tap with no session opens nothing`() {
        every { fixture.sessionManager.state } returns MutableStateFlow(SplitSessionState.Idle)
        val controller = fixture.controller()

        controller.handleSwitchTap(Pane.NARROW)

        assertNull(controller.logic.pickerMode)
    }

    @Test fun `a switch tap over native panes is ignored`() {
        val controller = startActive(nativePanes = true)

        controller.handleSwitchTap(Pane.NARROW)

        assertNull("firmware panes have no switcher; the tap is a defensive no-op", controller.logic.pickerMode)
    }

    @Test fun `a switch tap opens the pane-scoped voluntary picker for that pane`() {
        val controller = startActive()
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals(PickerMode.ChangePane(Pane.NARROW, closedPkg = null, paneScoped = true), controller.logic.pickerMode)

        controller.handleSwitchTap(Pane.WIDE)

        assertEquals("the tap carries the pane identity", Pane.WIDE, (controller.logic.pickerMode as PickerMode.ChangePane).pane)
    }

    // ── Ordered selection ───────────────────────────────────────────────────

    @Test fun `the picker shows the settings selection in its configured order`() {
        val controller = startActive(selection = listOf("pkg.b", "pkg.a"))
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals(listOf("pkg.b", "pkg.a"), controller.pillView!!.currentApps().map { it.pkg })
    }

    @Test fun `an empty selection shows every launcher app except the live panes`() {
        val controller = startActive()
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        // Empty selection = all apps, minus the two live panes which cannot be doubled up.
        assertEquals(
            listOf("pkg.a", "pkg.b"),
            controller.pillView!!.currentApps().map { it.pkg },
        )
    }

    @Test fun `a selection of only uninstalled packages falls back to the live-pane-filtered list`() {
        val controller = startActive(selection = listOf("pkg.gone"))
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals(
            "the picker must never be empty",
            listOf("pkg.a", "pkg.b"),
            controller.pillView!!.currentApps().map { it.pkg },
        )
    }

    @Test fun `uninstalled entries are dropped from a mixed selection without fallback`() {
        val controller = startActive(selection = listOf("pkg.b", "pkg.gone"))
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals(listOf("pkg.b"), controller.pillView!!.currentApps().map { it.pkg })
    }

    @Test fun `the voluntary picker excludes live panes before applying the selection`() {
        // Only the narrow pane is selected: exclusion-first yields the filtered list as the
        // fallback ([pkg.a, pkg.b]); applying the selection first would yield an empty
        // picker after exclusion, so this order is load-bearing. See `syncLogicToView`.
        val controller = startActive(selection = listOf("pkg.narrow"))
        controller.injectSplitApps(switcherCatalogApps())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals(listOf("pkg.a", "pkg.b"), controller.pillView!!.currentApps().map { it.pkg })
    }

    // ── Switch-button gate matrix ───────────────────────────────────────────

    private fun legacyActive(): MutableStateFlow<SplitSessionState> = MutableStateFlow(
        SplitSessionState.Active(fixture.pair, narrowTaskId = 11, wideTaskId = 10) as SplitSessionState,
    )

    @Test fun `our app coming to the foreground removes the switch buttons`() {
        val controller = startActive()
        val view = controller.pillView!!
        assertEquals("precondition: both panes own a switch button", 2, view.splitSwitchWindowCount())

        controller.setOwnAppForegrounded(true)

        assertEquals("no overlay window may float over our own UI", 0, view.splitSwitchWindowCount())
    }

    @Test fun `our app leaving the foreground restores the switch buttons`() {
        val controller = startActive()
        val hidden = controller.pillView!!
        controller.setOwnAppForegrounded(true)
        assertEquals("precondition: foreground hides the buttons", 0, hidden.splitSwitchWindowCount())

        controller.setOwnAppForegrounded(false)

        // tearDownPill nulled pillView, so the restore attaches a fresh view.
        val restored = controller.pillView
        assertNotNull("a fresh pill is attached for the still-live session", restored)
        assertNotSame(hidden, restored)
        assertEquals(2, restored!!.splitSwitchWindowCount())
        assertEquals("the torn-down view stays detached", 0, hidden.splitSwitchWindowCount())
    }

    @Test fun `a native session replacing the legacy one removes the switch buttons`() {
        val state = legacyActive()
        val controller = fixture.startOn(state)
        val view = controller.pillView!!
        assertEquals("precondition: both panes own a switch button", 2, view.splitSwitchWindowCount())

        state.value = SplitSessionState.Active(
            fixture.pair, narrowTaskId = 11, wideTaskId = 10, nativePanes = true,
        )
        fixture.idle()

        assertNull("the firmware draws its own panes", controller.pillView)
        assertEquals(0, view.splitSwitchWindowCount())
    }

    @Test fun `a Dormant emission removes the switch buttons`() {
        val state = legacyActive()
        val controller = fixture.startOn(state)
        val view = controller.pillView!!
        assertEquals("precondition: both panes own a switch button", 2, view.splitSwitchWindowCount())

        state.value = SplitSessionState.Dormant(
            fixture.pair, narrowTaskId = 11, wideTaskId = 10,
            narrowFraction = 1f / 3f, reason = EndReason.COVERED,
        )
        fixture.idle()

        assertEquals("the pill belongs to a live split", 0, view.splitSwitchWindowCount())
    }

    @Test fun `a SessionEnded event removes the switch buttons`() {
        val controller = startActive()
        val view = controller.pillView!!
        assertEquals("precondition: both panes own a switch button", 2, view.splitSwitchWindowCount())

        fixture.events.tryEmit(SplitEvent.SessionEnded(EndReason.EXIT))
        fixture.idle()

        assertNull(controller.pillView)
        assertEquals(0, view.splitSwitchWindowCount())
    }

    // ── Pick → changeApp wiring ─────────────────────────────────────────────

    @Test fun `picking an app in the pane-scoped picker calls changeApp for that pane`() {
        coEvery { fixture.sessionManager.changeApp(Pane.NARROW, "pkg.a") } returns SplitStartResult.OK
        val controller = startActive()
        controller.injectSplitApps(switcherCatalogApps())
        controller.handleSwitchTap(Pane.NARROW)

        controller.handleAppPicked("pkg.a")

        coVerify { fixture.sessionManager.changeApp(Pane.NARROW, "pkg.a") }
        assertNull("the picker closes on a successful pick", controller.logic.pickerMode)
    }

    @Test fun `an open picker hides the switch buttons`() {
        val controller = startActive()
        controller.injectSplitApps(switcherCatalogApps())
        val view = controller.pillView!!
        assertEquals("precondition: both panes own a switch button", 2, view.splitSwitchWindowCount())

        controller.handleSwitchTap(Pane.NARROW)

        assertEquals("the picker owns the pane while open", 0, view.splitSwitchWindowCount())
    }

    @Test fun `dismissing the picker brings the switch buttons back`() {
        val controller = startActive()
        controller.injectSplitApps(switcherCatalogApps())
        controller.handleSwitchTap(Pane.NARROW)

        controller.handlePickerCancelled()

        assertNull(controller.logic.pickerMode)
        assertEquals(2, controller.pillView!!.splitSwitchWindowCount())
    }

    @Test fun `the open picker follows the pane across a mirror re-emission`() {
        val state = MutableStateFlow(
            SplitSessionState.Active(fixture.pair, narrowTaskId = 11, wideTaskId = 10) as SplitSessionState,
        )
        val controller = fixture.startOn(state)
        controller.injectSplitApps(switcherCatalogApps())
        controller.handleSwitchTap(Pane.NARROW)
        val before = controller.pillView!!.readSplitField("pickerBounds") as SplitBounds?

        state.value = SplitSessionState.Active(
            fixture.pair.copy(narrowSide = SplitSide.LEFT), narrowTaskId = 11, wideTaskId = 10,
        )
        fixture.idle()

        val after = controller.pillView!!.readSplitField("pickerBounds") as SplitBounds?
        val expected = boundsFor(SplitSide.LEFT).second
        assertEquals("the picker tracks the mirrored pane", expected, after)
        assertEquals(
            "the mirrored bounds replace the pre-mirror ones",
            boundsFor(SplitSide.RIGHT).second,
            before,
        )
    }
}
