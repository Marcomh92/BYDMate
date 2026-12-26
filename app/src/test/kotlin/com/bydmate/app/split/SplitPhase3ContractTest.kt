package com.bydmate.app.split

import app.cash.turbine.test
import com.bydmate.app.data.vehicle.FreeformLaunchOutcome
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.TopTaskInfo
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PHASE3_KNOWN_GOOD_FP = "BYD/Leopard3/eng.build.20260106:12/user/release-keys"

/** Backdrop that counts shows and hides, so the COVERED anchor and the forget/exit hides are pinnable. */
private class CountingBackdrop : SplitBackdrop {
    var showCalls = 0
    var hideCalls = 0
    var shown = false
    override suspend fun show(): Boolean { showCalls++; shown = true; return true }
    override fun hide() { hideCalls++; shown = false }
}

/**
 * A daemon that predates the tracked launch: implements only [HelperClient.launchFreeform] and
 * inherits the interface default [HelperClient.launchFreeformTracked]. The tracked override below
 * routes back through the interface default explicitly (a bare `by` delegation would bind the
 * delegate's method instead), so this test double executes the production default: flags ignored,
 * task id 0 reported.
 */
private class LegacyDaemon(delegate: HelperClient) : HelperClient by delegate {
    val launchArgs = mutableListOf<List<Any?>>()
    override suspend fun launchFreeform(
        packageName: String, displayId: Int, left: Int, top: Int, right: Int, bottom: Int,
        activityType: Int,
    ): FreeformLaunchResult {
        launchArgs += listOf(packageName, displayId, left, top, right, bottom, activityType)
        return FreeformLaunchResult.OK
    }
    override suspend fun launchFreeformTracked(
        packageName: String, displayId: Int, left: Int, top: Int, right: Int, bottom: Int,
        activityType: Int, flags: Int,
    ): FreeformLaunchOutcome =
        super<HelperClient>.launchFreeformTracked(
            packageName, displayId, left, top, right, bottom, activityType, flags,
        )
}

