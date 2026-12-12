package com.bydmate.app.split

import android.content.Context
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.R
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext

private const val TAG = "SplitPillView"

// ── Circle-button window geometry (screen pixels; on-car-adjust) ──────────────
//
// Window params use raw screen pixels; Compose layout uses density-converted dp
// (via LocalDensity.toDp) so the two stay in sync across any display density.

// Square touch-target window for the circle button.
private const val CIRCLE_WIN_SIZE = 72
// Visual circle diameter (px); 8 px padding on each side inside the window.
private const val CIRCLE_DIAMETER = 56
// Theme-derived translucent fill of every circle button; the restore affordance lightens it.
private const val CIRCLE_BG_ALPHA = 0.25f
// Hamburger icon line metrics (screen pixels; derived from circle so lines
// fit at every display density via LocalDensity.toDp inside HamburgerIcon).
private const val HAMBURGER_LINE_W_PX = 28  // line width  (~50 % of circle diameter)
private const val HAMBURGER_LINE_H_PX = 3   // line height
private const val HAMBURGER_GAP_PX = 7      // gap between lines

// Menu window (wider to fit Russian menu labels; on-car-adjust).
private const val MENU_WIN_W = 360
// Gap between the stacked swap button and the menu pill.
private const val SWAP_GAP_PX = 8
// Collapsed window height: swap button + gap + pill, stacked so the pill keeps its old position.
private const val STACKED_BUTTONS_H = CIRCLE_WIN_SIZE * 2 + SWAP_GAP_PX
// stacked button area + 6 items × ~64 px + top/bottom margin; on-car-adjust.
private const val MENU_WIN_H = STACKED_BUTTONS_H + 64 * 6 + 48

// ── Restore affordance (screen pixels; on-car-adjust) ─────────────────────────
//
// Shown while the firmware maximises a pane. The assigned steering-wheel button is the primary
// way back to the split, so this control is a secondary, position-based affordance: deliberately
// small and barely visible over app content — the owner knows where to expect it. The window
// stays larger than the circle so the tap is comfortable without drawing a bigger button.
private const val RESTORE_WIN_SIZE = 56
private const val RESTORE_CIRCLE = 40
private const val RESTORE_CIRCLE_ALPHA = 0.10f
private const val RESTORE_GLYPH_ALPHA = 0.45f

// Picker window: MATCH_PARENT for the legacy full-screen picker, the pane's bounds when the
// picker targets a single pane — i.e. from that pane's switch button or from the pill menu's
// App-left / App-right item.
private const val PICKER_WIN_W = WindowManager.LayoutParams.MATCH_PARENT
private const val PICKER_WIN_H = WindowManager.LayoutParams.MATCH_PARENT

// ── Per-pane switch-app button (screen pixels; on-car-adjust) ─────────────────
//
// One small overlay window per pane. It sits left of the firmware caption buttons (close and
// fullscreen), which our app cannot extend: CAPTION_RESERVE clears that caption and TOP_INSET
// keeps the button inside the pane's title row. Sized like the pill's circle button so the two
// overlay affordances read as one family; a larger circle reads as oversized over app content.
private const val SWITCH_WIN_SIZE_PX = 72
private const val SWITCH_CIRCLE_PX = 56
private const val SWITCH_CAPTION_RESERVE_PX = 220
private const val SWITCH_TOP_INSET_PX = 12

/**
 * Which control the pill window renders: the normal swap + menu stack while a session is on
 * screen, or the single restore button offered after the firmware maximises a pane.
 */
private enum class PillMode { NORMAL, RESTORE }

// ── SplitPillView ──────────────────────────────────────────────────────────────

/**
 * Manages the split-screen overlay windows:
 * 1. **Pill + menu** — small window positioned at the pane junction; resizes when menu opens.
 * 2. **Picker** — the legacy full-screen overlay, or a pane-sized overlay when the picker targets
 *    one pane (that pane's switch button, or the pill menu's App-left / App-right item).
 * 3. **Switch buttons** — one small window per pane, left of the firmware caption, while a
 *    freeform session is live.
 *
 * All public methods must be called from the main thread.
 * [SplitOverlayController] owns the lifecycle and calls [attach] / [detach].
 */
class SplitPillView(private val context: Context) {

