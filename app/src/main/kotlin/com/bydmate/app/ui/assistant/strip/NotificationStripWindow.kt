package com.bydmate.app.ui.assistant.strip

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.ui.assistant.CardDisplayProfile
import com.bydmate.app.ui.assistant.CardWindow
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.overlay.OverlayRect
import com.bydmate.app.ui.overlay.deriveFallbackInsets
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.roundToInt

/**
 * Overlay window of the notification strip (Section 4.12): one `TYPE_APPLICATION_OVERLAY` window
 * beside the card window, not focusable and not touch-modal, wrapped in [BYDMateOverlayTheme] with
 * the app font scale so Day and Night themes apply like on the cards.
 *
 * Placement follows the live obstacles ([computeStripPlacement]): the measured pill/dialog
 * rectangles of [ListeningOverlay] when the voice overlay is up (otherwise the screen bounds and
 * system-bar insets), and the live card rectangle from [CardWindow.lastMetrics]. It is re-checked
 * when the strip shows and every [POLL_MS] while it is shown, so a dragged pill, a card on any of
 * the four sides or a dragged card is avoided; the strip moves to bottom center, then to a free
 * top corner, then to the bottom corners. The display profile, insets and fallback geometry are
 * cached and invalidated on configuration changes, so polling does not re-read display services.
 *
 * All window work runs on the main thread. Every [dispatch] posts to the main looper (never runs
 * inline), so operations enqueued by [Notifier] while holding its lock execute in the same order
 * as the state transitions. [show] reports through its result callback whether the window is
 * attached; without the overlay permission or when `addView` fails it reports false and stays
 * hidden. The window never calls [Notifier] except through [listener] on a tap.
 */
