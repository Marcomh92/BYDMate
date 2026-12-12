package com.bydmate.app.split

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.coVerify
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U1 split-interaction change: the pill menu exposes "Switch window" ([MenuAction.FOCUS_OTHER]
 * → [MenuCmd.FocusOther]), dispatched by [SplitOverlayController] to
 * [SplitSessionManager.focusOtherPane].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitFocusOtherMenuTest {

    // ── Logic seam: action → command mapping ──────────────────────────────────

    @Test fun `onMenuAction FOCUS_OTHER returns the FocusOther command`() {
        val logic = SplitMenuLogic()
        logic.onPillTap()
        assertEquals(MenuCmd.FocusOther, logic.onMenuAction(MenuAction.FOCUS_OTHER, SplitSide.RIGHT))
    }

    @Test fun `FOCUS_OTHER hides the menu without opening a picker on either narrow side`() {
        for (side in SplitSide.entries) {
            val logic = SplitMenuLogic()
            logic.onPillTap()
            val cmd = logic.onMenuAction(MenuAction.FOCUS_OTHER, side)
            assertEquals("side=$side", MenuCmd.FocusOther, cmd)
            assertFalse("side=$side", logic.isMenuVisible)
            assertNull("side=$side", logic.pickerMode)
        }
    }

    @Test fun `FOCUS_OTHER without a prior pill tap still dispatches FocusOther`() {
        val logic = SplitMenuLogic()
        assertEquals(MenuCmd.FocusOther, logic.onMenuAction(MenuAction.FOCUS_OTHER, SplitSide.RIGHT))
        assertFalse(logic.isMenuVisible)
    }

    // ── Controller seam: pill tap → sessionManager.focusOtherPane ─────────────

    private val sessionManager = mockk<SplitSessionManager>(relaxed = true)
    private val helperClient = mockk<HelperClient>(relaxed = true)
    private val splitPrefs = mockk<SplitPreferences>(relaxed = true)
    private val appCatalog = mockk<SplitAppCatalog>(relaxed = true)

    private fun makeController(): SplitOverlayController {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        every { sessionManager.events } returns MutableSharedFlow()
        return SplitOverlayController(ctx, Provider { sessionManager }, helperClient, splitPrefs, appCatalog)
    }

    private fun makeActiveController(): SplitOverlayController {
        every { splitPrefs.isFeatureEnabled() } returns true
        val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)
        every { sessionManager.state } returns MutableStateFlow(
            SplitSessionState.Active(pair, narrowTaskId = 11, wideTaskId = 10)
        )
        val controller = makeController()
        controller.start(CoroutineScope(Dispatchers.Unconfined + SupervisorJob()))
        // Drain the initial Active emission so the pill is attached before the tap.
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNotNull("Precondition: pill must be attached for the Active session", controller.pillView)
        return controller
    }

    @Test fun `a FOCUS_OTHER pill-menu tap calls focusOtherPane on the session`() {
        val controller = makeActiveController()

        controller.pillView!!.onMenuAction(MenuAction.FOCUS_OTHER)

        coVerify { sessionManager.focusOtherPane() }
        assertFalse(controller.logic.isMenuVisible)
    }

    @Test fun `a FOCUS_OTHER tap leaves the picker closed`() {
        val controller = makeActiveController()

        controller.pillView!!.onMenuAction(MenuAction.FOCUS_OTHER)

        assertNull(controller.logic.pickerMode)
    }
}