    // Compose state read by the composables:
    private val menuVisibleState: MutableState<Boolean> = mutableStateOf(false)
    private val pickerModeState: MutableState<PickerMode?> = mutableStateOf(null)
    private val pickerTitleResState: MutableState<Int> = mutableStateOf(0)
    private val appsState: MutableState<List<LauncherAppEntry>> = mutableStateOf(emptyList())
    private val junctionXState: MutableState<Int> = mutableStateOf(X_JUNCTION_NARROW_RIGHT)
    private val modeState: MutableState<PillMode> = mutableStateOf(PillMode.NORMAL)

    // Callbacks set by the controller:
    var onPillTap: () -> Unit = {}
    /** Restore-split affordance tapped (rendered only in [PillMode.RESTORE]). */
    var onRestoreTap: () -> Unit = {}
    var onMenuAction: (MenuAction) -> Unit = {}
    var onAppPicked: (String) -> Unit = {}
    /** System back pressed while the picker overlay is open. */
    var onPickerBack: () -> Unit = {}
    /** A pane's switch button was tapped; the pane identifies which app to replace. */
    var onSwitchTap: (Pane) -> Unit = {}
    /** The explicit Cancel button in the picker was tapped (no restore, plain dismiss). */
    var onPickerCancelled: () -> Unit = {}

    // WindowManager refs:
    private var wm: WindowManager? = null
    private var pillComposeView: ComposeView? = null
    private var pillLifecycle: OverlayLifecycleOwner? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private var pickerComposeView: ComposeView? = null
    private var pickerLifecycle: OverlayLifecycleOwner? = null
    private var pickerParams: WindowManager.LayoutParams? = null
    private var pickerBounds: SplitBounds? = null

    // Per-pane switch buttons; windows exist only while a freeform session is live and visible.
    private val switchWindows = mutableMapOf<Pane, ComposeView>()
    private val switchLifecycles = mutableMapOf<Pane, OverlayLifecycleOwner>()
    private val switchParams = mutableMapOf<Pane, WindowManager.LayoutParams>()
    private val switchBounds = mutableMapOf<Pane, SplitBounds>()
    private var switchButtonsVisible = true

    // ── Public API ────────────────────────────────────────────────────────────

    fun attach(junctionX: Int) {
        if (pillComposeView != null) return
        modeState.value = PillMode.NORMAL
        junctionXState.value = junctionX
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager
        attachPillWindow(windowManager, junctionX)
    }

    /**
     * Attaches the single restore button shown while a maximised pane hides the split.
     *
     * It sits at a fixed bottom-centre position: no junction is visible to anchor to, and the
     * user must be able to reach it from wherever the firmware put the maximized window.
     */
    fun attachRestore() {
        if (pillComposeView != null) return
        modeState.value = PillMode.RESTORE
        junctionXState.value = SCREEN_W / 2
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = windowManager
        attachPillWindow(windowManager, SCREEN_W / 2)
    }

    fun detach() {
        detachSwitchButtons()
        hidePicker()
        pillComposeView?.let { v ->
            try { wm?.removeView(v) } catch (e: Exception) { Log.w(TAG, "removeView pill: ${e.message}") }
        }
        pillLifecycle?.onDestroy()
        pillComposeView = null
        pillLifecycle = null
        pillParams = null
        menuVisibleState.value = false
        pickerModeState.value = null
        modeState.value = PillMode.NORMAL
        wm = null
    }

    fun setMenuVisible(visible: Boolean) {
        menuVisibleState.value = visible
        if (visible) expandPillWindow() else collapsePillWindow()
    }

    fun setPickerMode(mode: PickerMode?, bounds: SplitBounds? = null) {
        pickerModeState.value = mode
        if (mode != null) showPicker(bounds) else hidePicker()
    }

    /**
     * Sets the picker header resource (which pane the choice applies to).
     * Must be called before [setPickerMode] so the header is correct on the first frame.
     * 0 = no title (no picker open).
     */
    fun setPickerTitleRes(resId: Int) {
        pickerTitleResState.value = resId
    }

    /** Currently propagated picker header resource. Internal for unit-test assertions. */
    internal val pickerTitleRes: Int get() = pickerTitleResState.value

    fun setApps(apps: List<LauncherAppEntry>) {
        appsState.value = apps
    }

