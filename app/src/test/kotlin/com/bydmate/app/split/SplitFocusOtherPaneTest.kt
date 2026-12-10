package com.bydmate.app.split

import com.bydmate.app.data.vehicle.FreeformLaunchOutcome
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private class FocusPrefs(
    var mode: SplitPaneMode = SplitPaneMode.AUTO,
    var fraction: Float = DEFAULT_NARROW_FRACTION,
) : SplitPreferences {
    override fun getLastPair(): SplitPair? = null
    override fun saveLastPair(pair: SplitPair) = Unit
    override fun clearLastPair() = Unit
    override fun isFeatureEnabled(): Boolean = true
    override fun setFeatureEnabled(enabled: Boolean) = Unit
    override fun getPaneMode(): SplitPaneMode = mode
    override fun setPaneMode(mode: SplitPaneMode) { this.mode = mode }
    override fun getNarrowFraction(): Float = fraction
    override fun setNarrowFraction(fraction: Float) { this.fraction = fraction }
}

private class FocusBackdrop : SplitBackdrop {
    override suspend fun show(): Boolean = true
    override fun hide() = Unit
}

private class FocusJournal : SplitJournal {
    val lines = mutableListOf<String>()
    override fun append(payload: String) { lines += payload }
    override fun read(): List<String> = lines.toList()
}

private fun HelperClient.stubFocusLaunch() {
    coEvery { forceStop(any()) } returns true
    // Phase 3: pane placement goes through the tracked variant.
    coEvery { launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any()) } returns
        FreeformLaunchOutcome(FreeformLaunchResult.OK)
}

private const val FOCUS_KNOWN_GOOD = "BYD/Leopard3/eng.build.20260106:12/user/release-keys"
private const val FOCUS_UNKNOWN = "BYD/SongL/eng.build.20260320:12/user/release-keys"

