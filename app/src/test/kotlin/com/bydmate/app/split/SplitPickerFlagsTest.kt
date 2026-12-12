package com.bydmate.app.split

import android.content.Context
import android.graphics.PixelFormat
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

private fun Any.readPickerField(name: String): Any? {
    val field = javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.get(this)
}

/**
 * Picker touch-modality flags at the `LayoutParams` the window is created with
 * ([SplitPillView.showPicker] → `pickerParams`).
 *
 * A pane-scoped picker must carry `FLAG_NOT_TOUCH_MODAL` so the other pane stays
 * touchable; the legacy full-screen picker must stay touch-modal. Both must stay
 * focusable (no `FLAG_NOT_FOCUSABLE`): `KEYCODE_BACK` routing depends on it.
 *
 * The assertions read the params object `showPicker` hands to `WindowManager.addView`,
 * not a synthetic copy: if `showPicker` stopped applying the pane bounds, these fail.
 * One `applyPickerGeometry` unit test is kept as a cheap supplement for the exact
 * width/height math.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SplitPickerFlagsTest {

    private val sessionManager = mockk<SplitSessionManager>(relaxed = true)
    private val helperClient = mockk<HelperClient>(relaxed = true)
    private val splitPrefs = mockk<SplitPreferences>(relaxed = true)
    private val appCatalog = mockk<SplitAppCatalog>(relaxed = true)

    private fun makeController(): SplitOverlayController {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        every { sessionManager.events } returns MutableSharedFlow()
        every { splitPrefs.isFeatureEnabled() } returns true
        val controller =
            SplitOverlayController(ctx, Provider { sessionManager }, helperClient, splitPrefs, appCatalog)
        controller.start(CoroutineScope(Dispatchers.Unconfined + SupervisorJob()))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        return controller
    }

    private fun makeActiveController(): SplitOverlayController {
        every { sessionManager.state } returns MutableStateFlow(
            SplitSessionState.Active(
                SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT),
                narrowTaskId = 11, wideTaskId = 10,
            ),
        )
        return makeController()
    }

    private fun SplitPillView.createdPickerParams(): WindowManager.LayoutParams =
        readPickerField("pickerParams") as WindowManager.LayoutParams

    private fun hasFlag(params: WindowManager.LayoutParams, flag: Int): Boolean =
        params.flags and flag != 0

    @Test fun `a pane-scoped picker window is touch-modal-off but stays focusable`() {
        val controller = makeActiveController()

        controller.handleSwitchTap(Pane.NARROW)

        val params = controller.pillView!!.createdPickerParams()
        val narrow = boundsFor(SplitSide.RIGHT).second
        assertTrue(
            "the other pane must stay touchable",
            hasFlag(params, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL),
        )
        assertTrue(
            "BACK routing needs input focus",
            !hasFlag(params, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE),
        )
        assertTrue(hasFlag(params, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN))
        assertEquals("the window sits on the initiating pane", narrow.left, params.x)
        assertEquals("the window sits on the initiating pane", narrow.top, params.y)
        assertEquals(narrow.right - narrow.left, params.width)
        assertEquals(narrow.bottom - narrow.top, params.height)
    }

    @Test fun `the legacy full-screen picker window stays touch-modal and focusable`() {
        every { sessionManager.state } returns MutableStateFlow(SplitSessionState.Idle)
        val controller = makeController()

        controller.showFirstPairPicker()

        val params = controller.pillView!!.createdPickerParams()
        assertTrue(
            "the legacy picker covers the screen",
            !hasFlag(params, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL),
        )
        assertTrue(
            "BACK routing needs input focus",
            !hasFlag(params, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE),
        )
        assertTrue(hasFlag(params, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN))
        assertEquals(0, params.x)
        assertEquals(0, params.y)
    }

    // ── applyPickerGeometry unit supplement ───────────────────────────────────

    private fun applyGeometry(
        view: SplitPillView,
        params: WindowManager.LayoutParams,
        bounds: SplitBounds?,
    ) {
        val method = SplitPillView::class.java.getDeclaredMethod(
            "applyPickerGeometry",
            WindowManager.LayoutParams::class.java,
            SplitBounds::class.java,
        )
        method.isAccessible = true
        method.invoke(view, params, bounds)
    }

    @Test fun `pane geometry math sizes the window to the pane`() {
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            0,
            PixelFormat.TRANSLUCENT,
        )
        val wide = boundsFor(SplitSide.LEFT).first

        applyGeometry(
            SplitPillView(ApplicationProvider.getApplicationContext<Context>()),
            params,
            wide,
        )

        assertEquals(wide.left, params.x)
        assertEquals(wide.top, params.y)
        assertEquals(wide.right - wide.left, params.width)
        assertEquals(wide.bottom - wide.top, params.height)
    }
}
