package com.bydmate.app.split

import app.cash.turbine.test
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.data.vehicle.TopTaskInfo
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase-2 lifecycle contract: dormancy cancelling the watchdog and the media poll, `exit()`
 * on Dormant, pre-split capture (ordering, freshness, home target, 8 h staleness) and the
 * post-start settle window.
 *
 * Split out of SplitPhase2ContractTest (detekt LargeClass); bodies unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPhase2LifecycleTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    // ── dormancy cancels the watchdog and the media poll ─────────────────────

    @Test fun `entering Dormant stops the watchdog and the media poll`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns null
        coEvery { helper.getTopTaskPackageOrSkip() } returns null
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mediaSource = mockk<MediaSessionSource>(relaxed = true)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 100, mediaSource = mediaSource, mediaPollDelayMs = 50,
        )
        mgr.start(pair)

        // Both loops are alive: the watchdog tick and the media poll each read the daemon.
        advanceTimeBy(150)
        runCurrent()
        // Positive controls: the media poll and the watchdog both ran before dormancy.
        coVerify(atLeast = 1) { helper.getTopTaskPackageOrSkip() }
        coVerify(atLeast = 1) { helper.getTaskState("pkg.narrow") }

        // Narrow maximized: the t=100 tick parks the session dormant.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(11, 1, 0, 0, 1920, 1080)
        helper.phase2StubTask("pkg.wide", 10, 5, wide)
        advanceTimeBy(150)
        runCurrent()
        assertEquals(
            SplitSessionState.Dormant(
                pair, narrowTaskId = 11, wideTaskId = 10,
                narrowFraction = DEFAULT_NARROW_FRACTION,
                reason = EndReason.MAXIMIZED, maximizedPane = Pane.NARROW,
            ),
            mgr.state.value,
        )

        // Forget the pre-dormant reads: anything recorded from here proves a loop lived on.
        clearMocks(helper, answers = false)
        advanceTimeBy(500)
        runCurrent()

        assertEquals(
            "session must still be dormant",
            SplitSessionState.Dormant(
                pair, narrowTaskId = 11, wideTaskId = 10,
                narrowFraction = DEFAULT_NARROW_FRACTION,
                reason = EndReason.MAXIMIZED, maximizedPane = Pane.NARROW,
            ),
            mgr.state.value,
        )
        coVerify(exactly = 0) { helper.getTaskState(any()) }
        coVerify(exactly = 0) { helper.getTopTaskPackageOrSkip() }
    }

    // ── exit() on Dormant ─────────────────────────────────────────────────────

    @Test fun `exit on Dormant performs no task operations and emits SessionEnded EXIT`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
        )
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)

        // Forget the start's and the transition's calls: exit must add none of its own.
        clearMocks(helper, answers = false)

        mgr.events.test {
            mgr.exit()
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        // Forgetting is task-free: no flip, no focus, no stop, no raise, no pre-split restore.
        coVerify(exactly = 0) { helper.getTaskState(any()) }
        coVerify(exactly = 0) { helper.getTopTask() }
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
        coVerify(exactly = 0) { helper.launchFreeform(any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }
        coVerify(exactly = 0) { helper.setTaskBounds(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { helper.pressHome() }
        coVerify(exactly = 0) { helper.launchApp(any()) }
    }

    // ── pre-split capture ─────────────────────────────────────────────────────

    @Test fun `start captures the pre-split target before teardown and before backdrop`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.pre.app", 77, 1, 1, 0)
        val backdrop = mockk<SplitBackdrop>()
        coEvery { backdrop.show() } returns true
        every { backdrop.hide() } just runs
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), backdrop, backgroundScope, tickDelayMs = 60_000,
            nowMs = { fakeNow },
        )
        // First start captures (com.pre.app, 77); the second start (past the double-tap window
        // so it really restarts) tears the first session down.
        mgr.start(pair)
        fakeNow = 2_000L
        mgr.start(pair)

        // Order is load-bearing: capture reads the top task BEFORE the implicit teardown, the
        // teardown hides the backdrop and goes Idle without touching the panes (no fullscreen
        // revert flip since phase 3), and backdrop.show() runs only after the teardown.
        coVerifyOrder {
            helper.getTopTask()
            backdrop.hide()
            backdrop.show()
        }
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
    }

    @Test fun `exit restores the fresh pre-split app by focusing its task`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.pre.app", 77, 1, 1, 0)
        coEvery { helper.getTaskState("com.pre.app") } returns SplitTaskState(77, 1, 0, 0, 1920, 1080)
        coEvery { helper.setFocusedTask(77) } returns true
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
        )
        mgr.start(pair)

        mgr.events.test {
            mgr.exit()
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }
        coVerify(exactly = 1) { helper.setFocusedTask(77) }
        coVerify(exactly = 0) { helper.launchApp(any()) }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
    }

    @Test fun `exit restores the pre-split home target with the home key`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.home.pkg", 5, 1, 1, 0)
        coEvery { helper.pressHome() } returns true
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000,
            isHomePackage = { it == "com.home.pkg" },
        )
        mgr.start(pair)

        mgr.events.test {
            mgr.exit()
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }
        coVerify(exactly = 1) { helper.pressHome() }
        coVerify(exactly = 0) { helper.setFocusedTask(5) }
        coVerify(exactly = 0) { helper.launchApp(any()) }
    }

    @Test fun `exit drops a pre-split snapshot older than 8 hours`() = runTest {
        val journal = Phase2Journal()
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.pre.app", 77, 1, 1, 0)
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow }, journal = journal,
        )
        mgr.start(pair)

        // 8 h staleness bound (PRE_SPLIT_MAX_AGE_MS) plus one millisecond: fail closed.
        fakeNow = 8 * 3_600_000L + 1L
        mgr.events.test {
            mgr.exit()
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        coVerify(exactly = 0) { helper.setFocusedTask(77) }
        coVerify(exactly = 0) { helper.launchApp("com.pre.app") }
        assertTrue(
            "journal must record the stale snapshot, was ${journal.lines}",
            journal.lines.any { it.contains("too old") },
        )
    }

    // ── settle window ─────────────────────────────────────────────────────────

    @Test fun `the watchdog skips bounds snapping for exactly the two ticks after start`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, narrow) = boundsFor(SplitSide.RIGHT)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
            // Virtual clock: the settle deadline is t=300, so ticks at t=100,200 skip and the
            // t=300 tick snaps — deterministically, without racing wall-clock time.
            nowMs = { currentTime },
        )
        mgr.start(pair)

        // Narrow drifts right after the start.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(11, 5, 1300, 100, 1920, 980)
        helper.phase2StubTask("pkg.wide", 10, 5, wide)
        // Forget the raise-path stamp: only watchdog snaps may be recorded below.
        clearMocks(helper, answers = false)

        // Two ticks inside the settle window: no snap-back.
        advanceTimeBy(250)
        runCurrent()
        coVerify(exactly = 0) { helper.setTaskBounds(any(), any(), any(), any(), any()) }

        // Third tick, past the deadline: exactly one snap-back.
        advanceTimeBy(100)
        runCurrent()
        coVerify(exactly = 1) { helper.setTaskBounds(11, narrow.left, narrow.top, narrow.right, narrow.bottom) }
        assertTrue(mgr.state.value is SplitSessionState.Active)
    }

}
