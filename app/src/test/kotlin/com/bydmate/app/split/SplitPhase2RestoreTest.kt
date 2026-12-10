package com.bydmate.app.split

import app.cash.turbine.test
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.SplitTaskState
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase-2 restore contract: `start()` on a Dormant session (same pair restores, other pair
 * forgets and cold-starts), all four restore failure paths, dead-vs-live pane handling, and
 * the stored narrow fraction surviving Dormant → restore.
 *
 * Split out of SplitPhase2ContractTest (detekt LargeClass); bodies unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPhase2RestoreTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    @Test fun `restore re-binds the panes with the stored narrow fraction`() = runTest {
        // A resized split (0.4, not the 1/3 default) must survive Dormant → restore: the
        // fraction is fixed at start, carried by the dormant snapshot, and re-bound on restore.
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val prefs = Phase2FakePrefs()
        prefs.storedNarrowFraction = 0.4f
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        assertEquals(
            SplitSessionState.Active(pair, 11, 10, narrowFraction = 0.4f),
            mgr.state.value,
        )
        phase2ParkDormantNarrow(mgr, helper, wide)
        val dormant = mgr.state.value as SplitSessionState.Dormant
        assertEquals(0.4f, dormant.narrowFraction)

        helper.phase2HealthyStartStubs()
        clearMocks(helper, answers = false)

        assertEquals(SplitStartResult.OK, mgr.restoreSplit())
        assertEquals(SplitSessionState.Active(pair, 11, 10, narrowFraction = 0.4f), mgr.state.value)
        val (expectedWide, expectedNarrow) = boundsFor(SplitSide.RIGHT, 0.4f)
        coVerify(exactly = 1) {
            helper.setTaskBounds(
                11, expectedNarrow.left, expectedNarrow.top,
                expectedNarrow.right, expectedNarrow.bottom,
            )
        }
        coVerify(exactly = 1) {
            helper.setTaskBounds(
                10, expectedWide.left, expectedWide.top,
                expectedWide.right, expectedWide.bottom,
            )
        }
    }

    // ── start() on a dormant session ──────────────────────────────────────────

    @Test fun `start with a different pair forgets the dormant session and starts fresh`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, narrow) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // New pair cold-starts: no task yet, then the launched task appears.
        val other = SplitPair("pkg.new.narrow", "pkg.new.wide", SplitSide.RIGHT)
        val (otherWide, otherNarrow) = boundsFor(SplitSide.RIGHT)
        helper.phase2StubLaunch("pkg.new.wide", "pkg.new.narrow")
        coEvery { helper.getTaskState("pkg.new.wide") } returnsMany listOf(
            phase2Dead(),
            phase2Dead(),
            SplitTaskState(20, 5, otherWide.left, otherWide.top, otherWide.right, otherWide.bottom),
        )
        coEvery { helper.getTaskState("pkg.new.narrow") } returnsMany listOf(
            phase2Dead(),
            phase2Dead(),
            SplitTaskState(21, 5, otherNarrow.left, otherNarrow.top, otherNarrow.right, otherNarrow.bottom),
        )

        val result = mgr.start(other)

        assertEquals(SplitStartResult.OK, result)
        assertEquals(SplitSessionState.Active(other, 21, 20), mgr.state.value)
        // Forgetting is task-free: the dormant panes were never flipped or relaunched.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(11, any(), any()) }
        coVerify(exactly = 0) { helper.setTaskWindowingMode(10, any(), any()) }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked("pkg.narrow", any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked("pkg.wide", any(), any(), any(), any(), any(), any(), any())
        }
        // ...while the new pair actually launched.
        coVerify {
            helper.launchFreeformTracked("pkg.new.wide", any(), any(), any(), any(), any(), any(), any())
        }
        coVerify {
            helper.launchFreeformTracked("pkg.new.narrow", any(), any(), any(), any(), any(), any(), any())
        }
    }

    // ── restore failure paths ─────────────────────────────────────────────────

    @Test fun `restore with the wide pane unavailable forgets the session`() = runTest {
        val journal = Phase2Journal()
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val backdrop = Phase2FakeBackdrop()
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), backdrop, backgroundScope, tickDelayMs = 100,
            journal = journal,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Wide raise refused, relaunch reports the firmware no longer honours freeform.
        helper.phase2HealthyStartStubs()
        coEvery { helper.raiseFreeformTaskDetailed("pkg.wide", any(), any()) } returns RaiseOutcome.REFUSED
        helper.phase2StubLaunch("pkg.narrow")
        helper.phase2StubLaunch("pkg.wide", result = FreeformLaunchResult.UNAVAILABLE)

        mgr.events.test {
            assertEquals(SplitStartResult.FREEFORM_UNAVAILABLE, mgr.restoreSplit())
            // Failures forget silently: no SessionEnded masquerading as an exit.
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        // Nothing was placed, so nothing is reverted.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        assertFalse("backdrop must be hidden after a failed restore", backdrop.shown)
        assertTrue(
            "journal must record the unavailable wide placement, was ${journal.lines}",
            journal.lines.any { it.contains("restore wide unavailable") },
        )
    }

    @Test fun `restore with the narrow pane unavailable reverts the wide pane`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val backdrop = Phase2FakeBackdrop()
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), backdrop, backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Wide re-attaches; narrow raise refused and relaunch reports freeform unavailable.
        helper.phase2HealthyStartStubs()
        coEvery { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) } returns RaiseOutcome.REFUSED
        helper.phase2StubLaunch("pkg.wide")
        helper.phase2StubLaunch("pkg.narrow", result = FreeformLaunchResult.UNAVAILABLE)

        mgr.events.test {
            assertEquals(SplitStartResult.FREEFORM_UNAVAILABLE, mgr.restoreSplit())
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        // The placed wide pane is reverted to fullscreen; narrow was never placed.
        coVerify(exactly = 1) { helper.setTaskWindowingMode(10, 1) }
        coVerify(exactly = 0) { helper.setTaskWindowingMode(11, 1) }
        assertFalse("backdrop must be hidden after a failed restore", backdrop.shown)
    }

    @Test fun `restore with the narrow pane failing reverts both panes`() = runTest {
        val journal = Phase2Journal()
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val backdrop = Phase2FakeBackdrop()
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), backdrop, backgroundScope, tickDelayMs = 100,
            journal = journal,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Wide re-attaches; narrow raise refused and its relaunch fails honestly.
        helper.phase2HealthyStartStubs()
        coEvery { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) } returns RaiseOutcome.REFUSED
        helper.phase2StubLaunch("pkg.wide")
        helper.phase2StubLaunch("pkg.narrow", result = FreeformLaunchResult.FAILED)

        mgr.events.test {
            assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.restoreSplit())
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        // Both panes are reverted to fullscreen.
        coVerify(exactly = 1) { helper.setTaskWindowingMode(10, 1) }
        coVerify(exactly = 1) { helper.setTaskWindowingMode(11, 1) }
        assertFalse("backdrop must be hidden after a failed restore", backdrop.shown)
        assertTrue(
            "journal must name the failed narrow placement, was ${journal.lines}",
            journal.lines.any { it.contains("restore narrow pkg.narrow") },
        )
    }

    @Test fun `restore with the wide pane failing touches no pane`() = runTest {
        val journal = Phase2Journal()
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val backdrop = Phase2FakeBackdrop()
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), backdrop, backgroundScope, tickDelayMs = 100,
            journal = journal,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Wide raise refused and its relaunch fails: nothing was ever placed.
        helper.phase2HealthyStartStubs()
        coEvery { helper.raiseFreeformTaskDetailed("pkg.wide", any(), any()) } returns RaiseOutcome.REFUSED
        helper.phase2StubLaunch("pkg.wide", result = FreeformLaunchResult.FAILED)
        helper.phase2StubLaunch("pkg.narrow")

        mgr.events.test {
            assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.restoreSplit())
            expectNoEvents()
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        assertFalse("backdrop must be hidden after a failed restore", backdrop.shown)
        assertTrue(
            "journal must name the failed wide placement, was ${journal.lines}",
            journal.lines.any { it.contains("restore wide pkg.wide") },
        )
    }

    // ── dead pane vs live pane ────────────────────────────────────────────────

    @Test fun `restore relaunches a dead pane while only raising the live one`() = runTest {
        val journal = Phase2Journal()
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, narrow) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
            journal = journal,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Narrow died while dormant (killed on the maximized screen); wide is still freeform.
        helper.phase2StubLaunch("pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed("pkg.wide", any(), any()) } returns RaiseOutcome.RAISED
        helper.phase2StubTask("pkg.wide", 10, 5, wide)
        coEvery { helper.getTaskState("pkg.narrow") } returnsMany listOf(
            // forceStopIfNeeded read (dead → fast path) + placePane initial read (dead → clean
            // start) + confirm read (the relaunched task is live).
            phase2Dead(),
            phase2Dead(),
            SplitTaskState(11, 5, narrow.left, narrow.top, narrow.right, narrow.bottom),
        )

        assertEquals(SplitStartResult.OK, mgr.restoreSplit())
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        // Dead pane: clean-started with exactly one launch and no force-stop.
        coVerify(exactly = 1) {
            helper.launchFreeformTracked("pkg.narrow", any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { helper.forceStop("pkg.narrow") }
        // Live pane: raised, never force-stopped or launched.
        coVerify(atLeast = 1) { helper.raiseFreeformTaskDetailed("pkg.wide", any(), any()) }
        coVerify(exactly = 0) { helper.forceStop("pkg.wide") }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked("pkg.wide", any(), any(), any(), any(), any(), any(), any())
        }
        // A clean start is not a relaunch: no force-stop journal line for the narrow pane.
        assertFalse(
            "a clean-started pane must not be journaled as force-stopped, was ${journal.lines}",
            journal.lines.any { it.contains("force-stop pkg.narrow") },
        )
    }

}
