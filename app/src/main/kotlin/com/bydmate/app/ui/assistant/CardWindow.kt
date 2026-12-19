package com.bydmate.app.ui.assistant

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.CardTapListener
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The single overlay window of the assistant cards (Section 4.11), implementing the Stage's
 * [CardSurface] port.
 *
 * One card is shown at a time in one `TYPE_APPLICATION_OVERLAY` window sized to the card: the
 * window is not focusable and not touch-modal, and its flags let touches outside the card reach
 * the navigation underneath. [showCard] attaches or reuses the window and fades the new card in
 * (180 ms, alpha only); [hideCard] marks the card hidden so taps stop counting and fades it out
 * (150 ms) before the window is removed. [updateCountdown] drives the close ring from the
 * Stage's remaining time; a paused countdown holds the ring where it is.
 *
 * [onAnchor] is fed the current overlay geometry by the voice overlay; geometry loss or less than
 * 120 dp of room below the anchor dismisses the card, and an updated anchor moves/resizes the
 * existing window without restarting the ring. It is called with the current geometry before the
 * first [showCard] and again on every anchor change. A card shown before any anchor is held
 * pending and presented once [onAnchor] delivers a non-null geometry (until then, or when it has
 * no room below the anchor, or without the overlay permission (`Settings.canDrawOverlays`), it
 * is logged and stays hidden — [CardSurface.showCard] returns Unit, so the Stage cannot observe
 * the drop). A card hidden while pending is not presented later.
 * Taps are reported to [listener] on the main thread and only while the card is visible; the
 * window never calls the Stage.
 *
 * All entry points may be called from any thread; the work is posted to the main looper.
 */