@Suppress("TooManyFunctions") // one small method per window operation: attach, move, poll, insets, placement
internal class NotificationStripWindow(
    context: Context,
    private val cardWindow: CardWindow,
) : StripHost {
    @Volatile
    override var listener: StripTapListener? = null

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val state = MutableStateFlow<StripPresentation?>(null)
    private var window: StripWindowHandle? = null
    private var shownView: StripView? = null
    private var currentPlacement: StripPlacement? = null
    private var textSize: CardTextSize = CardTextSize.STANDARD
    private var displayCache: StripDisplay? = null

    private val poll = Runnable {
        val view = shownView ?: return@Runnable
        val placement = placementFor()
        val previous = currentPlacement
        currentPlacement = placement
        window?.let { handle -> updateLayout(handle, placement) }
        if (previous?.widthPx != placement.widthPx || previous?.heightPx != placement.heightPx) {
            state.value = StripPresentation(view, stripLabels(appContext, view), textSize)
        }
        armPoll()
    }

    init {
        appContext.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                displayCache = null
            }

            override fun onLowMemory() = Unit
        })
    }

    /** Posts [action] to the main looper; never runs it inline, so the queue order is the enqueue order. */
    override fun dispatch(action: Runnable) {
        main.post(action)
    }

    override fun show(view: StripView, onResult: (Boolean) -> Unit) {
        dispatch(Runnable {
            shownView = view
            textSize = AssistantSettings.from(appContext).cardTextSize()
            if (!Settings.canDrawOverlays(appContext)) {
                Log.w(TAG, "SYSTEM_ALERT_WINDOW is not granted; strip stays hidden")
                onResult(false)
                return@Runnable
            }
            val placement = placementFor()
            val handle = window ?: attach(placement)
            if (handle == null) {
                onResult(false)
                return@Runnable
            }
            currentPlacement = placement
            updateLayout(handle, placement)
            state.value = StripPresentation(view, stripLabels(appContext, view), textSize)
            armPoll()
            onResult(true)
        })
    }

    override fun hide() {
        dispatch(Runnable {
            shownView = null
            currentPlacement = null
            main.removeCallbacks(poll)
            state.value = null
            val handle = window ?: return@Runnable
            window = null
            handle.destroy()
        })
    }

    private fun armPoll() {
        main.removeCallbacks(poll)
        main.postDelayed(poll, POLL_MS)
    }

    /** Strip placement against the live pill/dialog and card rectangles. */
    private fun placementFor(): StripPlacement {
        val display = display()
        val geometry = ListeningOverlay.overlayGeometry.value ?: display.fallbackGeometry
        val size = computeStripSize(geometry, display.profile)
        return computeStripPlacement(
            StripPlacementRequest(
                geometry = geometry,
                profile = display.profile,
                size = size,
                cardRect = liveCardRect(),
            ),
        )
    }

    /**
     * Live card window rectangle from the card window's last show/measure, or null when no card
     * is shown. Uses the measured content height (the card window is wrap-content); the height
     * cap stands in only while no measurement is available.
     */
    private fun liveCardRect(): OverlayRect? = cardWindow.lastMetrics()?.let { metrics ->
        val heightPx = metrics.contentHeightPx.takeIf { it > 0 } ?: metrics.maxHeightPx
        OverlayRect(metrics.xPx, metrics.yPx, metrics.widthPx, heightPx)
    }

    /** Cached display profile and full-display geometry; reset on configuration changes. */
    private fun display(): StripDisplay = displayCache ?: computeDisplay().also { displayCache = it }

    private fun computeDisplay(): StripDisplay {
        val profile = displayProfileOf(appContext)
        val insets = displayInsets()
        val fallback = OverlayGeometry(
            x = 0,
            pillBottomY = 0,
            dialogBottomY = 0,
            screenHeightPx = profile.heightPx,
            screenWidthPx = profile.widthPx,
            density = profile.density,
            insetTopPx = insets.topPx,
            insetBottomPx = insets.bottomPx,
        )
        return StripDisplay(profile, fallback)
    }

    /**
     * System-bar insets of the full display: API 30+ maximum window metrics ignoring visibility
     * (system bars and cutout); API 29 (minSdk/targetSdk) and the unreadable-metrics fallback
     * derive them from the real versus app-usable bounds with [deriveFallbackInsets] and the
     * status-bar height, like the voice overlay's insets.
     */
    @Suppress("DEPRECATION") // Display.getMetrics is the API 29-compatible usable-bounds read
    private fun displayInsets(): StripInsets {
        val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (windowManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = runCatching {
                windowManager.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
            }.getOrNull()
            if (insets != null) return StripInsets(insets.top.coerceAtLeast(0), insets.bottom.coerceAtLeast(0))
        }
        val usable = runCatching {
            val manager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = manager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
            DisplayMetrics().also { display.getMetrics(it) }
        }.getOrNull() ?: return StripInsets(0, 0)
        val real = realDisplayMetrics(appContext)
        val fallback = deriveFallbackInsets(
            realWidthPx = real.widthPixels,
            realHeightPx = real.heightPixels,
            usableWidthPx = usable.widthPixels,
            usableHeightPx = usable.heightPixels,
            statusBarPx = statusBarHeightPx(appContext),
        )
        return StripInsets(fallback.topPx, fallback.bottomPx)
    }

    private fun attach(placement: StripPlacement): StripWindowHandle? {
        var owner: OverlayLifecycleOwner? = null
        val attached = runCatching {
            val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(
                placement.widthPx,
                placement.heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = placement.xPx
                y = placement.yPx
            }
            val lifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
            owner = lifecycleOwner
            val view = ComposeView(appContext).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
                setViewTreeLifecycleOwner(lifecycleOwner)
                setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                setContent { StripWindowContent() }
            }
            windowManager.addView(view, params)
            val handle = StripWindowHandle(windowManager, view, lifecycleOwner, params)
            window = handle
            handle
        }
        return attached.getOrElse { error ->
            // WindowManager.addView throws BadTokenException, InvalidDisplayException,
            // SecurityException or IllegalStateException for a revoked overlay permission, dead
            // display or stale window: any of them keeps the strip hidden (fail-closed), and
            // fatal Errors still propagate.
            if (error is Error) throw error
            Log.e(TAG, "strip window attach failed", error)
            owner?.onDestroy()
            null
        }
    }

    private fun updateLayout(handle: StripWindowHandle, placement: StripPlacement) {
        val params = handle.params
        val moved = params.x != placement.xPx || params.y != placement.yPx
        val resized = params.width != placement.widthPx || params.height != placement.heightPx
        if (!moved && !resized) return
        params.x = placement.xPx
        params.y = placement.yPx
        params.width = placement.widthPx
        params.height = placement.heightPx
        val update = runCatching { handle.windowManager.updateViewLayout(handle.view, params) }
        update.onFailure { error ->
            // A stale/removed window or rejected display leaves the last layout in place; the
            // next poll retries and no failure reaches the Notifier.
            Log.w(TAG, "strip window move failed: ${error.message}")
        }
    }

    @Composable
    private fun StripWindowContent() {
        val presentation by state.collectAsState()
        BYDMateOverlayTheme(context = appContext, applyFontScale = true) {
            val current = presentation ?: return@BYDMateOverlayTheme
            val progress = rememberStripRingProgress(current)
            StripViews(
                presentation = current,
                progress = progress,
                onAction = { onActionTapped(current) },
                onClose = { listener?.onCloseTapped() },
            )
        }
    }

    /** Routes the strip's single action button: Call back on a missed call, Play otherwise. */
    private fun onActionTapped(presentation: StripPresentation) {
        val taps = listener ?: return
        if (presentation.view.hasCallBack) taps.onCallBackTapped() else taps.onPlayTapped()
    }
}

