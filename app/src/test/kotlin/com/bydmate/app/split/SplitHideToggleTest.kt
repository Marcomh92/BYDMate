package com.bydmate.app.split

import com.bydmate.app.BuildConfig
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.RaiseOutcome
import com.bydmate.app.data.vehicle.SplitTaskState
import com.bydmate.app.data.vehicle.TopTaskInfo
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the split key and the hide action leave on screen: where [SplitSessionManager.exit] takes
 * the driver, and when [SplitSessionManager.toggleByUser] shows a live split instead of hiding it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitHideToggleTest {

    private val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
    private val ourPackage = BuildConfig.APPLICATION_ID

    private fun top(pkg: String, taskId: Int, mode: Int = 1) = TopTaskInfo(pkg, taskId, mode, 1, 0)

    private fun preTask(taskId: Int, mode: Int = 1, displayId: Int = 0) =
        SplitTaskState(taskId, mode, 0, 0, 1920, 1080, displayId)

    /** The live screen the mocked daemon reports. */
    private class Screen(helper: HelperClient) {
        private val bounds = boundsFor(SplitSide.RIGHT)
        var narrow = bounds.second.let { SplitTaskState(11, 5, it.left, it.top, it.right, it.bottom) }
        var wide = bounds.first.let { SplitTaskState(10, 5, it.left, it.top, it.right, it.bottom) }
        var top: TopTaskInfo? = null

        init {
            helper.phase2HealthyStartStubs()
            coEvery { helper.getTaskState("pkg.narrow") } answers { narrow }
            coEvery { helper.getTaskState("pkg.wide") } answers { wide }
            coEvery { helper.getTopTask() } answers { top }
        }
    }

    // ── where hiding the split goes ───────────────────────────────────────────

    /** Starts over [topAtStart], exits, and returns the daemon for verification. */
    private suspend fun TestScope.hideAfterStartOver(
        topAtStart: TopTaskInfo?,
        preState: SplitTaskState? = null,
        focusOk: Boolean = true,
        launchOk: Boolean = true,
    ): HelperClient {
        val helper = mockk<HelperClient>(relaxed = true)
        val screen = Screen(helper)
        screen.top = topAtStart
        coEvery { helper.getTaskState("com.pre.app") } returns preState
        coEvery { helper.setFocusedTask(any()) } returns focusOk
        coEvery { helper.launchApp(any()) } returns launchOk
        coEvery { helper.pressHome() } returns true
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
        )
        mgr.start(pair)
        clearMocks(helper, answers = false)
        mgr.exit()
        assertEquals(SplitSessionState.Idle, mgr.state.value)
        return helper
    }

    private fun assertWentHomeWithoutRaising(helper: HelperClient) {
        coVerify(exactly = 1) { helper.pressHome() }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        coVerify(exactly = 0) { helper.launchApp(any()) }
    }

    @Test fun `hide goes home when a pane app was in front before the split`() = runTest {
        assertWentHomeWithoutRaising(hideAfterStartOver(top("pkg.wide", 10)))
    }

    @Test fun `hide goes home when a floating window was on top before the split`() = runTest {
        assertWentHomeWithoutRaising(
            hideAfterStartOver(top("com.pre.app", 77, mode = 5), preState = preTask(77)),
        )
    }

    @Test fun `hide goes home when a pinned window was on top before the split`() = runTest {
        assertWentHomeWithoutRaising(
            hideAfterStartOver(top("com.pre.app", 77, mode = 2), preState = preTask(77)),
        )
    }

    @Test fun `hide goes home when the pre-split task has moved to another display`() = runTest {
        assertWentHomeWithoutRaising(
            hideAfterStartOver(top("com.pre.app", 77), preState = preTask(77, displayId = 2)),
        )
    }

    @Test fun `hide goes home when the pre-split task cannot be read`() = runTest {
        assertWentHomeWithoutRaising(hideAfterStartOver(top("com.pre.app", 77), preState = null))
    }

    @Test fun `hide goes home when neither focus nor launch raises the pre-split app`() = runTest {
        val helper = hideAfterStartOver(
            top("com.pre.app", 77), preState = preTask(77), focusOk = false, launchOk = false,
        )

        coVerify(exactly = 1) { helper.setFocusedTask(77) }
        coVerify(exactly = 1) { helper.launchApp("com.pre.app") }
        coVerify(exactly = 1) { helper.pressHome() }
    }

    @Test fun `hide launches the pre-split app when its task is gone`() = runTest {
        val helper = hideAfterStartOver(top("com.pre.app", 77), preState = phase2Dead())

        coVerify(exactly = 1) { helper.launchApp("com.pre.app") }
        coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        coVerify(exactly = 0) { helper.pressHome() }
    }

    @Test fun `hide focuses the task id the pre-split app has now, not the captured one`() = runTest {
        val helper = hideAfterStartOver(top("com.pre.app", 77), preState = preTask(88))

        coVerify(exactly = 1) { helper.setFocusedTask(88) }
        coVerify(exactly = 0) { helper.setFocusedTask(77) }
        coVerify(exactly = 0) { helper.pressHome() }
    }

    @Test fun `hide goes home when the pre-split app was moved into a pane during the session`() =
        runTest {
            val helper = mockk<HelperClient>(relaxed = true)
            val screen = Screen(helper)
            screen.top = top("com.pre.app", 77)
            val (_, narrow) = boundsFor(SplitSide.RIGHT)
            helper.phase2StubLaunch("com.pre.app")
            helper.phase2StubTask("com.pre.app", 77, 5, narrow)
            coEvery { helper.pressHome() } returns true
            val mgr = SplitSessionManager(
                helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 60_000,
            )
            mgr.start(pair)
            mgr.changeApp(Pane.NARROW, "com.pre.app")
            assertEquals(
                "com.pre.app",
                (mgr.state.value as SplitSessionState.Active).pair.narrowPkg,
            )
            clearMocks(helper, answers = false)

            mgr.exit()

            coVerify(exactly = 1) { helper.pressHome() }
            coVerify(exactly = 0) { helper.setFocusedTask(any()) }
        }

    @Test fun `a new session does not inherit the target of a session that ended without a hide`() =
        runTest {
            val helper = mockk<HelperClient>(relaxed = true)
            val screen = Screen(helper)
            screen.top = top("com.pre.app", 77)
            coEvery { helper.getTaskState("com.pre.app") } returns preTask(77)
            coEvery { helper.pressHome() } returns true
            val mgr = SplitSessionManager(
                helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope, tickDelayMs = 100,
            )
            mgr.start(pair)
            // The head unit's own split takes over: the session ends and nothing is restored.
            val freeform = screen.narrow
            screen.narrow = freeform.copy(windowingMode = 3)
            advanceTimeBy(250)
            runCurrent()
            assertEquals(SplitSessionState.Idle, mgr.state.value)

            screen.narrow = freeform
            screen.top = null // the top task cannot be read at the second start
            mgr.start(pair)
            clearMocks(helper, answers = false)
            mgr.exit()

            coVerify(exactly = 0) { helper.setFocusedTask(77) }
            coVerify(exactly = 1) { helper.pressHome() }
        }

    // ── the split key on a live session ───────────────────────────────────────

    /**
     * Starts a split, applies [cover] to the screen and presses the key in the same millisecond
     * (inside the double-tap window). Asserts the split is restored, not exited, and that exactly
     * one watchdog ticks afterwards.
     */
    private suspend fun TestScope.assertPressRestores(
        ownUi: Boolean = false,
        cover: (Screen, HelperClient) -> Unit,
    ): HelperClient {
        val helper = mockk<HelperClient>(relaxed = true)
        val screen = Screen(helper)
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 100, nowMs = { 0L }, ownUiInFront = { ownUi },
        )
        val events = mutableListOf<SplitEvent>()
        val collector = backgroundScope.launch { mgr.events.collect { events += it } }
        runCurrent()
        mgr.start(pair)
        cover(screen, helper)
        clearMocks(helper, answers = false)

        assertEquals(SplitToggleResult.Start(SplitStartResult.OK), mgr.toggleByUser())
        runCurrent()

        assertTrue(mgr.state.value is SplitSessionState.Active)
        assertTrue(events.any { it is SplitEvent.SessionDormant })
        assertFalse(events.any { it is SplitEvent.SessionEnded })
        coVerify(exactly = 0) { helper.pressHome() }
        coVerify(exactly = 0) { helper.forceStop(any()) }
        collector.cancel()
        return helper
    }

    /** One watchdog reads the narrow pane once per 100 ms tick. */
    private fun TestScope.assertOneWatchdog(helper: HelperClient) {
        clearMocks(helper, answers = false)
        advanceTimeBy(1_000)
        runCurrent()
        coVerify(exactly = 10) { helper.getTaskState("pkg.narrow") }
    }

    @Test fun `key press restores a split covered by a foreign fullscreen app`() = runTest {
        var covered: Screen? = null
        val helper = assertPressRestores { screen, _ ->
            screen.top = top("com.foreign.app", 99)
            covered = screen
        }
        covered!!.top = top("pkg.narrow", 11, mode = 5)

        assertOneWatchdog(helper)
    }

    @Test fun `key press restores a split with a maximised pane`() = runTest {
        val helper = assertPressRestores { screen, helper ->
            val freeform = screen.narrow
            screen.narrow = freeform.copy(windowingMode = 1)
            coEvery { helper.setTaskWindowingMode(11, 5, any()) } answers {
                screen.narrow = freeform
                true
            }
        }

        assertOneWatchdog(helper)
    }

    @Test fun `key press restores a split with a pinned pane by raising it, not flipping it`() = runTest {
        val helper = assertPressRestores { screen, helper ->
            val freeform = screen.narrow
            screen.narrow = freeform.copy(windowingMode = 2)
            coEvery { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) } answers {
                screen.narrow = freeform
                RaiseOutcome.RAISED
            }
        }

        coVerify(exactly = 0) { helper.setTaskWindowingMode(any(), any(), any()) }
        assertOneWatchdog(helper)
    }

    @Test fun `key press restores a split hidden behind a BYDMate screen`() = runTest {
        val helper = assertPressRestores(ownUi = true) { screen, _ -> screen.top = top(ourPackage, 50) }

        assertOneWatchdog(helper)
    }

    @Test fun `key press exits when BYDMate is resumed but a pane is the top task`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val screen = Screen(helper)
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow }, ownUiInFront = { true },
        )
        mgr.start(pair)
        screen.top = top("pkg.narrow", 11, mode = 5)
        fakeNow = 5_000L

        assertEquals(SplitToggleResult.Exited, mgr.toggleByUser())
        assertEquals(SplitSessionState.Idle, mgr.state.value)
    }

    @Test fun `the double-tap window ends 500 ms after the start`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        Screen(helper)
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 60_000, nowMs = { fakeNow },
        )
        mgr.start(pair)

        fakeNow = 499L
        assertEquals(SplitToggleResult.Suppressed, mgr.toggleByUser())
        fakeNow = 500L
        assertEquals(SplitToggleResult.Exited, mgr.toggleByUser())
    }

    @Test fun `a press made while a pinned pane is being re-placed keeps the split`() = runTest {
        val helper = mockk<HelperClient>(relaxed = true)
        val screen = Screen(helper)
        var fakeNow = 0L
        val mgr = SplitSessionManager(
            helper, Phase2FakePrefs(), Phase2FakeBackdrop(), backgroundScope,
            tickDelayMs = 100, nowMs = { fakeNow },
        )
        mgr.start(pair)
        val freeform = screen.narrow
        val gate = CompletableDeferred<Unit>()
        coEvery { helper.raiseFreeformTaskDetailed("pkg.narrow", any(), any()) } coAnswers {
            gate.await()
            screen.narrow = freeform
            RaiseOutcome.RAISED
        }
        screen.top = top("pkg.wide", 10, mode = 5)
        screen.narrow = freeform.copy(windowingMode = 2)
        fakeNow = 5_000L
        advanceTimeBy(250) // the second pinned tick parks inside the raise
        runCurrent()

        val press = async { mgr.toggleByUser() }
        runCurrent()
        assertFalse("the press must wait for the re-place", press.isCompleted)
        fakeNow = 5_300L
        gate.complete(Unit)
        runCurrent()

        assertEquals(SplitToggleResult.Start(SplitStartResult.OK), press.await())
        assertTrue(mgr.state.value is SplitSessionState.Active)

        // A later press is a normal hide again.
        fakeNow = 9_000L
        assertEquals(SplitToggleResult.Exited, mgr.toggleByUser())
    }
}
