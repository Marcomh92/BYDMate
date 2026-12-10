package com.bydmate.app.split

import com.bydmate.app.data.vehicle.FreeformLaunchOutcome
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class ModeResolutionPrefs(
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

private class ModeResolutionBackdrop : SplitBackdrop {
    var shown = false
    override suspend fun show(): Boolean { shown = true; return true }
    override fun hide() { shown = false }
}

private class ListSplitJournal : SplitJournal {
    val lines = mutableListOf<String>()
    override fun append(payload: String) { lines += payload }
    override fun read(): List<String> = lines.toList()
}

private fun HelperClient.stubModeLaunch(vararg pkgs: String) {
    coEvery { forceStop(any()) } returns true
    pkgs.forEach { pkg ->
        // Phase 3: the split caller goes through the tracked variant. The stub reports
        // taskId 0 (old-daemon shape), so the placement falls back to the confirming poll
        // the task stubs satisfy.
        coEvery {
            launchFreeformTracked(pkg, any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(FreeformLaunchResult.OK)
    }
}

private fun HelperClient.stubModeTask(pkg: String, taskId: Int, b: SplitBounds) {
    coEvery { getTaskState(pkg) } returns SplitTaskState(taskId, 5, b.left, b.top, b.right, b.bottom)
}

private const val RESOLUTION_KNOWN_GOOD = "BYD/Leopard3/eng.build.20260106:12/user/release-keys"
private const val RESOLUTION_UNKNOWN = "BYD/SongL/eng.build.20260320:12/user/release-keys"

/**
 * U1 split-interaction change: the session resolves the pane activityType from the selected
 * [SplitPaneMode] at every start — AUTO keeps the [PaneTypePolicy] result, TAP_FOCUS forces
 * STANDARD, RAISE_OTHER forces RECENTS — and journals the choice.
 *
 * Seam: [HelperClient.launchFreeformTracked]'s activityType argument plus the session journal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPaneModeResolutionTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)

    private suspend fun TestScope.startWith(
        helper: HelperClient,
        prefs: ModeResolutionPrefs,
        journal: ListSplitJournal,
        policy: PaneTypePolicy,
    ): SplitSessionManager {
        // The expected geometry comes from the prefs the manager will read, coerced the same
        // way production coerces it ([junctionXFor]): one source of truth.
        val expectedFraction =
            prefs.getNarrowFraction().coerceIn(MIN_NARROW_FRACTION, MAX_NARROW_FRACTION)
        val (wide, narrow) = boundsFor(pair.narrowSide, expectedFraction)
        helper.stubModeLaunch("pkg.wide", "pkg.narrow")
        helper.stubModeTask("pkg.wide", taskId = 10, wide)
        helper.stubModeTask("pkg.narrow", taskId = 11, narrow)
        val mgr = SplitSessionManager(
            helper, prefs, ModeResolutionBackdrop(), backgroundScope,
            tickDelayMs = 60_000, journal = journal, paneTypePolicy = policy,
        )
        assertEquals(SplitStartResult.OK, mgr.start(pair))
        return mgr
    }

    // ── AUTO keeps the firmware policy ────────────────────────────────────────

    @Test fun `AUTO on known-good firmware launches STANDARD panes`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        startWith(helper, ModeResolutionPrefs(SplitPaneMode.AUTO), journal, PaneTypePolicy(RESOLUTION_KNOWN_GOOD))

        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        assertTrue(journal.lines.any { it.contains("mode=AUTO") && it.contains("standard(known-good)") })
    }

    @Test fun `AUTO on unknown firmware launches RECENTS panes`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        startWith(helper, ModeResolutionPrefs(SplitPaneMode.AUTO), journal, PaneTypePolicy(RESOLUTION_UNKNOWN))

        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_RECENTS,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_RECENTS,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        assertTrue(journal.lines.any { it.contains("mode=AUTO") && it.contains("recents(fallback)") })
    }

    // ── User-selected modes override the policy ───────────────────────────────

    @Test fun `TAP_FOCUS forces STANDARD even on unknown firmware`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        startWith(helper, ModeResolutionPrefs(SplitPaneMode.TAP_FOCUS), journal, PaneTypePolicy(RESOLUTION_UNKNOWN))

        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_STANDARD,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        assertTrue(journal.lines.any { it.contains("mode=TAP_FOCUS") && it.contains("standard(selected)") })
    }

    @Test fun `RAISE_OTHER forces RECENTS even on known-good firmware`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        startWith(helper, ModeResolutionPrefs(SplitPaneMode.RAISE_OTHER), journal, PaneTypePolicy(RESOLUTION_KNOWN_GOOD))

        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_RECENTS,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", any(), any(), any(), any(), any(), HelperBinderProtocol.PANE_TYPE_RECENTS,
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        assertTrue(journal.lines.any { it.contains("mode=RAISE_OTHER") && it.contains("recents(selected)") })
    }

    // ── Fraction flows into the session ───────────────────────────────────────

    @Test fun `selected fraction lands in Active state launch bounds and journal`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        val prefs = ModeResolutionPrefs(SplitPaneMode.AUTO, fraction = 0.5f)
        val mgr = startWith(helper, prefs, journal, PaneTypePolicy(RESOLUTION_UNKNOWN))

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(0.5f, active.narrowFraction, 0.0f)
        // Half split: wide [0,84,960,990], narrow [960,84,1920,990].
        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", any(), 0, 84, 960, 990, any(),
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", any(), 960, 84, 1920, 990, any(),
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        assertTrue(journal.lines.any { it.contains("fraction=0.5") })
    }

    @Test fun `an out-of-range stored fraction is coerced before the session records it`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        val prefs = ModeResolutionPrefs(SplitPaneMode.AUTO, fraction = 0.95f)
        val mgr = startWith(helper, prefs, journal, PaneTypePolicy(RESOLUTION_UNKNOWN))

        val active = mgr.state.value as SplitSessionState.Active
        assertEquals(MAX_NARROW_FRACTION, active.narrowFraction, 0.0f)
    }

    // ── Re-resolution: the mode is read at every start ─────────────────────────

    @Test fun `a second start resolves the changed mode`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val journal = ListSplitJournal()
        val prefs = ModeResolutionPrefs(SplitPaneMode.AUTO)
        val mgr = startWith(helper, prefs, journal, PaneTypePolicy(RESOLUTION_KNOWN_GOOD))
        // Known-good firmware + AUTO launched STANDARD; flip to the safe mode and start a
        // different pair (a same-pair restart inside the double-tap window is suppressed
        // without launching — see `withinDoubleTapWindow`). The running session exits
        // implicitly and the new session must resolve the current mode.
        prefs.mode = SplitPaneMode.RAISE_OTHER
        val pair2 = SplitPair("pkg.narrow2", "pkg.wide2", SplitSide.RIGHT)
        val (wide2, narrow2) = boundsFor(pair2.narrowSide)
        helper.stubModeLaunch("pkg.wide2", "pkg.narrow2")
        helper.stubModeTask("pkg.wide2", taskId = 20, wide2)
        helper.stubModeTask("pkg.narrow2", taskId = 21, narrow2)
        assertEquals(SplitStartResult.OK, mgr.start(pair2))

        // RECENTS never appeared in the first start, so it proves the second start
        // re-resolved the mode instead of reusing the first session's pane type.
        coVerify(atLeast = 1) {
            helper.launchFreeformTracked(
                any(), any(), any(), any(), any(), any(),
                HelperBinderProtocol.PANE_TYPE_RECENTS, any(),
            )
        }
        assertTrue(journal.lines.any { it.contains("mode=RAISE_OTHER") && it.contains("recents(selected)") })
    }
}