/**
 * Phase-3 split contract: the freeform exit that releases panes without flips or kills, the
 * 800 ms post-exit toggle guard (armed before Idle on both the Active and the Dormant-exit
 * branch, and honoured even for `alwaysStart`), the COVERED backdrop anchor (kept while dormant,
 * hidden on forget and on Dormant exit), `restoreSplit(alreadyResumed)`, the tracked launch
 * (positive daemon task id skips the confirming poll, 0 polls; the placement passes the atomic
 * flag; the interface default ignores flags and reports 0), and the
 * `SplitStageActivity.shouldRestoreCoveredSession` predicate.
 *
 * Sibling suites: SplitPhase2ContractTest (toggle table), SplitPhase2RestoreTest (restore
 * failure paths), SplitPhase2LifecycleTest (dormancy, exit on Dormant, pre-split capture),
 * SplitSessionManagerTest (freeform exit order, start paths), SplitSessionManager37Test
 * (native exit journal). Shared fakes live in SplitPhase2Fixtures.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPhase3ContractTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun TestScope.healthyManager(
        helper: HelperClient,
        prefs: SplitPreferences = Phase2FakePrefs(),
        backdrop: SplitBackdrop = Phase2FakeBackdrop(),
        journal: SplitJournal = Phase2Journal(),
        fakeNow: () -> Long = System::currentTimeMillis,
        tickDelayMs: Long = 60_000,
        policy: PaneTypePolicy = PaneTypePolicy(),
    ) = SplitSessionManager(
        helper, prefs, backdrop, backgroundScope,
        tickDelayMs = tickDelayMs,
        journal = journal,
        nowMs = fakeNow,
        paneTypePolicy = policy,
    )

    // ── (a) post-exit guard ───────────────────────────────────────────────────

    @Test fun `toggle on Idle within 800 ms of an exit is suppressed`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val journal = Phase2Journal()
        val backdrop = Phase2FakeBackdrop()
        var fakeNow = 0L
        val mgr = healthyManager(helper, backdrop = backdrop, journal = journal, fakeNow = { fakeNow })
        mgr.start(pair)

        fakeNow = 2_000L
        mgr.exit()
        assertEquals(SplitSessionState.Idle, mgr.state.value)

        // Same millisecond as the exit: the guard is armed BEFORE Idle becomes observable,
        // so even an immediately queued companion press cannot cold-start over it.
        assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser())
        assertTrue(
            "journal was ${journal.lines}",
            journal.lines.any { it.contains("toggle start suppressed (post-exit guard)") },
        )
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        assertFalse("a suppressed toggle must not raise the backdrop", backdrop.shown)
    }

    @Test fun `toggle on Idle within 800 ms of an exit is suppressed even with alwaysStart, then restarts past the guard`() =
        runTest {
            val helper = mockk<HelperClient>(relaxed = true)
            helper.phase2HealthyStartStubs()
            var fakeNow = 0L
            val mgr = healthyManager(helper, fakeNow = { fakeNow })
            mgr.start(pair)

            fakeNow = 2_000L
            mgr.exit()

            // alwaysStart never bypasses the post-exit guard on Idle: a widget press inside
            // the window is the companion's second DOWN, not a new session.
            fakeNow = 2_500L
            assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser(alwaysStart = true))
            assertEquals(SplitSessionState.Idle, mgr.state.value)

            // The guard expires on its own: exactly 800 ms out the same press cold-starts.
            fakeNow = 2_800L
            assertEquals(
                SplitToggleResult.Start(SplitStartResult.OK),
                mgr.toggleByUser(alwaysStart = true),
            )
            assertTrue(mgr.state.value is SplitSessionState.Active)
        }

    @Test fun `a toggle issued while the exit is still raising the pre-split target is suppressed`() =
        runTest {
            val helper = mockk<HelperClient>(relaxed = true)
            helper.phase2HealthyStartStubs()
            // No pre-split snapshot: the exit falls through to the launcher fallback — a suspend
            // point AFTER the guard is armed but BEFORE the exit returns.
            coEvery { helper.getTopTask() } returns null
            var fakeNow = 2_000L
            val mgr = healthyManager(helper, fakeNow = { fakeNow })
            mgr.start(pair)

            val gate = CompletableDeferred<Unit>()
            coEvery { helper.pressHome() } coAnswers { gate.await(); true }
            val exiting = async { mgr.exit() }
            runCurrent()

            // Idle is already published and the exit is still parked inside the fallback: a press
            // now is the companion's second DOWN arriving mid-teardown. The Active branch arms the
            // guard BEFORE publishing Idle, and toggleByUser reads the state lock-free (it only
            // takes the session mutex for a real start), so this suppresses without ever blocking.
            assertEquals(SplitSessionState.Idle, mgr.state.value)
            val result = try {
                withTimeout(5_000) { mgr.toggleByUser() }
            } catch (_: TimeoutCancellationException) {
                throw AssertionError(
                    "toggleByUser parked on the session mutex instead of suppressing: " +
                        "the post-exit guard was not armed before the exit's daemon call",
                )
            }
            assertEquals(SplitToggleResult.Suppressed, result)

            gate.complete(Unit)
            exiting.await()
            assertEquals(SplitSessionState.Idle, mgr.state.value)
        }

    @Test fun `exit on a dormant session arms the post-exit guard`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val journal = Phase2Journal()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        var fakeNow = 5_000L
        val mgr = healthyManager(helper, journal = journal, fakeNow = { fakeNow }, tickDelayMs = 100)
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        mgr.exit()
        assertEquals(SplitSessionState.Idle, mgr.state.value)

        // Same millisecond: the Dormant-exit branch arms the guard before Idle is observable too.
        assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser())
        assertTrue(
            "journal was ${journal.lines}",
            journal.lines.any { it.contains("toggle start suppressed (post-exit guard)") },
        )
    }

    // ── (b) pre-split snapshot gates ──────────────────────────────────────────
    //
    // The teardown guarantee itself (no flips, no kills, raise last, journal order) lives in
    // SplitSessionManagerTest's freeform exit test; these two pin the snapshot branches around it.

    @Test fun `exit with a stale pre-split snapshot goes home`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.pre.app", 77, 1, 1, 0)
        val journal = Phase2Journal()
        var fakeNow = 0L
        val mgr = healthyManager(helper, journal = journal, fakeNow = { fakeNow })
        mgr.start(pair)

        // Nine hours later: the snapshot is older than the 8 h freshness window, so the exit
        // must show the launcher instead of raising an app the user left long ago.
        fakeNow = 9 * 60 * 60 * 1000L
        mgr.exit()

        assertEquals(SplitSessionState.Idle, mgr.state.value)
        assertTrue(
            "journal was ${journal.lines}",
            journal.lines.any { it.contains("exit: pre-split snapshot too old — not restored") },
        )
        coVerify(exactly = 1) { helper.pressHome() }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        coVerify(exactly = 0) { helper.launchApp(any()) }
    }

    @Test fun `exit with no pre-split snapshot falls back to the launcher`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTopTask() } returns null
        val journal = Phase2Journal()
        val mgr = healthyManager(helper, journal = journal)
        mgr.start(pair)

        mgr.exit()

        assertEquals(SplitSessionState.Idle, mgr.state.value)
        coVerify(exactly = 1) { helper.pressHome() }
        assertTrue(
            "journal was ${journal.lines}",
            journal.lines.any { it.contains("exit: no pre-split snapshot — home") },
        )
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        coVerify(exactly = 0) { helper.launchApp(any()) }
    }

    // ── (c) Dormant backdrop ──────────────────────────────────────────────────

    /** Parks the session dormant behind a foreign fullscreen cover (the 2-tick COVERED gate). */
    private fun TestScope.parkCovered(helper: HelperClient) {
        coEvery { helper.getTopTask() } returns TopTaskInfo("com.foreign.app", 99, 1, 1, 0)
        coEvery { helper.getTopTaskPackage() } returns null
        coEvery { helper.getTopTaskPackageOrSkip() } returns null
        advanceTimeBy(60_001); runCurrent()
        advanceTimeBy(60_001); runCurrent()
    }

    @Test fun `a COVERED dormancy keeps the backdrop as its z-order anchor`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val mgr = healthyManager(helper, backdrop = backdrop)
        mgr.start(pair)
        assertEquals("precondition: the start raised the backdrop", 1, backdrop.showCalls)

        parkCovered(helper)

        val dormant = mgr.state.value as? SplitSessionState.Dormant
        assertEquals(EndReason.COVERED, dormant?.reason)
        assertEquals("COVERED must not hide its anchor", 0, backdrop.hideCalls)
        assertTrue(backdrop.shown)
    }

    @Test fun `a MAXIMIZED dormancy hides the backdrop`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mgr = healthyManager(helper, backdrop = backdrop, tickDelayMs = 100)
        mgr.start(pair)

        phase2ParkDormantNarrow(mgr, helper, wide)

        val dormant = mgr.state.value as? SplitSessionState.Dormant
        assertEquals(EndReason.MAXIMIZED, dormant?.reason)
        assertEquals("the expanded pane owns the screen, not the backdrop", 1, backdrop.hideCalls)
        assertFalse(backdrop.shown)
    }

    @Test fun `forgetting a dormant session hides the backdrop`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val prefs = Phase2FakePrefs()
        val mgr = healthyManager(helper, prefs = prefs, backdrop = backdrop)
        mgr.start(pair)
        parkCovered(helper)
        assertEquals("precondition: COVERED kept the backdrop", 0, backdrop.hideCalls)

        // A restore that cannot run forgets the session: the anchor must not leak into Idle.
        prefs.setFeatureEnabled(false)
        assertEquals(SplitStartResult.DISABLED, mgr.restoreSplit())

        assertEquals(SplitSessionState.Idle, mgr.state.value)
        assertEquals(1, backdrop.hideCalls)
        assertFalse(backdrop.shown)
    }

    @Test fun `exit on a dormant session hides the backdrop and ends it`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val mgr = healthyManager(helper, backdrop = backdrop)
        mgr.start(pair)
        assertEquals("precondition: the start raised the backdrop", 1, backdrop.showCalls)

        // Park COVERED so the anchor is genuinely up: the dormant session keeps it.
        parkCovered(helper)
        assertEquals("precondition: COVERED kept its anchor", 0, backdrop.hideCalls)
        assertTrue(backdrop.shown)

        mgr.events.test {
            mgr.exit()
            assertEquals(SplitEvent.SessionEnded(EndReason.EXIT), awaitItem())
        }

        assertEquals(SplitSessionState.Idle, mgr.state.value)
        // An explicit close must not leak the anchor: exactly one hide, and nothing
        // task-side may run.
        assertEquals("Dormant exit must hide the anchor", 1, backdrop.hideCalls)
        assertFalse(backdrop.shown)
        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
    }

    // ── (d) restoreSplit(alreadyResumed) ───────────────────────────────────────

    @Test fun `restore with alreadyResumed skips the backdrop show`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mgr = healthyManager(helper, backdrop = backdrop, tickDelayMs = 100)
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        helper.phase2HealthyStartStubs()
        val showsAfterPark = backdrop.showCalls

        // The backdrop's own onResume path: it is already resumed and top, so show() would
        // wait out a 2 s deferred timeout that can never complete.
        assertEquals(SplitStartResult.OK, mgr.restoreSplit(alreadyResumed = true))

        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        assertEquals("already resumed: no show of its own", showsAfterPark, backdrop.showCalls)
    }

    @Test fun `restore without alreadyResumed fronts the backdrop`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val backdrop = CountingBackdrop()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val mgr = healthyManager(helper, backdrop = backdrop, tickDelayMs = 100)
        mgr.start(pair)
        phase2ParkDormantNarrow(mgr, helper, wide)
        helper.phase2HealthyStartStubs()
        val showsAfterPark = backdrop.showCalls

        // Every other entry point has a stopped or absent backdrop and MUST front it, or the
        // session goes Active with no z-order anchor.
        assertEquals(SplitStartResult.OK, mgr.restoreSplit(alreadyResumed = false))

        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
        assertEquals(showsAfterPark + 1, backdrop.showCalls)
    }

    // ── (e) tracked task id ───────────────────────────────────────────────────

    @Test fun `a reported task id skips the confirming poll`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        // No task yet: both panes take the clean-start branch straight into the tracked launch.
        coEvery { helper.getTaskState(any()) } returns null
        coEvery {
            helper.launchFreeformTracked("pkg.wide", any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(FreeformLaunchResult.OK, 42)
        coEvery {
            helper.launchFreeformTracked("pkg.narrow", any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(FreeformLaunchResult.OK, 43)
        val journal = Phase2Journal()
        val mgr = healthyManager(helper, journal = journal)

        assertEquals(SplitStartResult.OK, mgr.start(pair))
        assertEquals(SplitSessionState.Active(pair, 43, 42), mgr.state.value)
        // At most the forceStopIfNeeded snapshot plus the placement read per pane: the daemon
        // id is trusted, so no confirming poll runs (the zero-id sibling below proves the poll
        // would add reads). atMost, not exactly: a future read-plan optimisation must not fail
        // this pin.
        coVerify(atMost = 2) { helper.getTaskState("pkg.wide") }
        coVerify(atMost = 2) { helper.getTaskState("pkg.narrow") }
        assertFalse(
            "no confirming poll may run, journal was ${journal.lines}",
            journal.lines.any { it.contains("no task after launch") },
        )
    }

    @Test fun `a zero task id polls until the pane is confirmed or failed`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        // The daemon placed the pane but reported no id: every read says "no task yet".
        coEvery { helper.getTaskState(any()) } returns phase2Dead()
        coEvery {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(FreeformLaunchResult.OK)
        val journal = Phase2Journal()
        val mgr = healthyManager(helper, journal = journal)

        assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.start(pair))

        assertTrue(
            "journal was ${journal.lines}",
            journal.lines.any { it.contains("no task after launch") },
        )
        // Far more than the two snapshot reads: the bounded confirming poll ran its course.
        coVerify(atLeast = 6) { helper.getTaskState("pkg.wide") }
        assertEquals(SplitSessionState.Idle, mgr.state.value)
    }

    // ── (f) atomic flag and the interface default ─────────────────────────────

    @Test fun `the split placement launches through the tracked call with the atomic flag`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.getTaskState(any()) } returns null
        coEvery {
            helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(FreeformLaunchResult.OK, 42)
        val mgr = healthyManager(
            helper,
            policy = PaneTypePolicy(PHASE3_KNOWN_GOOD_FP),
        )

        assertEquals(SplitStartResult.OK, mgr.start(pair))

        // Split-only: the atomic launch-at-bounds path, STANDARD-typed on known-good firmware.
        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", 0, any(), any(), any(), any(),
                HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", 0, any(), any(), any(), any(),
                HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
    }

    @Test fun `the default tracked implementation ignores flags and reports task id 0`() = runTest {
        val legacy = LegacyDaemon(mockk(relaxed = true))

        val outcome = legacy.launchFreeformTracked(
            "pkg.wide", 0, 10, 20, 30, 40,
            HelperBinderProtocol.PANE_TYPE_STANDARD,
            HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
        )

        assertEquals(FreeformLaunchOutcome(FreeformLaunchResult.OK, 0), outcome)
        // The plain 7-arg call reached the legacy daemon untouched: no flags travel with it.
        assertEquals(
            listOf(
                listOf(
                    "pkg.wide", 0, 10, 20, 30, 40,
                    HelperBinderProtocol.PANE_TYPE_STANDARD,
                ),
            ),
            legacy.launchArgs,
        )
    }

    // ── shouldRestoreCoveredSession ───────────────────────────────────────────
    //
    // NOTE (review L3): the SplitStageActivity.onResume → restoreSplit(alreadyResumed = true)
    // wiring itself is verified by inspection only — the activity is Hilt-injected and its
    // resume path is not unit-drivable without a full activity scenario (same convention as
    // SplitStageResurfaceTest, which pins shouldReassertPanes as a predicate only). Every
    // unit-testable half of contract 4 (the predicate, alreadyResumed true/false) is pinned
    // here and in the restore tests above.

    @Test fun `shouldRestoreCoveredSession only fires for a stopped COVERED dormancy`() {
        val covered = SplitSessionState.Dormant(
            pair, 11, 10, DEFAULT_NARROW_FRACTION, EndReason.COVERED,
        )
        val maximized = SplitSessionState.Dormant(
            pair, 11, 10, DEFAULT_NARROW_FRACTION, EndReason.MAXIMIZED, maximizedPane = Pane.NARROW,
        )
        val native = SplitSessionState.Dormant(
            pair, 11, 10, DEFAULT_NARROW_FRACTION, EndReason.NATIVE_SPLIT,
        )
        val cases = listOf(
            Triple("first resume of a fresh session", false, SplitSessionState.Active(pair, 11, 10)) to false,
            Triple("running session resurfaces", true, SplitSessionState.Active(pair, 11, 10)) to false,
            Triple("covered session resurfaces", true, covered) to true,
            Triple("covered dormancy without a stop", false, covered) to false,
            Triple("maximized session resumes", true, maximized) to false,
            Triple("idle resume", true, SplitSessionState.Idle) to false,
            Triple("native-split dormancy", true, native) to false,
        )
        cases.forEach { (case, expected) ->
            assertEquals(
                case.first,
                expected,
                shouldRestoreCoveredSession(wasStopped = case.second, state = case.third),
            )
        }
    }
}

// ─── File contract ───────────────────────────────────────────────────────────
// Logic verified: the phase-3 exit (post-exit guard incl. alwaysStart and the Dormant-exit
// branch, stale/missing pre-split snapshot gates), the Dormant backdrop (COVERED keeps,
// MAXIMIZED/forget/Dormant-exit hide), restoreSplit(alreadyResumed), the tracked launch
// (positive id skips the poll, 0 polls, atomic flag, interface default), and the
// shouldRestoreCoveredSession predicate. Teardown-guarantee canonical home stays
// SplitSessionManagerTest's freeform exit test; native-exit journal lives in
// SplitSessionManager37Test. Fakes: CountingBackdrop, LegacyDaemon (local; sibling suites
// keep their own copies), shared phase-2 fixtures reused.
// Bugs documented: none - no production file was modified.
// Review status: reviewer round 1 addressed (H1/M1/L1-L5/N1-N3 fixed; L6 routed to the docs
// round); assertions derived from the reviewed round-3 production code.
