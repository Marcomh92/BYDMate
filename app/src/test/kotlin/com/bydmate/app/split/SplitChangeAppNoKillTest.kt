package com.bydmate.app.split

import android.content.Context
import com.bydmate.app.data.vehicle.FreeformLaunchOutcome
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NO_KILL_FINGERPRINT = "BYD/SongL/eng.build.20260320:12/user/release-keys"

private class NoKillJournal : SplitJournal {
    val lines = mutableListOf<String>()
    override fun append(payload: String) { lines += payload }
    override fun read(): List<String> = lines.toList()
}

private class NoKillBackdrop : SplitBackdrop {
    var shows = 0
    override suspend fun show(): Boolean { shows++; return true }
    override fun hide() = Unit
}

/**
 * App-switcher replacement ([SplitSessionManager.changeApp], no-kill contract).
 *
 * Replacing a pane must never flip the replaced task to fullscreen nor force-stop the
 * replaced package: both destroy the old app's state (media stops, activities relaunch).
 * The old task stays freeform behind the new pane; only z-order is re-asserted, and only
 * when the pane actually got a new task id.
 *
 * Related stale paths (cluster-departed panes) are pinned in `SplitSessionManagerTest`;
 * the same-task restore is pinned here, in `changeApp same-task restore`, because this class
 * owns the no-kill contract it exercises.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitChangeAppNoKillTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    private val wideBounds: SplitBounds get() = boundsFor(SplitSide.RIGHT).first
    private val narrowBounds: SplitBounds get() = boundsFor(SplitSide.RIGHT).second

    private fun newPrefs(): SplitPreferencesImpl {
        val ctx = mockk<Context>()
        every { ctx.getSharedPreferences(SplitPreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE) } returns
            fakeSplitSharedPrefs(mutableMapOf())
        // changeApp gates on the master switch like start does.
        return SplitPreferencesImpl(ctx).also { it.saveMenuPair(pair); it.setFeatureEnabled(true) }
    }

    private fun HelperClient.stubFreeformTask(pkg: String, taskId: Int, bounds: SplitBounds) {
        coEvery { getTaskState(pkg) } returns
            SplitTaskState(taskId, 5, bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    private fun HelperClient.stubTrackedLaunch(pkg: String, outcome: FreeformLaunchOutcome) {
        coEvery {
            launchFreeformTracked(pkg, any(), any(), any(), any(), any(), any(), any())
        } returns outcome
    }

    /** Starts the session, then forgets start's helper traffic so later zero-call checks are exact. */
    private suspend fun TestScope.startActive(
        helper: HelperClient,
        prefs: SplitPreferencesImpl,
        backdrop: NoKillBackdrop,
        journal: NoKillJournal,
    ): SplitSessionManager {
        helper.stubFreeformTask("pkg.wide", 10, wideBounds)
        helper.stubFreeformTask("pkg.narrow", 11, narrowBounds)
        helper.stubTrackedLaunch("pkg.wide", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        helper.stubTrackedLaunch("pkg.narrow", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        // The restart paths consult forceStop; a healthy daemon reports success.
        coEvery { helper.forceStop(any()) } returns true
        val mgr = SplitSessionManager(
            helper, prefs, backdrop, backgroundScope, tickDelayMs = 60_000,
            journal = journal, paneTypePolicy = PaneTypePolicy(NO_KILL_FINGERPRINT),
        )
        assertEquals(SplitStartResult.OK, mgr.start(pair))
        // answers = false keeps the stubs; only the recorded calls are cleared. (The flag
        // name reads backwards: clearing answers would drop the stubs this phase relies on.)
        // The hidden traffic is start()'s, which the changeApp pins below deliberately exclude.
        clearMocks(helper, answers = false)
        return mgr
    }

    private fun stubChangedPane(helper: HelperClient, newTaskId: Int) {
        helper.stubTrackedLaunch("pkg.new", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        helper.stubFreeformTask("pkg.new", newTaskId, narrowBounds)
        coEvery { helper.raiseFreeformTask(any(), any(), any()) } returns true
    }

    // ── Guards ──────────────────────────────────────────────────────────────

    @Test fun `changeApp with no session fails without launching`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = NoKillJournal()
        val mgr = SplitSessionManager(
            helper, newPrefs(), NoKillBackdrop(), backgroundScope, tickDelayMs = 60_000,
            journal = journal, paneTypePolicy = PaneTypePolicy(NO_KILL_FINGERPRINT),
        )

        assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.changeApp(Pane.NARROW, "pkg.new"))

        coVerify(exactly = 0) { helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertTrue(journal.lines.any { it.contains("no active session") })
    }

    @Test fun `a failed launch keeps the pair and records no override`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val journal = NoKillJournal()
        val mgr = startActive(helper, prefs, NoKillBackdrop(), journal)
        helper.stubTrackedLaunch("pkg.new", FreeformLaunchOutcome(FreeformLaunchResult.FAILED))

        assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.changeApp(Pane.NARROW, "pkg.new"))

        assertEquals(pair, (mgr.state.value as SplitSessionState.Active).pair)
        assertTrue(prefs.getPaneOverrides().isEmpty())
        assertEquals(pair, prefs.getSessionPair())
    }

    @Test fun `an unavailable freeform reports without recording`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val mgr = startActive(helper, prefs, NoKillBackdrop(), NoKillJournal())
        helper.stubTrackedLaunch("pkg.new", FreeformLaunchOutcome(FreeformLaunchResult.UNAVAILABLE))

        assertEquals(SplitStartResult.FREEFORM_UNAVAILABLE, mgr.changeApp(Pane.NARROW, "pkg.new"))

        assertTrue(prefs.getPaneOverrides().isEmpty())
    }

    @Test fun `a launch with no readable task id fails without recording`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val mgr = startActive(helper, prefs, NoKillBackdrop(), NoKillJournal())
        helper.stubTrackedLaunch("pkg.new", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        coEvery { helper.getTaskState("pkg.new") } returns SplitTaskState(-1, 0, 0, 0, 0, 0)

        assertEquals(SplitStartResult.LAUNCH_FAILED, mgr.changeApp(Pane.NARROW, "pkg.new"))

        assertTrue(prefs.getPaneOverrides().isEmpty())
    }

    // ── No-kill replace ─────────────────────────────────────────────────────

    @Test fun `a changed narrow task publishes the new pair and never touches the replaced task`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val backdrop = NoKillBackdrop()
        val journal = NoKillJournal()
        val mgr = startActive(helper, prefs, backdrop, journal)
        val showsAfterStart = backdrop.shows
        stubChangedPane(helper, newTaskId = 21)

        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.NARROW, "pkg.new"))

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(SplitPair("pkg.new", "pkg.wide", SplitSide.RIGHT), active.pair)
        assertEquals(21, active.narrowTaskId)
        assertEquals(10, active.wideTaskId)
        // The replacement is process-lifetime: session pair plus pane override.
        assertEquals(SplitPair("pkg.new", "pkg.wide", SplitSide.RIGHT), prefs.getSessionPair())
        assertEquals("pkg.new", prefs.getPaneOverrides()[Pane.NARROW])
        assertEquals("pkg.new", prefs.getLastPair()?.narrowPkg)
        // Z-order was re-asserted for the new task id: backdrop came front again.
        assertEquals(showsAfterStart + 1, backdrop.shows)
        coVerify { helper.raiseFreeformTask("pkg.new", any(), any()) }
        coVerify { helper.raiseFreeformTask("pkg.wide", any(), any()) }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        // The replaced task is id 11: scoping the pin to it (any mode) names the contract —
        // the replaced task's windowing mode is never touched. No flip to any mode passes.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(11, any(), any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
        assertTrue(journal.lines.any { it.contains("changeApp NARROW pkg.narrow -> pkg.new task=21") })
    }

    @Test fun `a changed wide task replaces the wide role and re-asserts`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val mgr = startActive(helper, prefs, NoKillBackdrop(), NoKillJournal())
        helper.stubTrackedLaunch("pkg.new", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        helper.stubFreeformTask("pkg.new", 22, wideBounds)
        coEvery { helper.raiseFreeformTask(any(), any(), any()) } returns true

        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.WIDE, "pkg.new"))

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(SplitPair("pkg.narrow", "pkg.new", SplitSide.RIGHT), active.pair)
        assertEquals(22, active.wideTaskId)
        assertEquals("pkg.new", prefs.getPaneOverrides()[Pane.WIDE])
        coVerify { helper.raiseFreeformTask("pkg.narrow", any(), any()) }
        coVerify { helper.raiseFreeformTask("pkg.new", any(), any()) }
        // Replaced task id 10 keeps whatever windowing mode it has: never touched, any mode.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(10, any(), any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
    }

    @Test fun `a same-task restore skips the z-order re-assert`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val backdrop = NoKillBackdrop()
        val mgr = startActive(helper, prefs, backdrop, NoKillJournal())
        val showsAfterStart = backdrop.shows
        // The app is still alive in its task: the confirming poll returns the old id.
        helper.stubTrackedLaunch("pkg.narrow", FreeformLaunchOutcome(FreeformLaunchResult.OK))

        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.NARROW, "pkg.narrow"))

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(pair, active.pair)
        assertEquals(11, active.narrowTaskId)
        assertEquals(showsAfterStart, backdrop.shows)
        coVerify(exactly = 0) { helper.raiseFreeformTask(any(), any(), any()) }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        // Same task id 11 reused in place: its windowing mode is never touched, any mode.
        coVerify(exactly = 0) { helper.setTaskWindowingMode(11, any(), any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
    }

    // ── Explicit start vs override ──────────────────────────────────────────

    @Test fun `an explicit start lands verbatim while the override still masks restores`() = runTest {
        // The documented divergence: start() opens the supplied pair verbatim, but the
        // process-lifetime override keeps masking the restore path (`getLastPair`).
        val helper = mockk<HelperClient>(relaxed = true)
        val prefs = newPrefs()
        val mgr = startActive(helper, prefs, NoKillBackdrop(), NoKillJournal())
        stubChangedPane(helper, newTaskId = 21)
        assertEquals(SplitStartResult.OK, mgr.changeApp(Pane.NARROW, "pkg.new"))

        val explicit = SplitPair("pkg.b", "pkg.w", SplitSide.LEFT)
        helper.stubTrackedLaunch("pkg.b", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        helper.stubTrackedLaunch("pkg.w", FreeformLaunchOutcome(FreeformLaunchResult.OK))
        helper.stubFreeformTask("pkg.b", 31, narrowBounds)
        helper.stubFreeformTask("pkg.w", 30, wideBounds)

        assertEquals(SplitStartResult.OK, mgr.start(explicit))

        // The explicit pair wins verbatim for this session — the override is not applied.
        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(explicit, active.pair)
        // ...but a later restore still opens the replaced app for the overridden role.
        assertEquals(SplitPair("pkg.new", "pkg.w", SplitSide.LEFT), prefs.getLastPair())
    }
}
