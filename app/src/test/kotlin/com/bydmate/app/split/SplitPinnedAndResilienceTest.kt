package com.bydmate.app.split

import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.Split37Root
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.data.vehicle.TopTaskInfo
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watchdog's picture-in-picture handling, its survival of a failing tick, and the settle poll. */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitPinnedAndResilienceTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    private val bounds = boundsFor(SplitSide.RIGHT)
    private val narrowFree = bounds.second.let { SplitTaskState(11, 5, it.left, it.top, it.right, it.bottom) }
    private val wideFree = bounds.first.let { SplitTaskState(10, 5, it.left, it.top, it.right, it.bottom) }

    private var narrow = narrowFree
    private var wide = wideFree
    private var top: TopTaskInfo? = TopTaskInfo("pkg.wide", 10, 5, 1, 0)
    private var ownUi = false

    private fun helperMock(): HelperClient {
        val helper = mockk<HelperClient>(relaxed = true)
        helper.phase2HealthyStartStubs()
        coEvery { helper.getTaskState("pkg.narrow") } answers { narrow }
        coEvery { helper.getTaskState("pkg.wide") } answers { wide }
        coEvery { helper.getTopTask() } answers { top }
        return helper
    }

    private suspend fun TestScope.startedManager(helper: HelperClient): SplitSessionManager {
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 100, ownUiInFront = { ownUi },
        )
        mgr.start(pair)
        clearMocks(helper, answers = false)
        return mgr
    }

    private fun TestScope.tickFor(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    // ── picture-in-picture ────────────────────────────────────────────────────

    @Test fun `a pinned pane is re-placed on its second tick and adopts the new task id`() = runTest {
        val helper = helperMock()
        val mgr = startedManager(helper)
        coEvery { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) } answers {
            narrow = narrowFree.copy(taskId = 31)
            RaiseOutcome.RAISED
        }
        narrow = narrowFree.copy(windowingMode = 2)

        tickFor(150)
        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }
        tickFor(100)

        coVerify(exactly = 1) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
        val b = bounds.second
        coVerify { helper.setTaskBounds(31, b.left, b.top, b.right, b.bottom) }
        assertEquals(31, (mgr.state.value as SplitSessionState.Active).narrowTaskId)
    }

    @Test fun `a pane that stays pinned gets two attempts, no kill, and a fresh budget once freeform`() =
        runTest {
            val helper = helperMock()
            val mgr = startedManager(helper)
            coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.REFUSED
            narrow = narrowFree.copy(windowingMode = 2)

            tickFor(3_000)

            coVerify(exactly = 2) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
            coVerify(exactly = 0) { helper.forceStop(any()) }
            coVerify(exactly = 0) {
                helper.launchFreeformTracked(any(), any(), any(), any(), any(), any(), any(), any())
            }
            assertTrue(mgr.state.value is SplitSessionState.Active)

            narrow = narrowFree
            tickFor(200)
            narrow = narrowFree.copy(windowingMode = 2)
            tickFor(3_000)

            coVerify(exactly = 4) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
        }

    @Test fun `our own UI holds back the re-place without spending an attempt`() = runTest {
        val helper = helperMock()
        val mgr = startedManager(helper)
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.REFUSED
        ownUi = true
        narrow = narrowFree.copy(windowingMode = 2)

        tickFor(2_000)
        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }

        ownUi = false
        tickFor(3_000)

        coVerify(exactly = 2) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
        assertTrue(mgr.state.value is SplitSessionState.Active)
    }

    @Test fun `a foreign fullscreen app in front holds back the re-place`() = runTest {
        val helper = helperMock()
        startedManager(helper)
        coEvery { helper.raiseFreeformTaskDetailed(any(), any(), any()) } returns RaiseOutcome.REFUSED
        // Both panes pinned: the covered rule needs a freeform pane, so only the pinned watch acts.
        narrow = narrowFree.copy(windowingMode = 2)
        wide = wideFree.copy(windowingMode = 2)
        top = TopTaskInfo("com.foreign.app", 99, 1, 1, 0)

        tickFor(2_000)
        coVerify(exactly = 0) { helper.raiseFreeformTaskDetailed(any(), any(), any()) }

        top = TopTaskInfo("pkg.wide", 10, 5, 1, 0)
        tickFor(3_000)

        coVerify(exactly = 2) { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) }
    }

    // ── a throwing tick ───────────────────────────────────────────────────────

    @Test fun `the freeform watchdog keeps ticking after a tick throws`() = runTest {
        val helper = helperMock()
        val mgr = startedManager(helper)
        var failures = 0
        coEvery { helper.getTaskState("pkg.narrow") } answers {
            if (failures == 0) {
                failures++
                error("binder died")
            }
            narrow
        }

        tickFor(100)
        assertEquals(1, failures)
        narrow = narrowFree.copy(windowingMode = 1)
        tickFor(200)

        assertTrue(mgr.state.value is SplitSessionState.Dormant)
    }

    @Test fun `the native-pane watchdog keeps ticking after a tick throws`() = runTest {
        val narrowRoot = Split37Root(101, 18, 84, 642, 984)
        val wideRoot = Split37Root(102, 660, 84, 1902, 984)
        fun session(narrowTaskId: Int) =
            Split37Engine.Session(pair, narrowTaskId, 10, narrowRoot, wideRoot, 100)
        val engine = mockk<Split37Engine>()
        every { engine.isApplicable() } returns true
        coEvery { engine.place(pair) } returns Split37Engine.PlaceOutcome.Placed(session(11))
        var ticks = 0
        coEvery { engine.tick(any()) } answers {
            if (ticks++ == 0) error("binder died")
            Split37Engine.TickOutcome(
                false, Split37Engine.PaneState.IN_PANE, Split37Engine.PaneState.IN_PANE,
                session(31), false,
            )
        }
        val mgr = SplitSessionManager(
            mockk(relaxed = true), Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 100, split37 = engine,
        )
        mgr.start(pair)

        tickFor(250)

        assertEquals(31, (mgr.state.value as SplitSessionState.Active).narrowTaskId)
    }

    // ── settle poll ───────────────────────────────────────────────────────────

    @Test fun `a mode flip that lands on a later read does not force-stop the app`() = runTest {
        val helper = helperMock()
        val full = SplitTaskState(11, 1, 0, 0, 1920, 1080)
        coEvery { helper.getTaskState("pkg.narrow") } returnsMany listOf(full, full, full, narrowFree)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )

        assertEquals(SplitStartResult.OK, mgr.start(pair))

        coVerify(exactly = 1) { helper.setTaskWindowingMode(11, 5, any()) }
        coVerify(exactly = 0) { helper.forceStop(any()) }
    }
}
