package com.bydmate.app.split

import android.content.Context
import app.cash.turbine.test
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.data.vehicle.TopTaskInfo
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase-2 toggle contract: the full [SplitSessionManager.toggleByUser] table — Active exit
 * outside the double-tap window, Suppressed inside it, alwaysStart restart, Dormant restore,
 * both null-restore race branches (session now Active → Start(OK); now Idle → startOrNoPair),
 * Idle start, NoPair, and the restore-arms-the-guard rule.
 *
 * Sibling suites: SplitPhase2RestoreTest (start-on-Dormant, failure paths, dead/live pane,
 * stored fraction), SplitPhase2LifecycleTest (dormancy, exit-on-Dormant, pre-split capture,
 * settle), SplitPhase2PrefsTest (narrow side, session-only pair). Shared fakes live in
 * SplitPhase2Fixtures.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPhase2ContractTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)

    // ── toggleByUser table ────────────────────────────────────────────────────

    @Test fun `toggle on Active outside the double-tap window exits`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow },
        )
        mgr.start(pair)

        // Past the 1500 ms double-tap window: the press is a genuine exit, not a double tap.
        fakeNow = 2_000L
        mgr.events.test {
            assertEquals(SplitToggleResult.Exited, mgr.toggleByUser())
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
    }

    @Test fun `toggle on Active inside the double-tap window is suppressed`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow },
        )
        mgr.start(pair)

        mgr.events.test {
            // Same virtual millisecond as the start: inside the window, the session is untouched.
            assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser())
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
    }

    @Test fun `toggle on Active with alwaysStart restarts the session in place`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow },
        )
        mgr.start(pair)

        // Past the window: the widget's platformized rule restarts instead of exiting.
        fakeNow = 2_000L
        mgr.events.test {
            assertEquals(SplitToggleResult.Start(SplitStartResult.OK), mgr.toggleByUser(alwaysStart = true))
            // The restart tears the old session down first (exit half), then starts fresh.
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
            expectNoEvents()
        }
        // Phase 3: the teardown releases the panes without flipping them; the fresh
        // session is live again with the same pair.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
    }

    @Test fun `toggle on Dormant restores the existing tasks`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, narrow) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Both panes still alive behind the maximized window: re-reads see them freeform.
        helper.phase2HealthyStartStubs()
        clearMocks(helper, answers = false)

        assertEquals(SplitToggleResult.Start(SplitStartResult.OK), mgr.toggleByUser())
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        // Re-attach only: no force-stop, no cold launch on either pane.
        coVerify(exactly = 0) { helper.forceStop(any()) }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(atLeast = 1) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
        coVerify(atLeast = 1) { helper.raiseFreeformTaskDetailed("pkg.wide", any(), any()) }
        // A re-attached pane is raised *and* re-bounded: one bounds stamp per pane.
        coVerify(exactly = 1) {
            helper.setTaskBounds(11, narrow.left, narrow.top, narrow.right, narrow.bottom)
        }
        coVerify(exactly = 1) {
            helper.setTaskBounds(10, wide.left, wide.top, wide.right, wide.bottom)
        }
        // The restore does not flip any pane out of freeform either.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
    }

    @Test fun `toggle queued behind another start reports the live session untouched`() = runTest {
        // The press read Dormant, but a start completed first: restoreSplit returns null while
        // Active, and the toggle must report Start(OK) without tearing the live session down.
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val gate = Phase2GateBackdrop()
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), gate, backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        helper.phase2HealthyStartStubs()

        // A same-pair start parks on the armed backdrop gate holding the manager mutex.
        gate.arm()
        val racingStart = async { mgr.start(pair) }
        runCurrent()
        // The toggle reads Dormant and queues its restore behind the racing start.
        val toggle = async { mgr.toggleByUser() }
        runCurrent()
        gate.release()

        mgr.events.test {
            assertEquals(SplitStartResult.OK, racingStart.await())
            assertEquals(SplitToggleResult.Start(SplitStartResult.OK), toggle.await())
            // Nobody tore anything down: no SessionEnded, no other event.
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        coVerify(exactly = 0) { helper.setTaskWindowingMode(11, 1) }
        coVerify(exactly = 0) { helper.setTaskWindowingMode(10, 1) }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `toggle queued behind start plus exit falls back to the saved pair`() = runTest {
        // The press read Dormant, but start+exit completed first: restoreSplit returns null while
        // Idle, and the toggle must fall back to startOrNoPair instead of reporting NoPair.
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val gate = Phase2GateBackdrop()
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), gate, backgroundScope, tickDelayMs = 100,
            nowMs = { fakeNow },
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        helper.phase2HealthyStartStubs()

        // A same-pair start parks on the armed backdrop gate holding the manager mutex.
        gate.arm()
        val racingStart = async { mgr.start(pair) }
        runCurrent()
        // Exit, then the toggle: both queue behind the racing start.
        val racingExit = async { mgr.exit() }
        runCurrent()
        val toggle = async { mgr.toggleByUser() }
        runCurrent()
        // Let the fallback start run cold (past the double-tap window the restore armed).
        fakeNow = 5_000L
        gate.release()

        mgr.events.test {
            assertEquals(SplitStartResult.OK, racingStart.await())
            racingExit.await()
            assertEquals(SplitToggleResult.Start(SplitStartResult.OK), toggle.await())
            // The exit half ran (EXIT), the fallback start emits nothing further.
            val items = cancelAndConsumeRemainingEvents()
                .filterIsInstance<app.cash.turbine.Event.Item<SplitEvent>>()
                .map { it.value }
            assertEquals(listOf(SplitEvent.SessionEnded(EndReason.EXIT)), items)
        }
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        coVerify(exactly = 0) {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `toggle on Idle with a saved pair starts it`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val prefs = Phase2FakePrefs()
        prefs.saveLastPair(pair)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )

        assertEquals(SplitToggleResult.Start(SplitStartResult.OK), mgr.toggleByUser())
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
    }

    @Test fun `toggle on Idle without a pair reports NoPair and touches no tasks`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )

        assertEquals(SplitToggleResult.NoPair, mgr.toggleByUser())
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        verify { helper wasNot Called }
    }

    @Test fun `a restore arms the double-tap guard exactly like a start`() = runTest {
        // Plan rule: "a restore arms the guard exactly as start() does" — a press queued right
        // behind the restore must be suppressed, not exit the session it just brought back.
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
            nowMs = { fakeNow },
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        helper.phase2HealthyStartStubs()

        mgr.events.test {
            assertEquals(SplitToggleResult.Start(SplitStartResult.OK), mgr.toggleByUser())
            // Same virtual millisecond: the restore armed the guard, so this press is suppressed.
            assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser())
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
    }

}

// ─── File contract ───────────────────────────────────────────────────────────
// Logic verified: the phase-2 toggleByUser table (exit / Suppressed / alwaysStart restart /
// dormant restore / both null-restore race branches / idle start / NoPair / guard armed by
// restore). Sibling suites cover restore, lifecycle, and prefs; shared fakes live in
// SplitPhase2Fixtures.
// Bugs documented: none — no production file was modified.
// Review status: detekt fix round; assertions byte-identical to the reviewed round-2 suite.