@Singleton
class CardWindow @Inject constructor(
    @ApplicationContext private val context: Context,
) : CardSurface {
    /** Receives card taps (P2-U4 bridge); read on the main thread at tap time, so it may be set late. */
    @Volatile
    var listener: CardTapListener? = null

    private val main = Handler(Looper.getMainLooper())
    private val state = MutableStateFlow<CardPresentation?>(null)
    private var geometry: OverlayGeometry? = null
    private var window: WindowHandle? = null
    private var windowLayout: CardWindowLayout? = null
    /** A card shown before any anchor arrived; presented as soon as [applyGeometry] gets one. */
    private var pendingShow: Pair<CardSpec, CardCountdown>? = null

    @Volatile
    private var measured: CardContentMeasure? = null

    override fun showCard(card: CardSpec, countdown: CardCountdown) = onMain(main) { showLocked(card, countdown) }

    override fun updateCountdown(cardId: String, countdown: CardCountdown) = onMain(main) {
        val current = state.value
        if (current != null && current.card.id == cardId) {
            state.value = current.copy(countdown = countdown)
        } else {
            pendingShow?.takeIf { it.first.id == cardId }?.let { pending ->
                pendingShow = pending.first to countdown
            }
        }
    }

    override fun hideCard(cardId: String, reason: CardHideReason) = onMain(main) {
        val current = state.value
        if (current == null) {
            if (pendingShow?.first?.id == cardId) pendingShow = null
            return@onMain
        }
        if (current.card.id != cardId || current.hidden) return@onMain
        Log.d(TAG, "hideCard($cardId, ${reason.wire})")
        state.value = current.copy(hidden = true)
    }

    /**
     * Places the card below the overlay anchor: `x` from [geometry], bottom below the lower of
     * the pill and dialog plus 8 dp, clamped to the screen. `null` means the voice overlay lost
     * its anchor: the visible card is dismissed at once (no fade) and a pending show is cleared.
     *
     * Preferred before the first [showCard] (P2-U4 feeds it the voice overlay's current
     * geometry at startup and on every change). A show that arrives before any anchor is held
     * pending and presented once the first non-null geometry arrives ([hideCard] clears it).
     */
    internal fun onAnchor(geometry: OverlayGeometry?) = onMain(main) { applyGeometry(geometry) }

    /**
     * Last measured size of the visible card in pixels, or null when no card is attached. Read by
     * the debug fixture to log the fit check; safe to call from any thread.
     */
    internal fun lastMetrics(): CardWindowMetrics? {
        val current = state.value ?: return null
        val currentLayout = windowLayout ?: return null
        val content = measured?.takeIf { it.cardId == current.card.id } ?: return null
        val profile = displayProfileOf(context)
        return CardWindowMetrics(
            cardId = current.card.id,
            screenWidthPx = profile.widthPx,
            screenHeightPx = profile.heightPx,
            density = profile.density,
            fontScale = context.resources.configuration.fontScale,
            xPx = currentLayout.xPx,
            yPx = currentLayout.yPx,
            widthPx = currentLayout.widthPx,
            maxHeightPx = currentLayout.maxHeightPx,
            contentWidthPx = content.widthPx,
            contentHeightPx = content.heightPx,
            titleMaxLines = current.titleMaxLines,
        )
    }

    private fun showLocked(card: CardSpec, countdown: CardCountdown) {
        val anchor = geometry
        val profile = displayProfileOf(context)
        val targetLayout = anchor?.let { computeAssistantCardLayout(it, profile, card.kind) } ?: run {
            if (anchor == null) {
                // Retry once the anchor arrives (applyGeometry presents the pending card).
                pendingShow = card to countdown
                Log.w(TAG, "showCard(${card.id}): no anchor yet (onAnchor was not called); waiting for the anchor")
            } else {
                Log.w(TAG, "showCard(${card.id}): no room below the anchor; card stays hidden")
            }
            return
        }
        pendingShow = null
        if (window == null && !attachWindow(targetLayout)) return
        windowLayout = targetLayout
        window?.let { updateWindowLayout(it, targetLayout) }
        measured = null
        state.value = CardPresentation(
            card = card,
            countdown = countdown,
            strings = cardStrings(context),
            cardTextSize = readCardTextSize(context),
            titleMaxLines = CardLayoutProfile.of(profile).titleMaxLines,
            maxHeightPx = targetLayout.maxHeightPx,
            hidden = false,
        )
    }

    private fun applyGeometry(newGeometry: OverlayGeometry?) {
        geometry = newGeometry
        val current = state.value
        if (newGeometry == null) {
            pendingShow = null
            dismiss()
            return
        }
        if (current == null) {
            val pending = pendingShow ?: return
            pendingShow = null
            showLocked(pending.first, pending.second)
            return
        }
        val profile = displayProfileOf(context)
        val nextLayout = computeAssistantCardLayout(newGeometry, profile, current.card.kind) ?: run {
            dismiss()
            return
        }
        windowLayout = nextLayout
        window?.let { updateWindowLayout(it, nextLayout) }
        val titleMaxLines = CardLayoutProfile.of(profile).titleMaxLines
        if (current.maxHeightPx != nextLayout.maxHeightPx || current.titleMaxLines != titleMaxLines) {
            state.value = current.copy(maxHeightPx = nextLayout.maxHeightPx, titleMaxLines = titleMaxLines)
        }
    }

    private fun dismiss() {
        window?.destroy()
        window = null
        windowLayout = null
        measured = null
        state.value = null
    }

    @Suppress("TooGenericExceptionCaught") // window-manager boundary: an attach failure leaves no window
    private fun attachWindow(target: CardWindowLayout): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW is not granted; card stays hidden")
            return false
        }
        var owner: OverlayLifecycleOwner? = null
        return try {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(
                target.widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = target.xPx
                y = target.yPx
            }
            val lifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
            owner = lifecycleOwner
            val view = ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
                setViewTreeLifecycleOwner(lifecycleOwner)
                setViewTreeSavedStateRegistryOwner(lifecycleOwner)
                setContent { CardWindowContent() }
            }
            windowManager.addView(view, params)
            window = WindowHandle(windowManager, view, lifecycleOwner, params)
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "card window attach failed", e)
            owner?.onDestroy()
            false
        }
    }

    @Composable
    private fun CardWindowContent() {
        val presentation by state.collectAsState()
        BYDMateOverlayTheme(context = context, applyFontScale = true) {
            val current = presentation ?: return@BYDMateOverlayTheme
            val alpha = remember { Animatable(0f) }
            val ringProgress = rememberRingProgress(current)
            val taps = rememberCardTapCallbacks(state, listener = { listener })
            LaunchedEffect(current.card.id, current.hidden) {
                if (current.hidden) {
                    alpha.animateTo(0f, tween(durationMillis = HIDE_FADE_MS, easing = FastOutSlowInEasing))
                    // Ignore the completion when a new card replaced this one during the fade.
                    val shown = state.value
                    if (shown != null && shown.card.id == current.card.id && shown.hidden) dismiss()
                } else {
                    alpha.snapTo(0f)
                    alpha.animateTo(1f, tween(durationMillis = SHOW_FADE_MS, easing = FastOutSlowInEasing))
                }
            }
            val maxHeightDp = with(LocalDensity.current) { current.maxHeightPx.toDp() }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeightDp)
                    .graphicsLayer { this.alpha = alpha.value },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight(unbounded = true, align = Alignment.Top)
                        .onGloballyPositioned { coordinates ->
                            val shown = state.value
                            if (shown != null && shown.card.id == current.card.id) {
                                measured = CardContentMeasure(shown.card.id, coordinates.size.width, coordinates.size.height)
                            }
                        },
                ) {
                    CardScale(current.cardTextSize) {
                        AssistantCardView(
                            card = current.card,
                            ringProgress = ringProgress,
                            strings = current.strings,
                            titleMaxLines = current.titleMaxLines,
                            onEntityButton = taps.onEntityButton,
                            onInfoButton = taps.onInfoButton,
                            onListRow = taps.onListRow,
                            onConfirmationButton = taps.onConfirmationButton,
                            onClose = taps.onClose,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The attached overlay window: its Compose view, lifecycle owner and layout parameters. [destroy]
 * removes the view before destroying the owner, matching the overlay lifecycle recipe.
 */
private class WindowHandle(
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
            Log.w(TAG, "card window remove failed", e)
        }
        owner.onDestroy()
    }
}

/** Measured size of the visible card; `fits` compares the content height with the height cap. */
internal data class CardWindowMetrics(
    val cardId: String,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val density: Float,
    val fontScale: Float,
    val xPx: Int,
    val yPx: Int,
    val widthPx: Int,
    val maxHeightPx: Int,
    val contentWidthPx: Int,
    val contentHeightPx: Int,
    val titleMaxLines: Int,
) {
    /** True when the natural card content fits inside the height cap (no clipping). */
    val fits: Boolean get() = contentHeightPx <= maxHeightPx
}

/** One shown card plus everything its render needs, captured at show time. */
private data class CardPresentation(
    val card: CardSpec,
    val countdown: CardCountdown,
    val strings: CardStrings,
    val cardTextSize: CardTextSize,
    val titleMaxLines: Int,
    val maxHeightPx: Int,
    val hidden: Boolean,
)

private data class CardContentMeasure(val cardId: String, val widthPx: Int, val heightPx: Int)

/** Tap relays forwarded to [CardWindow.listener]; functions, so the holder needs no stability. */
private class CardTapCallbacks(
    val onEntityButton: (EntityCardButton) -> Unit,
    val onInfoButton: (InfoCardButton) -> Unit,
    val onListRow: (ListCardRow) -> Unit,
    val onConfirmationButton: (ConfirmationCardButton) -> Unit,
    val onClose: () -> Unit,
)

private const val TAG = "CardWindow"
private const val SHOW_FADE_MS = 180
private const val HIDE_FADE_MS = 150
private const val NANOS_PER_MILLI = 1_000_000L

private fun onMain(handler: Handler, action: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) action() else handler.post(action)
}

