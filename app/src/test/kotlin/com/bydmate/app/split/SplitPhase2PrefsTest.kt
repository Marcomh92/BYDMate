package com.bydmate.app.split

import android.content.Context
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase-2 preference and session-pair contract: narrow-side round-trip (real prefs), menu-pair
 * honouring and geometry, plus session-only swap/mirror with the session pair dropped at
 * teardown and dormancy.
 *
 * Split out of SplitPhase2ContractTest (detekt LargeClass); bodies unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPhase2PrefsTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    // ── narrow-side preference ────────────────────────────────────────────────

    @Test fun `narrow side round-trips and survives clearMenuPair`() {
        val store = mutableMapOf<String, Any?>()
        fun newProcess(): SplitPreferencesImpl {
            val ctx = mockk<Context>()
            every { ctx.getSharedPreferences(SplitPreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE) } returns
                fakeSplitSharedPrefs(store)
            return SplitPreferencesImpl(ctx)
        }

        val prefs = newProcess()
        prefs.saveMenuPair(SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT))
        prefs.setNarrowSide(SplitSide.LEFT)

        // A fresh process (same store) sees the persisted side on every read path...
        val reloaded = newProcess()
        assertEquals(SplitSide.LEFT, reloaded.getNarrowSide())
        assertEquals(SplitSide.LEFT, reloaded.getMenuPair()?.narrowSide)
        assertEquals(SplitSide.LEFT, reloaded.getLastPair()?.narrowSide)
        // ...and clearing the menu pair keeps the side key.
        reloaded.clearMenuPair()
        assertEquals(SplitSide.LEFT, newProcess().getNarrowSide())
    }

    @Test fun `saveLastPair persists the pair's own side when no menu pair exists`() {
        // Pins the fake against SplitPreferencesImpl.saveLastPair/writeMenuPair: a first
        // start carrying LEFT must read back LEFT, not the standalone side default.
        val prefs = Phase2FakePrefs()
        val left = SplitPair("pkg.narrow", "pkg.wide", SplitSide.LEFT)
        prefs.saveLastPair(left)

        assertEquals(left, prefs.getLastPair())
        assertEquals(SplitSide.LEFT, prefs.getMenuPair()?.narrowSide)
        assertEquals(SplitSide.LEFT, prefs.getNarrowSide())
    }

    @Test fun `onAppPicked assembles the pair on the configured narrow side`() {
        val logic = SplitMenuLogic()
        logic.showFirstPairPicker()
        logic.onAppPicked("com.wide.app") // step1 → step2
        val cmd = logic.onAppPicked("com.narrow.app", SplitSide.LEFT)

        assertEquals(
            MenuCmd.StartSplit(
                SplitPair(
                    narrowPkg = "com.narrow.app",
                    widePkg = "com.wide.app",
                    narrowSide = SplitSide.LEFT,
                ),
            ),
            cmd,
        )
    }

    @Test fun `a start with the narrow side on the left launches the panes with left geometry`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        // Cold start so the daemon receives the bounds: absent tasks, then the launched ones.
        val (wideL, narrowL) = boundsFor(SplitSide.LEFT)
        helper.phase2StubLaunch("pkg.wide", "pkg.narrow")
        coEvery { helper.getTaskState("pkg.wide") } returnsMany listOf(
            phase2Dead(),
            phase2Dead(),
            SplitTaskState(20, 5, wideL.left, wideL.top, wideL.right, wideL.bottom),
        )
        coEvery { helper.getTaskState("pkg.narrow") } returnsMany listOf(
            phase2Dead(),
            phase2Dead(),
            SplitTaskState(21, 5, narrowL.left, narrowL.top, narrowL.right, narrowL.bottom),
        )
        // The configured pair names RIGHT, but the persisted side is LEFT: the pair the
        // session launches must carry the side, and the daemon must get left geometry.
        val prefs = Phase2FakePrefs()
        prefs.saveMenuPair(SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT))
        prefs.setNarrowSide(SplitSide.LEFT)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )

        assertEquals(SplitStartResult.OK, mgr.startLastPair())

        val active = mgr.state.value as? SplitSessionState.Active
        assertEquals(SplitSide.LEFT, active?.pair?.narrowSide)
        coVerify {
            helper.launchFreeformTracked(
                "pkg.narrow", 0, narrowL.left, narrowL.top, narrowL.right, narrowL.bottom, any(),
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
        coVerify {
            helper.launchFreeformTracked(
                "pkg.wide", 0, wideL.left, wideL.top, wideL.right, wideL.bottom, any(),
                HelperBinderProtocol.LAUNCH_FLAG_ATOMIC_BOUNDS,
            )
        }
    }

    // ── session-only swap/mirror ──────────────────────────────────────────────

    @Test fun `swapApps does not change the configured pair`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val prefs = Phase2FakePrefs()
        val configured = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        prefs.saveMenuPair(configured)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )
        mgr.startLastPair()

        mgr.swapApps()

        // The live session carries the swapped sides...
        val active = mgr.state.value as? SplitSessionState.Active
        assertEquals("pkg.wide", active?.pair?.narrowPkg)
        // ...but the configured pair is untouched: the next fresh start reverts to Settings.
        assertEquals(configured, prefs.getLastPair())
        assertEquals(configured, prefs.getMenuPair())
    }

    @Test fun `mirror does not change the configured pair`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val prefs = Phase2FakePrefs()
        val configured = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        prefs.saveMenuPair(configured)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )
        mgr.startLastPair()

        assertEquals(null, mgr.mirror())

        assertEquals(SplitSide.LEFT, (mgr.state.value as? SplitSessionState.Active)?.pair?.narrowSide)
        assertEquals(configured, prefs.getLastPair())
    }

    @Test fun `teardown drops the session pair so the next start uses the menu pair`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val prefs = Phase2FakePrefs()
        val configured = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        prefs.saveMenuPair(configured)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )
        mgr.startLastPair()
        mgr.swapApps()
        assertEquals("session pair must be set while the swapped session is live", true, prefs.getSessionPair() != null)

        mgr.exit()

        // The session pair is dropped at teardown; the configured menu pair survives.
        assertEquals(null, prefs.getSessionPair())
        assertEquals(configured, prefs.getLastPair())
        // And the next start opens the configured order, not the swapped one.
        assertEquals(SplitStartResult.OK, mgr.startLastPair())
        assertEquals(configured, (mgr.state.value as? SplitSessionState.Active)?.pair)
    }

    @Test fun `dormancy drops the session pair and restore brings the dormant pair back`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        val (wide, _) = boundsFor(SplitSide.RIGHT)
        val prefs = Phase2FakePrefs()
        val configured = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        prefs.saveMenuPair(configured)
        val mgr = SplitSessionManager(
            helper, prefs, Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
        )
        mgr.startLastPair()

        phase2ParkDormantNarrow(mgr, helper, wide)

        // The session identity travels in the Dormant state, not in prefs.
        assertEquals(null, prefs.getSessionPair())
        assertEquals(configured, prefs.getLastPair())

        helper.phase2HealthyStartStubs()
        assertEquals(SplitStartResult.OK, mgr.restoreSplit())
        assertEquals(pair, prefs.getSessionPair())
        assertEquals(SplitSessionState.Active(pair, 11, 10), mgr.state.value)
    }
}
