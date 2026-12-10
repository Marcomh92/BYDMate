package com.bydmate.app.split

import com.bydmate.app.data.vehicle.FreeformLaunchOutcome
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.SplitTaskState
import io.mockk.coEvery
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue

// ─── Shared phase-2 fakes (internal; the other split test files keep their own copies) ──

/** Session-aware fake: mirrors SplitPreferencesImpl's menu-pair + in-memory session-pair split. */
internal class Phase2FakePrefs : SplitPreferences {
    private var menuPair: SplitPair? = null
    private var sessionPair: SplitPair? = null
    private var narrowSide = SplitSide.RIGHT
    var storedNarrowFraction = DEFAULT_NARROW_FRACTION
    private var featureEnabled = true
    override fun getLastPair(): SplitPair? = sessionPair ?: menuPair?.copy(narrowSide = narrowSide)
    override fun saveLastPair(pair: SplitPair) {
        sessionPair = pair
        // Mirrors SplitPreferencesImpl.saveLastPair: a first start also persists the pair
        // (including its side) as the menu pair when no menu pair exists yet.
        if (menuPair == null) {
            menuPair = pair
            narrowSide = pair.narrowSide
        }
    }
    override fun clearLastPair() { menuPair = null; sessionPair = null }
    override fun getMenuPair(): SplitPair? = menuPair
    override fun saveMenuPair(pair: SplitPair) {
        // Mirrors writeMenuPair: the menu pick carries its own side.
        sessionPair = null
        menuPair = pair
        narrowSide = pair.narrowSide
    }
    override fun clearMenuPair() { sessionPair = null; menuPair = null }
    override fun getSessionPair(): SplitPair? = sessionPair
    override fun clearSessionPair() { sessionPair = null }
    override fun getNarrowSide(): SplitSide = narrowSide
    override fun setNarrowSide(side: SplitSide) { narrowSide = side }
    override fun getNarrowFraction(): Float = storedNarrowFraction
    override fun setNarrowFraction(fraction: Float) { storedNarrowFraction = fraction }
    override fun isFeatureEnabled(): Boolean = featureEnabled
    override fun setFeatureEnabled(enabled: Boolean) { featureEnabled = enabled }
}

internal class Phase2FakeBackdrop : SplitBackdrop {
    var shown = false
    override suspend fun show(): Boolean { shown = true; return true }
    override fun hide() { shown = false }
}

/** Backdrop whose show() suspends while armed — parks one start on the manager mutex. */
internal class Phase2GateBackdrop : SplitBackdrop {
    var shown = false
    private var armed = false
    private val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
    /** Arm the gate so the next show() parks until release(); earlier shows complete at once. */
    fun arm() { armed = true }
    fun release(result: Boolean = true) { gate.complete(result) }
    override suspend fun show(): Boolean {
        shown = true
        if (!armed) return true
        armed = false
        return gate.await()
    }
    override fun hide() { shown = false }
}

internal class Phase2Journal : SplitJournal {
    val lines = mutableListOf<String>()
    override fun append(payload: String) { lines += payload }
    override fun read(): List<String> = lines
}

/** HelperClient stub that accepts a package and returns a happy-path task state. */
internal fun HelperClient.phase2StubTask(pkg: String, taskId: Int, mode: Int, b: SplitBounds) {
    coEvery { getTaskState(pkg) } returns SplitTaskState(taskId, mode, b.left, b.top, b.right, b.bottom)
}

internal fun HelperClient.phase2StubLaunch(
    vararg pkgs: String,
    result: FreeformLaunchResult = FreeformLaunchResult.OK,
) {
    coEvery { forceStop(any()) } returns true
    pkgs.forEach { pkg ->
        // Phase 3: the split caller goes through the tracked variant (atomic-bounds flags,
        // daemon reports the placed task id). The stub reports taskId 0 (old-daemon shape),
        // so each placement falls back to the confirming poll its task stubs satisfy.
        coEvery {
            launchFreeformTracked(pkg, any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchOutcome(result)
    }
}

internal fun phase2Dead() = SplitTaskState(-1, 0, 0, 0, 0, 0)

/** Starts a session on live-freeform panes via the raise path (no launch, no force-stop). */
internal fun HelperClient.phase2HealthyStartStubs() {
    val (wide, narrow) = boundsFor(SplitSide.RIGHT)
    phase2StubLaunch("pkg.wide", "pkg.narrow")
    phase2StubTask("pkg.wide", 10, 5, wide)
    phase2StubTask("pkg.narrow", 11, 5, narrow)
    coEvery { raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.RAISED
}

/** Parks the session dormant via a MAXIMIZED tick on the narrow pane. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.phase2ParkDormantNarrow(
    mgr: SplitSessionManager,
    helper: HelperClient,
    wide: SplitBounds,
) {
    coEvery { helper.getTaskState("pkg.narrow") } returns
        SplitTaskState(11, 1, 0, 0, 1920, 1080)
    helper.phase2StubTask("pkg.wide", 10, 5, wide)
    advanceTimeBy(150)
    runCurrent()
    assertTrue(
        "MAXIMIZED tick must park the session dormant",
        mgr.state.value is SplitSessionState.Dormant,
    )
}
