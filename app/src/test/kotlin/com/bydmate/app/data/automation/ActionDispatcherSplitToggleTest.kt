package com.bydmate.app.data.automation

import android.app.NotificationManager
import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitSide
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.split.SplitToggleResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dispatcher routing for the payload-less split kinds (W6-F5):
 *  - "split_screen_close"  — always ends the session, idempotent when idle
 *  - "split_screen_toggle" — renders the [SplitToggleResult]: Exited/Suppressed/Start(OK)
 *    succeed, NoPair and failed starts fail with a spoken reason; the first-pair picker is
 *    deliberately never opened from automation
 * Neither has a speed gate; the old "split_screen" kind is untouched.
 */
class ActionDispatcherSplitToggleTest {
    private val splitManager = mockk<SplitSessionManager>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val strings = mockk<com.bydmate.app.util.AppStrings>(relaxed = true)
    private val dispatcher: ActionDispatcher

    private val pair = SplitPair("com.nav", "com.music", SplitSide.RIGHT)

    init {
        every { context.getSystemService(Context.NOTIFICATION_SERVICE) } returns
            mockk<NotificationManager>(relaxed = true)
        dispatcher = testDispatcher(context = context, splitSessionManager = splitManager, appStrings = strings)
    }

    private fun action(kind: String) =
        ActionDef(command = "", displayName = "x", kind = kind, payload = null)

    private fun stateIs(s: SplitSessionState) {
        every { splitManager.state } returns MutableStateFlow(s)
    }

    private fun active() = SplitSessionState.Active(pair, narrowTaskId = 11, wideTaskId = 10)

    // ── split_screen_close ──────────────────────────────────────────────────────

    @Test fun `close ends an active session and reports success`() = runBlocking {
        stateIs(active())
        val result = dispatcher.dispatch(action("split_screen_close"), null)
        assertTrue(result.success)
        coVerify(exactly = 1) { splitManager.exit() }
        coVerify(exactly = 0) { splitManager.startLastPair() }
    }

    @Test fun `close with no session is a successful no-op`() = runBlocking {
        stateIs(SplitSessionState.Idle)
        val result = dispatcher.dispatch(action("split_screen_close"), null)
        assertTrue(result.success)
        coVerify(exactly = 0) { splitManager.startLastPair() }
    }

    // ── split_screen_toggle ─────────────────────────────────────────────────────

    @Test fun `toggle with an active session exits`() = runBlocking {
        stateIs(active())
        coEvery { splitManager.toggleByUser() } returns SplitToggleResult.Exited
        val result = dispatcher.dispatch(action("split_screen_toggle"), null)
        assertTrue(result.success)
        coVerify(exactly = 1) { splitManager.toggleByUser() }
        coVerify(exactly = 0) { splitManager.exit() }
        coVerify(exactly = 0) { splitManager.startLastPair() }
    }

    @Test fun `toggle without a session restores the last pair`() = runBlocking {
        stateIs(SplitSessionState.Idle)
        coEvery { splitManager.toggleByUser() } returns SplitToggleResult.Start(SplitStartResult.OK)
        val result = dispatcher.dispatch(action("split_screen_toggle"), null)
        assertTrue(result.success)
        coVerify(exactly = 1) { splitManager.toggleByUser() }
        coVerify(exactly = 0) { splitManager.exit() }
        coVerify(exactly = 0) { splitManager.startLastPair() }
    }

    @Test fun `suppressed double-tap reports success without a reason`() = runBlocking {
        stateIs(active())
        coEvery { splitManager.toggleByUser() } returns SplitToggleResult.Suppressed
        val result = dispatcher.dispatch(action("split_screen_toggle"), null)
        assertTrue(result.success)
        assertEquals(null, result.reason)
        coVerify(exactly = 1) { splitManager.toggleByUser() }
    }

    @Test fun `toggle without a saved pair fails without opening the picker`() = runBlocking {
        stateIs(SplitSessionState.Idle)
        coEvery { splitManager.toggleByUser() } returns SplitToggleResult.NoPair
        every { strings.get(R.string.dispatch_split_pair_not_saved) } returns "пара для разделения экрана не сохранена"
        val result = dispatcher.dispatch(action("split_screen_toggle"), null)
        assertFalse(result.success)
        assertTrue(result.reason?.isNotBlank() == true)
        coVerify(exactly = 1) { splitManager.toggleByUser() }
        coVerify(exactly = 0) { splitManager.exit() }
        coVerify(exactly = 0) { splitManager.startLastPair() }
    }

    @Test fun `toggle maps each failed start of the last pair to failure`() = runBlocking {
        stateIs(SplitSessionState.Idle)
        every { strings.get(R.string.split_freeform_reboot_hint) } returns "reboot the head unit"
        every { strings.get(R.string.split_launch_failed) } returns "could not launch"
        every { strings.get(R.string.split_feature_disabled) } returns "split is disabled"
        for ((failed, expectedReason) in listOf(
            SplitStartResult.FREEFORM_UNAVAILABLE to "reboot the head unit",
            SplitStartResult.LAUNCH_FAILED to "could not launch",
            SplitStartResult.DISABLED to "split is disabled",
        )) {
            coEvery { splitManager.toggleByUser() } returns SplitToggleResult.Start(failed)
            val result = dispatcher.dispatch(action("split_screen_toggle"), null)
            assertFalse("case: $failed", result.success)
            assertEquals("case: $failed", expectedReason, result.reason)
        }
        coVerify(exactly = 3) { splitManager.toggleByUser() }
    }

    // ── The launch kind stays as it was ─────────────────────────────────────────

    @Test fun `split_screen still starts the configured pair when a session is active`() = runBlocking {
        stateIs(active())
        coEvery { splitManager.start(any()) } returns SplitStartResult.OK
        val result = dispatcher.dispatch(
            ActionDef(
                command = "", displayName = "x", kind = "split_screen",
                payload = """{"narrow":"com.nav","wide":"com.music","side":"right"}""",
            ),
            null,
        )
        assertTrue(result.success)
        coVerify(exactly = 1) { splitManager.start(pair) }
        coVerify(exactly = 0) { splitManager.exit() }
    }
}