    fun setJunctionX(x: Int) {
        junctionXState.value = x
        // Reposition the pill window when the narrow side switches.
        val params = pillParams ?: return
        val windowManager = wm ?: return
        val menuVisible = menuVisibleState.value
        params.x = pillWindowX(x, menuVisible)
        try { windowManager.updateViewLayout(pillComposeView ?: return, params) } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout junction: ${e.message}")
        }
    }

    // ── Pill window ────────────────────────────────────────────────────────────

    private fun attachPillWindow(wm: WindowManager, junctionX: Int) {
        val lifecycle = OverlayLifecycleOwner().also { it.onCreate() }
        pillLifecycle = lifecycle

        val params = pillLayoutParams(junctionX, menuOpen = false)
        pillParams = params

        // appLocalizedContext(): ComposeView resolves stringResource() via LocalContext which
        // inherits the View's context. ApplicationContext stays on system locale (en_US on DiLink);
        // the locale-wrapped context ensures pill and menu labels render in the user-selected language.
        // WindowManager and overlay params remain on the unmodified context.
        val localizedCtx = context.appLocalizedContext()
        val compose = ComposeView(localizedCtx).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setContent {
                BYDMateOverlayTheme(context = localizedCtx, applyFontScale = false) {
                    PillAndMenuContent(
                        mode = modeState.value,
                        menuVisible = menuVisibleState.value,
                        onPillTap = { this@SplitPillView.onPillTap() },
                        onSwapTap = { this@SplitPillView.onMenuAction(MenuAction.SWAP) },
                        onRestoreTap = { this@SplitPillView.onRestoreTap() },
                        onMenuAction = { action -> this@SplitPillView.onMenuAction(action) },
                    )
                }
            }
        }
        pillComposeView = compose

        try {
            wm.addView(compose, params)
        } catch (e: Exception) {
            Log.e(TAG, "addView pill: ${e.message}")
            pillLifecycle?.onDestroy()
            pillComposeView = null
            pillLifecycle = null
            pillParams = null
        }
    }

    private fun pillLayoutParams(junctionX: Int, menuOpen: Boolean): WindowManager.LayoutParams {
        val w = pillWindowWidth(menuOpen)
        val h = pillWindowHeight(menuOpen)
        return WindowManager.LayoutParams(
            w, h,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = pillWindowX(junctionX, menuOpen)
            y = pillWindowY(menuOpen)
        }
    }

    private fun pillWindowWidth(menuOpen: Boolean): Int = when {
        modeState.value == PillMode.RESTORE -> RESTORE_WIN_SIZE
        menuOpen -> MENU_WIN_W
        else -> CIRCLE_WIN_SIZE
    }

    private fun pillWindowHeight(menuOpen: Boolean): Int = when {
        modeState.value == PillMode.RESTORE -> RESTORE_WIN_SIZE
        menuOpen -> MENU_WIN_H
        else -> STACKED_BUTTONS_H
    }

    private fun pillWindowX(junctionX: Int, menuOpen: Boolean): Int {
        val w = pillWindowWidth(menuOpen)
        if (modeState.value == PillMode.RESTORE) return (SCREEN_W - w) / 2
        return (junctionX - w / 2).coerceIn(0, SCREEN_W - w)
    }

    private fun pillWindowY(menuOpen: Boolean): Int = Y_BOT - pillWindowHeight(menuOpen)

    private fun expandPillWindow() {
        if (modeState.value == PillMode.RESTORE) return
        val params = pillParams ?: return
        val windowManager = wm ?: return
        val view = pillComposeView ?: return
        val x = junctionXState.value
        params.width = pillWindowWidth(menuOpen = true)
        params.height = pillWindowHeight(menuOpen = true)
        params.x = pillWindowX(x, menuOpen = true)
        params.y = pillWindowY(menuOpen = true)
        try { windowManager.updateViewLayout(view, params) } catch (e: Exception) {
            Log.w(TAG, "expandPillWindow: ${e.message}")
        }
    }

    private fun collapsePillWindow() {
        if (modeState.value == PillMode.RESTORE) return
        val params = pillParams ?: return
        val windowManager = wm ?: return
        val view = pillComposeView ?: return
        val x = junctionXState.value
        params.width = pillWindowWidth(menuOpen = false)
        params.height = pillWindowHeight(menuOpen = false)
        params.x = pillWindowX(x, menuOpen = false)
        params.y = pillWindowY(menuOpen = false)
        try { windowManager.updateViewLayout(view, params) } catch (e: Exception) {
            Log.w(TAG, "collapsePillWindow: ${e.message}")
        }
    }

    // ── Per-pane switch buttons ────────────────────────────────────────────────

    /**
     * Attaches or repositions [pane]'s switch button inside [bounds].
     *
     * Idempotent per pane, so the controller can call it on every Active state emission. While
     * [setSwitchButtonsVisible] is false the bounds are remembered without creating a window.
     */
    fun attachSwitchButtons(pane: Pane, bounds: SplitBounds) {
        switchBounds[pane] = bounds
        if (!switchButtonsVisible) return
        val view = switchWindows[pane]
        val params = switchParams[pane]
        if (view != null && params != null) {
            applySwitchPosition(params, bounds)
            try {
                wm?.updateViewLayout(view, params)
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout switch $pane: ${e.message}")
            }
            return
        }
        addSwitchWindow(pane, bounds)
    }

    /** Removes every switch-button window and forgets their bounds. */
    fun detachSwitchButtons() {
        switchWindows.forEach { (_, view) -> removeSwitchView(view) }
        switchLifecycles.values.forEach { it.onDestroy() }
        switchWindows.clear()
        switchLifecycles.clear()
        switchParams.clear()
        switchBounds.clear()
        switchButtonsVisible = true
    }

    /**
     * Shows or hides the switch buttons without losing their bounds.
     *
     * The controller hides them while any picker is open (the picker must own the pane), while
     * our own app is in the foreground, and when the Settings toggle disables them.
     */
    fun setSwitchButtonsVisible(visible: Boolean) {
        if (switchButtonsVisible == visible) return
        switchButtonsVisible = visible
        if (visible) {
            switchBounds.forEach { (pane, bounds) -> addSwitchWindow(pane, bounds) }
            return
        }
        switchWindows.forEach { (_, view) -> removeSwitchView(view) }
        switchLifecycles.values.forEach { it.onDestroy() }
        switchWindows.clear()
        switchLifecycles.clear()
        switchParams.clear()
    }

    private fun removeSwitchView(view: ComposeView) {
        try {
            wm?.removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "removeView switch: ${e.message}")
        }
    }

    private fun addSwitchWindow(pane: Pane, bounds: SplitBounds) {
        if (switchWindows.containsKey(pane)) return
        val windowManager = wm ?: return
        val lifecycle = OverlayLifecycleOwner().also { it.onCreate() }
        val params = WindowManager.LayoutParams(
            SWITCH_WIN_SIZE_PX,
            SWITCH_WIN_SIZE_PX,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            applySwitchPosition(this, bounds)
        }
        val localizedCtx = context.appLocalizedContext()
        val compose = ComposeView(localizedCtx).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setContent {
                BYDMateOverlayTheme(context = localizedCtx, applyFontScale = false) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircleButton(
                            sizeDp = with(LocalDensity.current) { SWITCH_WIN_SIZE_PX.toDp() },
                            diameterDp = with(LocalDensity.current) { SWITCH_CIRCLE_PX.toDp() },
                            description = stringResource(R.string.split_switch_app),
                            onClick = { this@SplitPillView.onSwitchTap(pane) },
                        ) { SwitchAppGlyph(SWITCH_CIRCLE_PX) }
                    }
                }
            }
        }
        try {
            windowManager.addView(compose, params)
            switchWindows[pane] = compose
            switchLifecycles[pane] = lifecycle
            switchParams[pane] = params
        } catch (e: Exception) {
            Log.e(TAG, "addView switch $pane: ${e.message}")
            lifecycle.onDestroy()
        }
    }

    private fun applySwitchPosition(params: WindowManager.LayoutParams, bounds: SplitBounds) {
        params.x = (bounds.right - SWITCH_CAPTION_RESERVE_PX - SWITCH_WIN_SIZE_PX)
            .coerceAtLeast(bounds.left)
        params.y = bounds.top + SWITCH_TOP_INSET_PX
    }

    // ── Picker window ──────────────────────────────────────────────────────────

    /**
     * Shows the picker window, or re-applies its geometry when it is already open.
     *
     * A mirror()/fraction change can move the pane while a picker is open, so an existing window
     * follows the requested bounds instead of freezing at the geometry of the first open.
     */
    private fun showPicker(bounds: SplitBounds?) {
        pickerComposeView?.let { existing ->
            applyPickerBounds(existing, bounds)
            return
        }
        val windowManager = wm ?: return

        val lifecycle = OverlayLifecycleOwner().also { it.onCreate() }
        pickerLifecycle = lifecycle

        // No FLAG_NOT_FOCUSABLE: the window must receive KEYCODE_BACK. FLAG_NOT_TOUCH_MODAL is
        // required only for the pane-scoped picker — a focusable window without it consumes every
        // pointer event on the screen, which would leave the other pane inert.
        // applyPickerGeometry() recomputes `flags` wholesale on every bounds change, so a flag
        // added to this constructor survives only until the first reposition.
        val params = WindowManager.LayoutParams(
            pickerWidth(bounds),
            pickerHeight(bounds),
            overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            applyPickerGeometry(this, bounds)
        }

        val compose = createPickerView(lifecycle)
        pickerComposeView = compose

        try {
            windowManager.addView(compose, params)
            pickerParams = params
            pickerBounds = bounds
            // Request focus so the overlay window receives key events; log on failure
            // so on-car debugging can detect focus routing issues early.
            val focused = compose.requestFocus()
            if (!focused) Log.w(TAG, "showPicker: requestFocus returned false — KEYCODE_BACK may not reach picker")
        } catch (e: Exception) {
            Log.e(TAG, "addView picker: ${e.message}")
            pickerLifecycle?.onDestroy()
            pickerComposeView = null
            pickerLifecycle = null
            pickerParams = null
            pickerBounds = null
        }
    }

    /**
     * Builds the picker's ComposeView. FOCUS_BLOCK_DESCENDANTS prevents Compose child nodes
     * from stealing focus away from the root, ensuring setOnKeyListener reliably fires for
     * KEYCODE_BACK regardless of which grid cell the Compose focus system is on.
     */
    private fun createPickerView(lifecycle: OverlayLifecycleOwner): ComposeView {
        val localizedCtx = context.appLocalizedContext()
        return ComposeView(localizedCtx).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setContent {
                BYDMateOverlayTheme(context = localizedCtx, applyFontScale = true) {
                    PickerContent(
                        pickerMode = pickerModeState.value,
                        titleRes = pickerTitleResState.value,
                        apps = appsState.value,
                        onAppPicked = { pkg -> this@SplitPillView.onAppPicked(pkg) },
                        onCancel = { this@SplitPillView.onPickerCancelled() },
                    )
                }
            }
            // Consume both DOWN and UP; act on UP to match system back convention.
            // Cancelled events are ignored so the system can reclaim back if needed.
            setOnKeyListener { _, keyCode, event ->
                if (!event.isCanceled && keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) {
                        this@SplitPillView.onPickerBack()
                    }
                    true
                } else {
                    false
                }
            }
        }
    }

    /** Moves an already-open picker window to [bounds]; a no-op when it already matches. */
    private fun applyPickerBounds(view: ComposeView, bounds: SplitBounds?) {
        val params = pickerParams ?: return
        if (bounds == pickerBounds) return
        applyPickerGeometry(params, bounds)
        try {
            wm?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "updateViewLayout picker: ${e.message}")
        }
        pickerBounds = bounds
    }

    /**
     * Applies [bounds] to the picker window: size, position, and touch modality.
     * Null [bounds] is the legacy full-screen picker, which stays touch-modal.
     *
     * Pane-scoped pickers take keyboard/input focus (they must receive BACK), but
     * [WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL] lets pointer events outside the pane
     * reach the other pane. Input focus is not shared — only touches are.
     */
    private fun applyPickerGeometry(params: WindowManager.LayoutParams, bounds: SplitBounds?) {
        params.width = pickerWidth(bounds)
        params.height = pickerHeight(bounds)
        params.x = bounds?.left ?: 0
        params.y = bounds?.top ?: 0
        params.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (bounds != null) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL else 0)
    }

    private fun pickerWidth(bounds: SplitBounds?): Int =
        bounds?.let { (it.right - it.left).coerceAtLeast(1) } ?: PICKER_WIN_W

    private fun pickerHeight(bounds: SplitBounds?): Int =
        bounds?.let { (it.bottom - it.top).coerceAtLeast(1) } ?: PICKER_WIN_H

    private fun hidePicker() {
        pickerComposeView?.let { v ->
            try { wm?.removeView(v) } catch (e: Exception) { Log.w(TAG, "removeView picker: ${e.message}") }
        }
        pickerLifecycle?.onDestroy()
        pickerComposeView = null
        pickerLifecycle = null
        pickerParams = null
        pickerBounds = null
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private fun overlayType(): Int =
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
}