/**
 * Display profile of the screen the card is shown on: the real display size so the height cap and
 * width rules are a fraction of the whole screen, falling back to the app-area metrics when the
 * display service is unavailable.
 */
private fun displayProfileOf(context: Context): CardDisplayProfile {
    val metrics = context.resources.displayMetrics
    val real = realDisplaySizePx(context) ?: return CardDisplayProfile(metrics.widthPixels, metrics.heightPixels, metrics.density)
    return CardDisplayProfile(real.first, real.second, metrics.density)
}

@Suppress("DEPRECATION") // Display.getRealMetrics: minSdk 29 predates the WindowMetrics API (30)
private fun realDisplaySizePx(context: Context): Pair<Int, Int>? {
    val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
    val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
    val real = DisplayMetrics()
    display.getRealMetrics(real)
    return if (real.widthPixels > 0 && real.heightPixels > 0) real.widthPixels to real.heightPixels else null
}

private fun readCardTextSize(context: Context): CardTextSize =
    AssistantSettings.from(context.applicationContext).cardTextSize()

@Suppress("TooGenericExceptionCaught") // window-manager boundary: a stale window must not crash the caller
private fun updateWindowLayout(handle: WindowHandle, target: CardWindowLayout) {
    val params = handle.params
    if (params.x == target.xPx && params.y == target.yPx && params.width == target.widthPx) return
    params.x = target.xPx
    params.y = target.yPx
    params.width = target.widthPx
    try {
        handle.windowManager.updateViewLayout(handle.view, params)
    } catch (e: RuntimeException) {
        Log.w(TAG, "card window update failed", e)
    }
}