/** Display profile and full-display fallback geometry of the strip window, cached until a configuration change. */
private data class StripDisplay(
    val profile: CardDisplayProfile,
    val fallbackGeometry: OverlayGeometry,
)

/** System-bar insets of the full display in pixels. */
private data class StripInsets(val topPx: Int, val bottomPx: Int)

/** Application-overlay window carrying the strip; [destroy] removes the view before the lifecycle owner. */
private class StripWindowHandle(
    val windowManager: WindowManager,
    val view: ComposeView,
    val owner: OverlayLifecycleOwner,
    val params: WindowManager.LayoutParams,
) {
    @Suppress("TooGenericExceptionCaught") // window may already be gone (activity teardown races)
    fun destroy() {
        try {
            windowManager.removeView(view)
        } catch (e: RuntimeException) {
            Log.w(TAG, "strip window remove failed", e)
        }
        owner.onDestroy()
    }
}

/**
 * Drives the close ring from the strip's countdown: the ring is `remainingMs / totalMs` and drains
 * frame by frame; a new presentation id restarts it from the spec's full count. The phase is
 * anchored to [StripView.startedAtMs] on the same monotonic clock as the expiry timer, so a late
 * window attach does not make the ring lag the countdown. The returned provider is read in the
 * draw phase, so the ticker redraws only the ring and never recomposes the strip. The loop ends
 * once the ring reaches 0 (the [Notifier] owns expiry).
 */
@Composable
private fun rememberStripRingProgress(presentation: StripPresentation): () -> Float {
    val view = presentation.view
    val countdown = view.countdown
    val progress = remember(view.presentationId) {
        mutableFloatStateOf(ringProgressOf(countdown.totalMs, countdown.remainingMs))
    }
    LaunchedEffect(view.presentationId, countdown.totalMs, countdown.remainingMs, countdown.counting, view.startedAtMs) {
        progress.floatValue = ringProgressAt(view)
        if (!countdown.counting || countdown.totalMs <= 0L) return@LaunchedEffect
        while (progress.floatValue > 0f) {
            withFrameNanos { }
            progress.floatValue = ringProgressAt(view)
        }
    }
    return { progress.floatValue }
}

private fun ringProgressAt(view: StripView): Float {
    val totalMs = view.countdown.totalMs
    val elapsedMs = SystemClock.elapsedRealtime() - view.startedAtMs
    return ringProgressOf(totalMs, view.countdown.remainingMs - elapsedMs)
}

private fun ringProgressOf(totalMs: Long, remainingMs: Long): Float {
    if (totalMs <= 0L) return 0f
    return (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
}

/** Display profile of the strip window: the real display size, falling back to the app-area metrics. */
private fun displayProfileOf(context: Context): CardDisplayProfile {
    val real = realDisplayMetrics(context)
    return CardDisplayProfile(real.widthPixels, real.heightPixels, context.resources.displayMetrics.density)
}

/** Real display bounds in pixels, or the app-area metrics when the display cannot be read. */
@Suppress("DEPRECATION") // Display.getRealMetrics: minSdk 29 predates the WindowMetrics API (30)
private fun realDisplayMetrics(context: Context): DisplayMetrics {
    val fallback = context.resources.displayMetrics
    val real = DisplayMetrics()
    val read = runCatching {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return@runCatching false
        val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching false
        display.getRealMetrics(real)
        real.widthPixels > 0 && real.heightPixels > 0
    }.getOrDefault(false)
    return if (read) real else fallback
}

/** Status-bar height in pixels: the framework `status_bar_height` dimension, or [FALLBACK_STATUS_BAR_DP] dp. */
@SuppressLint("DiscouragedApi") // status_bar_height is not in the public android.R.dimen API
private fun statusBarHeightPx(context: Context): Int {
    val resources = context.resources
    val id = runCatching { resources.getIdentifier("status_bar_height", "dimen", "android") }.getOrDefault(0)
    val heightPx = if (id > 0) runCatching { resources.getDimensionPixelSize(id) }.getOrNull() else null
    return heightPx?.takeIf { it > 0 } ?: (FALLBACK_STATUS_BAR_DP * resources.displayMetrics.density).roundToInt()
}

private const val FALLBACK_STATUS_BAR_DP = 24
private const val TAG = "NotificationStrip"
private const val POLL_MS = 100L