// ── Composables ────────────────────────────────────────────────────────────────

/**
 * Circle-button + menu overlay composable.
 *
 * Window geometry (px) and Compose layout (dp) stay in sync through explicit density
 * conversion: `with(LocalDensity.current) { N.toDp() }` for every px-sourced dimension.
 * Never use `N.dp` for values that originated as screen pixels.
 *
 * Collapsed: square CIRCLE_WIN_SIZE × CIRCLE_WIN_SIZE window; a translucent circle with a
 * hamburger icon sits at the center. The full window area is the touch target so the drag
 * surface (entire window) is preserved at the same height as the old pill.
 * Expanded (menu open): window grows to MENU_WIN_W × MENU_WIN_H; the circle stays at the
 * bottom-center of the expanded window and the menu list opens above it.
 * Restore (a maximised pane hides the split): RESTORE_WIN_SIZE × RESTORE_WIN_SIZE window with
 * one fainter circle, centred; no menu, no junction to anchor to.
 */
@Composable
private fun PillAndMenuContent(
    mode: PillMode,
    menuVisible: Boolean,
    onPillTap: () -> Unit,
    onSwapTap: () -> Unit,
    onRestoreTap: () -> Unit,
    onMenuAction: (MenuAction) -> Unit,
) {
    val colors = BydTheme.colors
    val pillPalette = splitPillColors(colors)
    val density = LocalDensity.current
    // Convert window pixel dimensions to Compose dp so Compose layout matches window bounds.
    val circleWinSizeDp = with(density) { CIRCLE_WIN_SIZE.toDp() }
    val circleDiameterDp = with(density) { CIRCLE_DIAMETER.toDp() }
    val restoreWinSizeDp = with(density) { RESTORE_WIN_SIZE.toDp() }
    val restoreCircleDp = with(density) { RESTORE_CIRCLE.toDp() }
    val swapGapDp = with(density) { SWAP_GAP_PX.toDp() }

    Box(modifier = Modifier.fillMaxSize()) {
        if (mode == PillMode.RESTORE) {
            // Single fixed-position affordance: the split is not on screen, so there is no
            // junction to sit on and no menu to offer.
            CircleButton(
                sizeDp = restoreWinSizeDp,
                diameterDp = restoreCircleDp,
                description = stringResource(R.string.split_menu_restore),
                onClick = onRestoreTap,
                backgroundAlpha = RESTORE_CIRCLE_ALPHA,
                modifier = Modifier.align(Alignment.Center),
            ) { SplitGlyph() }
            return@Box
        }

        // Menu opens upward from the circle, within the expanded window above the buttons.
        // On-car-adjust: verify item heights if labels truncate on the actual DiLink density.
        if (menuVisible) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .background(colors.cardSurface, RoundedCornerShape(10.dp))
                    .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp)),
            ) {
                MenuItem(stringResource(R.string.split_menu_focus_other), onClick = { onMenuAction(MenuAction.FOCUS_OTHER) })
                MenuDivider()
                MenuItem(stringResource(R.string.split_menu_mirror), onClick = { onMenuAction(MenuAction.MIRROR) })
                MenuDivider()
                MenuItem(stringResource(R.string.split_menu_swap), onClick = { onMenuAction(MenuAction.SWAP) })
                MenuDivider()
                MenuItem(stringResource(R.string.split_menu_pick_left), onClick = { onMenuAction(MenuAction.PICK_LEFT) })
                MenuDivider()
                MenuItem(stringResource(R.string.split_menu_pick_right), onClick = { onMenuAction(MenuAction.PICK_RIGHT) })
                MenuDivider()
                MenuItem(
                    label = stringResource(R.string.split_menu_exit),
                    textColor = colors.socRed,
                    onClick = { onMenuAction(MenuAction.EXIT) },
                )
            }
        }

        // Two stacked circle touch targets at the bottom centre: swap above, menu pill below.
        // The pill keeps its old screen position, so existing muscle memory still works.
        Column(
            modifier = Modifier.align(Alignment.BottomCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(swapGapDp),
        ) {
            CircleButton(
                sizeDp = circleWinSizeDp,
                diameterDp = circleDiameterDp,
                description = stringResource(R.string.split_action_swap_windows),
                onClick = onSwapTap,
            ) { SwapGlyph() }
            CircleButton(
                sizeDp = circleWinSizeDp,
                diameterDp = circleDiameterDp,
                description = stringResource(R.string.split_pill_menu),
                onClick = onPillTap,
            ) { HamburgerIcon(lineColor = pillPalette.hamburgerLine) }
        }
    }
}