/**
 * U1 split-interaction change: "Switch window" raises the non-top pane through
 * [SplitSessionManager.focusOtherPane]. All seams are exercised through the public suspend
 * function with a mocked [HelperClient]: return value, raise path, bounds re-apply, task-id
 * adoption and the journal are the observable outcomes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitFocusOtherPaneTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    private val wideBounds: SplitBounds get() = boundsFor(SplitSide.RIGHT).first
    private val narrowBounds: SplitBounds get() = boundsFor(SplitSide.RIGHT).second

    /**
     * Builds a [SplitSessionManager] with a stubbed helper (launches land, both panes read
     * live and freeform on the split display). Call [SplitSessionManager.start] to reach
     * [SplitSessionState.Active]; the watchdog tick is parked far away by default.
     */
    private data class FocusSessionConfig(
        val prefs: FocusPrefs = FocusPrefs(),
        val journal: FocusJournal = FocusJournal(),
        val policy: PaneTypePolicy = PaneTypePolicy(FOCUS_UNKNOWN),
        val tickDelayMs: Long = 60_000,
        val calibrate: (suspend (taskId: Int, taskDisplayId: Int) -> Boolean)? = null,
    )

    private fun TestScope.startSession(
        helper: HelperClient,
        config: FocusSessionConfig = FocusSessionConfig(),
    ): Pair<SplitSessionManager, FocusJournal> {
        helper.stubFocusLaunch()
        coEvery { helper.getTaskState("pkg.wide") } returns
            SplitTaskState(10, 5, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom)
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(11, 5, narrowBounds.left, narrowBounds.top, narrowBounds.right, narrowBounds.bottom)
        val mgr = SplitSessionManager(
            helper, config.prefs, FocusBackdrop(), backgroundScope,
            tickDelayMs = config.tickDelayMs, journal = config.journal,
            paneTypePolicy = config.policy, applyCalibratedBounds = config.calibrate,
        )
        return mgr to config.journal
    }

    private suspend fun startOk(holder: Pair<SplitSessionManager, FocusJournal>): SplitSessionManager {
        assertEquals(SplitStartResult.OK, holder.first.start(pair))
        return holder.first
    }

    private fun assertJournalHas(journal: FocusJournal, vararg fragments: String) {
        for (fragment in fragments) {
            assertTrue(
                "journal lacks '$fragment', journal was ${journal.lines}",
                journal.lines.any { it.contains(fragment) },
            )
        }
    }

    // ── Guards ────────────────────────────────────────────────────────────────

    @Test fun `focusOtherPane with no session returns false and reads nothing`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = SplitSessionManager(
            helper, FocusPrefs(), FocusBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )

        assertFalse(mgr.focusOtherPane())
        coVerify(exactly = 0) { helper.getTopTaskPackage() }
        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }
    }

    // ── Happy paths: the non-top pane is raised ───────────────────────────────

    @Test fun `top wide raises narrow and re-applies its bounds`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.narrow", 0, HelperBinderProtocol.PANE_TYPE_RECENTS) }
        coVerify {
            helper.setTaskBounds(
                11, narrowBounds.left, narrowBounds.top, narrowBounds.right, narrowBounds.bottom,
            )
        }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "focusOther -> NARROW pkg.narrow")
    }

    @Test fun `top narrow raises wide`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.narrow", "pkg.wide")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.wide", 0, HelperBinderProtocol.PANE_TYPE_RECENTS) }
        coVerify {
            helper.setTaskBounds(
                10, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom,
            )
        }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "focusOther -> WIDE pkg.wide")
    }

    @Test fun `a foreign top package falls back to the pane opposite the focused one`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = startOk(startSession(helper))
        // Focused pane is NARROW right after start, so the fallback target is WIDE.
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("com.foreign.app", "pkg.wide")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.wide", 0, any()) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
    }

    @Test fun `a same-app pair raises the pane opposite the focused one`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val (mgr, _) = startSession(helper, FocusSessionConfig(journal = journal))
        coEvery { helper.getTaskState("pkg.same") } returns
            SplitTaskState(10, 5, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom)
        val samePair = SplitPair("pkg.same", "pkg.same", SplitSide.RIGHT)
        assertEquals(SplitStartResult.OK, mgr.start(samePair))
        // The top read names the only package, so the first branch fires and the target is
        // the opposite of the focused pane (WIDE, since NARROW starts on top).
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.same", "pkg.same")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.same", 0, HelperBinderProtocol.PANE_TYPE_RECENTS) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "focusOther -> WIDE pkg.same")
    }

    @Test fun `an unreadable top package trusts the reported raise`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } throws RuntimeException("channel dead")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "top read unavailable")
    }

    // ── Fallback raise path ───────────────────────────────────────────────────

    @Test fun `a refused detailed raise falls back to setFocusedTask`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = startOk(startSession(helper))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.REFUSED
        coEvery { helper.setFocusedTask(11) } returns true

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.setFocusedTask(11) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
    }

    @Test fun `a throwing detailed raise falls back to setFocusedTask`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = startOk(startSession(helper))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } throws IOException("channel gone")
        coEvery { helper.setFocusedTask(11) } returns true

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.setFocusedTask(11) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
    }

    @Test fun `both raise paths failing reports failure`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.wide")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.NO_REPLY
        coEvery { helper.setFocusedTask(any()) } returns false

        assertFalse(mgr.focusOtherPane())

        assertJournalHas(journal, "could not raise NARROW pkg.narrow")
        coVerify(exactly = 0) { helper.setTaskBounds(any(), any(), any(), any(), any()) }
        // Only the initial top read happens: the switch reports failure before the
        // post-raise top re-read.
        coVerify(exactly = 1) { helper.getTopTaskPackage() }
    }

    @Test fun `a raise the top read contradicts reports failure`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.wide")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertFalse(mgr.focusOtherPane())

        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "raise reported OK but top is pkg.wide")
    }

    // ── Departed target ───────────────────────────────────────────────────────

    @Test fun `a departed target pane is skipped without a raise`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        // Start healthy first: returnsMany installed too early would be consumed by start's
        // own task-state reads, leaving the watchdog tick nothing to arm with.
        val (mgr, _) = startSession(
            helper,
            FocusSessionConfig(journal = journal, tickDelayMs = 100, calibrate = { _, _ -> true }),
        )
        assertEquals(SplitStartResult.OK, mgr.start(pair))
        // Forget start's own raises: only focusOtherPane's traffic may follow.
        clearMocks(helper, answers = false)
        coEvery { helper.getTaskState("pkg.wide") } returns
            SplitTaskState(10, 5, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom)
        // Narrow departs to the cluster on this tick; the departed flag stays set, so the
        // switch is skipped at the departed gate. The tile reads each pane once per tick and
        // focusOtherPane returns at the gate before touching getTaskState, so one value is all
        // the tick consumes.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(11, 5, 0, 0, 1280, 480, displayId = 2)
        advanceTimeBy(150)
        runCurrent()
        coEvery { helper.getTopTaskPackage() } returns "pkg.wide"

        assertFalse(mgr.focusOtherPane())

        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
        coVerify(exactly = 1) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "is on another display — skipped")
        assertTrue(
            "departed skip must not go through the grace branch, journal was ${journal.lines}",
            journal.lines.none { it.contains("panes are moving") },
        )
    }

    @Test fun `a pending calibration skips the switch without a raise`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val (mgr, _) = startSession(
            helper,
            FocusSessionConfig(journal = journal, tickDelayMs = 100, calibrate = { _, _ -> false }),
        )
        assertEquals(SplitStartResult.OK, mgr.start(pair))
        // Forget start's own raises: only focusOtherPane's traffic may follow.
        clearMocks(helper, answers = false)
        coEvery { helper.getTaskState("pkg.wide") } returns
            SplitTaskState(10, 5, wideBounds.left, wideBounds.top, wideBounds.right, wideBounds.bottom)
        // The tick sees narrow on the cluster but calibration fails, so the pane is marked
        // calibration-pending instead of departed. The pending marker keeps the departure
        // grace guard true, and the switch is skipped before any raise.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(11, 5, 0, 0, 1280, 480, displayId = 2)
        coEvery { helper.getTopTaskPackage() } returns "pkg.wide"
        advanceTimeBy(150)
        runCurrent()
        // Forget the tick's traffic: only focusOtherPane's calls may follow.
        clearMocks(helper, answers = false)
        coEvery { helper.getTopTaskPackage() } returns "pkg.wide"
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertFalse(mgr.focusOtherPane())

        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }
        coVerify(exactly = 1) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "panes are moving — skipped")
    }

    // ── Task re-creation ──────────────────────────────────────────────────────

    @Test fun `a re-created raised task is adopted and its bounds re-applied`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED
        // The raise re-created narrow's task with a fresh id.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(21, 5, narrowBounds.left, narrowBounds.top, narrowBounds.right, narrowBounds.bottom)

        assertTrue(mgr.focusOtherPane())

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(21, active.narrowTaskId)
        coVerify {
            helper.setTaskBounds(
                21, narrowBounds.left, narrowBounds.top, narrowBounds.right, narrowBounds.bottom,
            )
        }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "task re-created id=21")
    }

    // ── Bounds-write skips: the raised task is not usable ─────────────────────

    @Test fun `an unreadable raised task skips the bounds write`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        // Forget start's traffic so the zero-bounds-write check is exact.
        clearMocks(helper, answers = false)
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED
        // The raise landed, but narrow's task cannot be read back afterwards.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(-1, 5, narrowBounds.left, narrowBounds.top, narrowBounds.right, narrowBounds.bottom)

        assertTrue(mgr.focusOtherPane())

        coVerify(exactly = 0) { helper.setTaskBounds(any(), any(), any(), any(), any()) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "has no readable task after raise — bounds skipped")
    }

    @Test fun `a raised task off the split display skips the bounds write`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = FocusJournal()
        val mgr = startOk(startSession(helper, FocusSessionConfig(journal = journal)))
        // Forget start's traffic so the zero-bounds-write check is exact.
        clearMocks(helper, answers = false)
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED
        // The raise landed, but narrow's task sits on the cluster: writing the split
        // bounds to it would move a window on the wrong display.
        coEvery { helper.getTaskState("pkg.narrow") } returns
            SplitTaskState(21, 5, 0, 0, 1280, 480, displayId = 2)

        assertTrue(mgr.focusOtherPane())

        coVerify(exactly = 0) { helper.setTaskBounds(any(), any(), any(), any(), any()) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
        assertJournalHas(journal, "not freeform on display 0")
    }

    // ── Mode wiring: the raise uses the session pane type ─────────────────────

    @Test fun `TAP_FOCUS session raises with STANDARD on unknown firmware`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = startOk(
            startSession(helper, FocusSessionConfig(prefs = FocusPrefs(mode = SplitPaneMode.TAP_FOCUS))),
        )
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.narrow", 0, HelperBinderProtocol.PANE_TYPE_STANDARD) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
    }

    @Test fun `RAISE_OTHER session raises with RECENTS on known-good firmware`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val mgr = startOk(
            startSession(
                helper,
                FocusSessionConfig(
                    prefs = FocusPrefs(mode = SplitPaneMode.RAISE_OTHER),
                    policy = PaneTypePolicy(FOCUS_KNOWN_GOOD),
                ),
            ),
        )
        coEvery { helper.getTopTaskPackage() } returnsMany listOf("pkg.wide", "pkg.narrow")
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED

        assertTrue(mgr.focusOtherPane())

        coVerify { helper.raiseFreeformTaskDetailed("pkg.narrow", 0, HelperBinderProtocol.PANE_TYPE_RECENTS) }
        coVerify(exactly = 2) { helper.getTopTaskPackage() }
    }
}
