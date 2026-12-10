package com.bydmate.app.ui.widget

import com.bydmate.app.R
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.split.SplitToggleResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Widget left-tap in SPLIT mode (W6-F5).
 *
 * The tap is a thin mapping over [SplitSessionManager.toggleByUser]: it never touches pane
 * tasks itself. What is pinned here is the *caller's* rendering of every [SplitToggleResult]:
 * `Exited`/`Start(OK)`/`Suppressed` show nothing, `NoPair` opens the first-pair picker, and
 * each failed [SplitStartResult] maps to its string. The manager-side transitions (exit on
 * Active, restore on Dormant, start on Idle, the double-tap guard) are pinned in
 * `SplitPhase2ContractTest`.
 */
class WidgetSplitTapTest {

    private val manager = mockk<SplitSessionManager>(relaxed = true)

    private var noPairCalls = 0
    private val errors = mutableListOf<Int>()

    private fun outcomeIs(outcome: SplitToggleResult) {
        coEvery { manager.toggleByUser(any()) } returns outcome
    }

    private fun tap(adbBlocked: Boolean = false, alwaysStart: Boolean = false) = runTest {
        WidgetController.runSplitTap(
            manager = manager,
            onNoPair = { noPairCalls++ },
            onError = { errors += it },
            adbBlocked = { adbBlocked },
            alwaysStart = alwaysStart,
        )
    }

    // ── Active session -> exit ──────────────────────────────────────────────────

    @Test fun `tap with an active session exits instead of starting`() {
        outcomeIs(SplitToggleResult.Exited)
        tap()
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        coVerify(exactly = 0) { manager.exit() }
        coVerify(exactly = 0) { manager.startLastPair() }
        assertEquals(0, noPairCalls)
        assertTrue(errors.isEmpty())
    }

    @Test fun `tap on a zombie session exits without probing pane liveness`() {
        // Zombie = state is Active but both pane tasks are gone (task ids never
        // resolved). The manager hardens that recovery path (R1); the tap just renders
        // the Exited outcome, with no liveness check of its own.
        outcomeIs(SplitToggleResult.Exited)
        tap()
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        coVerify(exactly = 0) { manager.exit() }
        coVerify(exactly = 0) { manager.startLastPair() }
        assertTrue(errors.isEmpty())
    }

    // ── alwaysStart (native panes, UI7) ─────────────────────────────────────────

    @Test fun `tap on native panes restores the pair instead of exiting`() {
        // On "platformized" firmware the tap has no exit half: the outcome is a Start,
        // whose pane reshuffle is the manager's business, not the tap's.
        outcomeIs(SplitToggleResult.Start(SplitStartResult.OK))
        tap(alwaysStart = true)
        coVerify(exactly = 1) { manager.toggleByUser(true) }
        coVerify(exactly = 0) { manager.exit() }
        coVerify(exactly = 0) { manager.startLastPair() }
        assertEquals(0, noPairCalls)
        assertTrue(errors.isEmpty())
    }

    @Test fun `tap on native panes without a session still starts the last pair`() {
        outcomeIs(SplitToggleResult.Start(SplitStartResult.OK))
        tap(alwaysStart = true)
        coVerify(exactly = 1) { manager.toggleByUser(true) }
        coVerify(exactly = 0) { manager.exit() }
        assertTrue(errors.isEmpty())
    }

    // ── Idle -> start last pair ─────────────────────────────────────────────────

    @Test fun `tap without a session starts the last pair`() {
        outcomeIs(SplitToggleResult.Start(SplitStartResult.OK))
        tap()
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        coVerify(exactly = 0) { manager.exit() }
        coVerify(exactly = 0) { manager.startLastPair() }
        assertEquals(0, noPairCalls)
        assertTrue(errors.isEmpty())
    }

    @Test fun `no saved pair opens the first-pair picker`() {
        outcomeIs(SplitToggleResult.NoPair)
        tap()
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        assertEquals(1, noPairCalls)
        assertTrue(errors.isEmpty())
    }

    @Test fun `suppressed double-tap shows no error and opens no picker`() {
        outcomeIs(SplitToggleResult.Suppressed)
        tap()
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        assertEquals(0, noPairCalls)
        assertTrue(errors.isEmpty())
    }

    // ── Error mapping (unchanged behaviour, pinned) ─────────────────────────────

    @Test fun `freeform unavailable shows the reboot hint`() {
        every { manager.freeformUnsupported() } returns false
        outcomeIs(SplitToggleResult.Start(SplitStartResult.FREEFORM_UNAVAILABLE))
        tap()
        assertEquals(listOf(R.string.split_freeform_reboot_hint), errors)
        assertEquals(0, noPairCalls)
    }

    @Test fun `freeform unavailable on unsupported firmware shows the unsupported hint`() {
        every { manager.freeformUnsupported() } returns true
        outcomeIs(SplitToggleResult.Start(SplitStartResult.FREEFORM_UNAVAILABLE))
        tap()
        assertEquals(listOf(R.string.split_freeform_unsupported_hint), errors)
        assertEquals(0, noPairCalls)
    }

    @Test fun `launch failure shows the launch-failed message`() {
        outcomeIs(SplitToggleResult.Start(SplitStartResult.LAUNCH_FAILED))
        tap()
        assertEquals(listOf(R.string.split_launch_failed), errors)
    }

    @Test fun `launch failure with a dead ADB channel names ADB in the message`() {
        // #133: every window op goes through the helper daemon, which cannot be spawned
        // without the on-device ADB channel — the user needs to hear that, not a bare
        // "could not launch".
        outcomeIs(SplitToggleResult.Start(SplitStartResult.LAUNCH_FAILED))
        tap(adbBlocked = true)
        assertEquals(listOf(R.string.split_launch_failed_adb), errors)
    }

    @Test fun `freeform unavailable is unaffected by the ADB state`() {
        every { manager.freeformUnsupported() } returns false
        outcomeIs(SplitToggleResult.Start(SplitStartResult.FREEFORM_UNAVAILABLE))
        tap(adbBlocked = true)
        assertEquals(listOf(R.string.split_freeform_reboot_hint), errors)
    }

    @Test fun `disabled feature shows the disabled message`() {
        outcomeIs(SplitToggleResult.Start(SplitStartResult.DISABLED))
        tap()
        assertEquals(listOf(R.string.split_feature_disabled), errors)
    }

    // ── steering key (owner: second press closes, also on UI7) ─────────────────

    @Test fun `steering key exits a native-panes session the widget tap would restore`() {
        outcomeIs(SplitToggleResult.Exited)
        tap(alwaysStart = WidgetController.splitAlwaysStart(fromWidget = false, nativePanes = true))
        coVerify(exactly = 1) { manager.toggleByUser(false) }
        coVerify(exactly = 0) { manager.exit() }
        coVerify(exactly = 0) { manager.startLastPair() }
    }

    @Test fun `only the widget tap on native panes drops the exit half`() {
        assertTrue(WidgetController.splitAlwaysStart(fromWidget = true, nativePanes = true))
        assertFalse(WidgetController.splitAlwaysStart(fromWidget = true, nativePanes = false))
        assertFalse(WidgetController.splitAlwaysStart(fromWidget = false, nativePanes = true))
        assertFalse(WidgetController.splitAlwaysStart(fromWidget = false, nativePanes = false))
    }
}