/** Visual ring progress in 0..1; a non-positive [totalMs] has no ring fill. */
private fun ringProgressOf(totalMs: Long, remainingMs: Long): Float {
    if (totalMs <= 0L) return 0f
    return (remainingMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
}

/**
 * Drives the close ring from the Stage's countdown: the ring is `remainingMs / totalMs` and
 * drains frame by frame while the countdown is counting and not paused; a paused or hidden
 * card holds the ring. Keyed on the card id, so a new card restarts the ring and an anchor
 * change does not.
 *
 * The returned provider reads the frame state; the ring invokes it in the draw phase, so the
 * ticker only redraws the close ring and never recomposes the card. The loop ends once the ring
 * reaches 0 (Stage owns expiry, so an empty ring stays empty until the card is hidden).
 */
@Composable
private fun rememberRingProgress(presentation: CardPresentation): () -> Float {
    val cardId = presentation.card.id
    val countdown = presentation.countdown
    val running = countdown.counting && !countdown.paused && !presentation.hidden
    val progress = remember(cardId) {
        mutableFloatStateOf(ringProgressOf(countdown.totalMs, countdown.remainingMs))
    }
    LaunchedEffect(cardId, countdown.totalMs, countdown.remainingMs, running) {
        progress.floatValue = ringProgressOf(countdown.totalMs, countdown.remainingMs)
        if (!running || countdown.totalMs <= 0L) return@LaunchedEffect
        val startNanos = withFrameNanos { it }
        while (progress.floatValue > 0f) {
            val nowNanos = withFrameNanos { it }
            val elapsedMs = (nowNanos - startNanos) / NANOS_PER_MILLI
            progress.floatValue = ringProgressOf(countdown.totalMs, countdown.remainingMs - elapsedMs)
        }
    }
    return { progress.floatValue }
}

/** Reports a tap only while the card with [cardId] is still visible; taps during fade-out are dropped. */
private fun forwardTap(state: StateFlow<CardPresentation?>, cardId: String, action: () -> Unit) {
    val current = state.value ?: return
    if (current.card.id == cardId && !current.hidden) action()
}

/**
 * Tap relays to the card window's listener, remembered so they are not re-created on every
 * recomposition. Each relay reads the current presentation and [listener] when tapped, so a tap
 * during fade-out is dropped by [forwardTap] and a hidden card can never be reported.
 */
@Composable
private fun rememberCardTapCallbacks(
    state: StateFlow<CardPresentation?>,
    listener: () -> CardTapListener?,
): CardTapCallbacks = remember {
    CardTapCallbacks(
        onEntityButton = { button ->
            val card = state.value?.card
            if (card is EntityCard) forwardTap(state, card.id) { listener()?.onEntityButtonTapped(card, button) }
        },
        onInfoButton = { button ->
            val card = state.value?.card
            if (card is InfoCard) forwardTap(state, card.id) { listener()?.onInfoButtonTapped(card, button) }
        },
        onListRow = { row ->
            val card = state.value?.card
            if (card is ListCard) forwardTap(state, card.id) { listener()?.onListRowTapped(card, row) }
        },
        onConfirmationButton = { button ->
            val card = state.value?.card
            if (card is ConfirmationCard) {
                forwardTap(state, card.id) { listener()?.onConfirmationButtonTapped(card, button) }
            }
        },
        onClose = {
            state.value?.card?.let { card ->
                forwardTap(state, card.id) { listener()?.onCloseTapped(card) }
            }
        },
    )
}