/**
 * One circular overlay button: [sizeDp] touch target with a [diameterDp] translucent circle.
 * [description] becomes the accessibility label; null keeps the button decorative.
 * [backgroundAlpha] lets a call site lighten the fill without inventing a second button style
 * (the restore affordance sits over fullscreen app content and recedes on purpose).
 */
@Composable
private fun CircleButton(
    sizeDp: androidx.compose.ui.unit.Dp,
    diameterDp: androidx.compose.ui.unit.Dp,
    description: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    backgroundAlpha: Float = CIRCLE_BG_ALPHA,
    content: @Composable () -> Unit,
) {
    val modifierWithSemantics = if (description == null) {
        Modifier
    } else {
        Modifier.semantics { contentDescription = description }
    }
    Box(
        modifier = modifier
            .size(sizeDp)
            .then(modifierWithSemantics)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(diameterDp)
                .background(
                    splitPillColors(BydTheme.colors).pillBackground.copy(alpha = backgroundAlpha),
                    RoundedCornerShape(diameterDp / 2),
                ),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

/** Two opposed arrows: swap which pane each app occupies. */
@Composable
private fun SwapGlyph() {
    val iconSizeDp = with(LocalDensity.current) { (CIRCLE_DIAMETER * 0.55f).toDp() }
    val glyphColor = splitPillColors(BydTheme.colors).hamburgerLine
    ComposeCanvas(modifier = Modifier.size(iconSizeDp)) {
        val stroke = 2.5.dp.toPx()
        val color = glyphColor
        val head = size.width * 0.16f
        val topY = size.height * 0.32f
        val bottomY = size.height * 0.68f
        drawLine(color, Offset(0f, topY), Offset(size.width, topY), strokeWidth = stroke)
        drawLine(color, Offset(size.width, topY), Offset(size.width - head, topY - head), strokeWidth = stroke)
        drawLine(color, Offset(size.width, topY), Offset(size.width - head, topY + head), strokeWidth = stroke)
        drawLine(color, Offset(size.width, bottomY), Offset(0f, bottomY), strokeWidth = stroke)
        drawLine(color, Offset(0f, bottomY), Offset(head, bottomY - head), strokeWidth = stroke)
        drawLine(color, Offset(0f, bottomY), Offset(head, bottomY + head), strokeWidth = stroke)
    }
}

/** Four app tiles: replace this pane's app with another one. Size tracks [circlePx]. */
@Composable
private fun SwitchAppGlyph(circlePx: Int) {
    val iconSizeDp = with(LocalDensity.current) { (circlePx * 0.55f).toDp() }
    val glyphColor = splitPillColors(BydTheme.colors).hamburgerLine
    ComposeCanvas(modifier = Modifier.size(iconSizeDp)) {
        val color = glyphColor
        val gap = size.width * 0.16f
        val tile = (size.width - gap) / 2f
        val radius = tile * 0.22f
        val second = tile + gap
        listOf(0f to 0f, second to 0f, 0f to second, second to second).forEach { (x, y) ->
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(tile, tile),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
    }
}

/**
 * Two panes side by side: bring the split back on screen.
 *
 * Sized from [RESTORE_CIRCLE] and drawn at [RESTORE_GLYPH_ALPHA]: this glyph only ever appears
 * inside the restore affordance, which is meant to sit quietly over fullscreen app content.
 */
@Composable
private fun SplitGlyph() {
    val iconSizeDp = with(LocalDensity.current) { (RESTORE_CIRCLE * 0.55f).toDp() }
    val glyphColor = BydTheme.colors.textPrimary.copy(alpha = RESTORE_GLYPH_ALPHA)
    ComposeCanvas(modifier = Modifier.size(iconSizeDp)) {
        // Stroke and gap are fractions of the icon box: the icon is only ~22 px wide, so a fixed
        // dp stroke would close the gap between the two panes and they would read as one block.
        val stroke = size.width * 0.08f
        val color = glyphColor
        val gap = size.width * 0.16f
        val paneWidth = (size.width - gap) / 2f
        listOf(0f, paneWidth + gap).forEach { x ->
            drawRect(
                color,
                topLeft = Offset(x, 0f),
                size = Size(paneWidth, size.height),
                style = Stroke(stroke),
            )
        }
    }
}

/**
 * Three horizontal lines (hamburger icon), sized from screen-pixel constants so they fit
 * correctly inside the circle at every display density.
 * All dimensions are derived from [HAMBURGER_LINE_W_PX] / [HAMBURGER_LINE_H_PX] /
 * [HAMBURGER_GAP_PX] via [LocalDensity.toDp], consistent with the px-invariant
 * maintained throughout this file.
 */
@Composable
private fun HamburgerIcon(lineColor: Color) {
    val density = LocalDensity.current
    val lineWidthDp = with(density) { HAMBURGER_LINE_W_PX.toDp() }
    val lineHeightDp = with(density) { HAMBURGER_LINE_H_PX.toDp() }
    val gapDp = with(density) { HAMBURGER_GAP_PX.toDp() }
    Column(
        verticalArrangement = Arrangement.spacedBy(gapDp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        repeat(3) {
            Box(
                modifier = Modifier
                    .width(lineWidthDp)
                    .height(lineHeightDp)
                    .background(lineColor),
            )
        }
    }
}

/** Colors for the collapsed split-screen pill button and its hamburger lines. */
internal data class SplitPillPalette(
    val pillBackground: Color,
    val hamburgerLine: Color,
)

/** Returns high-contrast pill colors adapted to the active Light or Dark theme. */
internal fun splitPillColors(colors: BydColors): SplitPillPalette =
    if (colors.isLight) {
        SplitPillPalette(
            pillBackground = colors.textPrimary.copy(alpha = 0.22f),
            hamburgerLine = colors.textPrimary.copy(alpha = 0.78f),
        )
    } else {
        SplitPillPalette(
            pillBackground = colors.textPrimary.copy(alpha = 0.25f),
            hamburgerLine = colors.textPrimary.copy(alpha = 0.70f),
        )
    }

/**
 * App picker: header + grid of launcher apps, filtered/sorted by the controller.
 *
 * Drawn full-screen for the first-pair flow and pane-sized (pane-scoped) when opened from a
 * pane's switch button. [titleRes] names the pane the choice applies to; it is computed by the
 * controller (pickerTitleRes) because only the session knows which side the narrow pane is on.
 *
 * System back always acts (handled by the overlay window's key listener, not by this composable).
 * An explicit Cancel is shown unless the pane app was closed and the picker is the recovery
 * offer: there, Cancel would leave the session with a dead pane, so only back (which restores the
 * closed app) and picking a replacement are offered.
 */
@Composable
private fun PickerContent(
    pickerMode: PickerMode?,
    titleRes: Int,
    apps: List<LauncherAppEntry>,
    onAppPicked: (String) -> Unit,
    onCancel: () -> Unit,
) {
    if (pickerMode == null) return

    val colors = BydTheme.colors
    val showCancel = (pickerMode as? PickerMode.ChangePane)?.closedPkg == null
    // Fall back to the generic header if the title was not propagated (defensive: 0 = unset).
    val title = stringResource(if (titleRes != 0) titleRes else R.string.split_picker_title_change)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.navyDark.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (showCancel) {
                    Text(
                        text = stringResource(R.string.split_picker_cancel),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.textPrimary,
                        modifier = Modifier
                            .clickable(onClick = onCancel)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // On-car-adjust: column count / icon size for the actual screen density.
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 100.dp),
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(apps, key = { it.pkg }) { entry ->
                    AppCell(entry = entry, onPicked = { onAppPicked(entry.pkg) })
                }
            }
        }
    }
}

@Composable
private fun AppCell(entry: LauncherAppEntry, onPicked: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable { onPicked() }
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Image(
            bitmap = entry.icon.asImageBitmap(),
            contentDescription = entry.label,
            modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.label,
            fontSize = 11.sp,
            color = BydTheme.colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
