@file:Suppress("TooManyFunctions")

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
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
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
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.CardSurfaceEvent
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
 * [showCard] places the card at the user's preferred side of the pill/dialog
 * ([AssistantSettings.cardPosition]) and falls back to the side with more room. The window wraps
 * the card's content up to the height cap, beyond which the card body scrolls; the side and
 * position are re-evaluated once the content is measured. The card is draggable by touch (by its
 * header while the body scrolls); the drag offset lives in memory only, is clamped inside the safe
 * screen area on every move, size change and anchor update, and keeps a dragged card where the
 * driver put it when its content height changes.
 *
 * Every card but a confirmation offers the driver a pause of the auto-dismiss countdown, reported
 * through [CardTapListener.onPauseToggled].
 *
 * Entity and info cards carrying an `imageRef` show a fixed-height image slot whose tier is
 * frozen when the card is shown; the window content loads the image off the main thread, and
 * image state changes never move the window, re-attach the view, restart the fade or ring, or
 * emit surface events. A tap on a ready image opens the fullscreen [CardImageViewer], reported
 * through [CardTapListener.onImageViewerChanged] and closed when the card is hidden or replaced.
 *
 * [onAnchor] is fed the current overlay geometry by the voice overlay; until the overlay was
 * shown once, cards are placed against [fallbackOverlayGeometry]. [showCard] checks the card
 * surface's preconditions synchronously on the calling thread — the overlay permission
 * (`Settings.canDrawOverlays`) and a feasible placement around the anchor —
 * and returns false when one is missing or when an inline main-thread attach fails, so the Stage
 * reports the card dropped instead of shown. Otherwise it returns true and reports the outcome
 * through the `onEvent` callback: [CardSurfaceEvent.Attached] once the window holds the card
 * (before the call returns on the main thread, later on the main thread when the show was
 * posted), [CardSurfaceEvent.AttachFailed] when that posted attach fails or is cancelled by
 * [hideCard] (or a newer show) before the main thread runs it, and [CardSurfaceEvent.Dismissed]
 * before an anchor geometry update destroys the still-visible card.
 * [lastAnchor] keeps the last non-null geometry: a null geometry (the overlay hid when the
 * voice session ended) is ignored and does not dismiss a visible card, so cards live for their
 * Card time after the session ends (Section 4.10). A non-null update moves/resizes the window
 * without restarting the ring, re-applying the drag offset; only a non-null anchor with no room
 * on any side dismisses the card (see [onAnchor]). Taps are reported to [listener] on the
 * main thread and only while the card is visible; the window never calls the Stage directly. The
 * surface callback runs on the main thread and must not block.
 *
 * All entry points may be called from any thread: the [showCard] precondition check runs on the
 * caller's thread against [currentAnchor], and window work is posted to the main looper.
 */
@Singleton
class CardWindow @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AssistantSettings,
) : CardSurface {
    /**
     * Builds the window against the same `voice` preferences [AssistantSettings] reads, for
     * harnesses and tests that construct it without the Hilt graph.
     */
    constructor(context: Context) : this(context, AssistantSettings.from(context.applicationContext))

    /** Receives card taps (P2-U4 bridge); read on the main thread at tap time, so it may be set late. */
    @Volatile
    var listener: CardTapListener? = null

    private val main = Handler(Looper.getMainLooper())
    private val state = MutableStateFlow<CardPresentation?>(null)

    // Token of the show currently posted to the main looper, if any. Cancelled synchronously by
    // hideCard() and superseded by a newer show so a dropped candidate can never attach later.
    private val postedShowLock = Any()
    private var pendingPostedShow: PendingPostedShow? = null

    /**
     * Last non-null overlay geometry. Kept when the overlay hides ([onAnchor] with null), so a
     * card shown while the voice overlay was up outlives the voice session for its Card time
     * (Section 4.10); written on the main thread and read from any thread by [showCard].
     */
    @Volatile
    private var lastAnchor: OverlayGeometry? = null
    private var window: WindowHandle? = null
    private var windowLayout: CardWindowLayout? = null

    /** Geometry-derived layout of the current card before the user's drag offset; main thread only. */
    private var baseLayout: CardWindowLayout? = null

    /** Display profile the current card was laid out against, reused while dragging; main thread only. */
    private var activeProfile: CardDisplayProfile? = null

    /** Memoizes [displayProfileOf] for [lastMetrics] reads keyed by the screen configuration. */
    private val displayProfiles = DisplayProfileCache()

    /**
     * In-memory drag offset in pixels from [baseLayout], applied on top of the anchor placement
     * and clamped to the safe screen bounds. Never persisted; reset when a new card is shown and
     * cleared by [dismiss] when the card is gone. Main thread only.
     */
    private var dragOffsetXPx = 0f
    private var dragOffsetYPx = 0f

    /** Natural content height of the current card once composed, or null before; main thread only. */
    private var contentHeightPx: Int? = null

    /** The car's camera view is on screen, see [onCameraActive]; main thread only. */
    private var isCameraActive = false

    /** Owner of the one fullscreen image viewer; main thread only. */
    private val imageViewing = CardImageViewing(context) { listener }

    /** Callback of the card attached (or being shown) in the window; main thread only. */
    private var surfaceCallback: SurfaceCallback? = null

    @Volatile
    private var measured: CardContentMeasure? = null

    override fun showCard(
        card: CardSpec,
        countdown: CardCountdown,
        onEvent: (CardSurfaceEvent) -> Unit,
    ): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "showCard(${card.id}): SYSTEM_ALERT_WINDOW is not granted; card not shown")
            return false
        }
        val profile = displayProfileOf(context)
        if (cardLayoutFor(settings, currentAnchor(profile), profile, card.kind) == null) {
            Log.w(TAG, "showCard(${card.id}): no room for a card around the anchor; card not shown")
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            synchronized(postedShowLock) { pendingPostedShow = null }
            return showLocked(card, countdown, profile, onEvent)
        }
        val posted = synchronized(postedShowLock) {
            PendingPostedShow(card.id).also { pendingPostedShow = it }
        }
        main.post {
            val claimed = synchronized(postedShowLock) {
                val isPending = pendingPostedShow === posted
                if (isPending) pendingPostedShow = null
                isPending
            }
            if (!claimed || !showLocked(card, countdown, profile, onEvent)) {
                onEvent(CardSurfaceEvent.AttachFailed(card.id))
            }
        }
        return true
    }

    override fun updateCountdown(cardId: String, countdown: CardCountdown) = onMain(main) {
        val current = state.value
        if (current != null && current.card.id == cardId) {
            state.value = current.copy(countdown = countdown)
        }
    }

    /** Always posted, so an update never overtakes a show still waiting on the main looper. */
    override fun updateCard(card: CardSpec) {
        main.post {
            val current = state.value ?: return@post
            if (current.card.id == card.id && !current.hidden) state.value = current.copy(card = card)
        }
    }

    override fun hideCard(cardId: String, reason: CardHideReason) {
        // Revoke a posted show before its runnable can claim it; done synchronously so a hide
        // from any thread wins even when its own main-thread work queues behind that show.
        synchronized(postedShowLock) {
            if (pendingPostedShow?.cardId == cardId) pendingPostedShow = null
        }
        onMain(main) {
            // Only the callback of the hidden card is released: hiding the card this one replaced
            // must not drop the live callback of its replacement.
            if (surfaceCallback?.cardId == cardId) surfaceCallback = null
            val current = state.value ?: return@onMain
            if (current.card.id != cardId || current.hidden) return@onMain
            Log.d(TAG, "hideCard($cardId, ${reason.wire})")
            imageViewing.close()
            state.value = current.copy(hidden = true)
        }
    }

    /**
     * Places the card at the user's preferred side of the overlay anchor (below, above, left or
     * right, falling back to the side with the most room), clamped to the safe screen area;
     * the last drag offset is re-applied on top of the new anchor placement and re-normalized when
     * the new bounds clamp it. [geometry] is remembered as the last-known anchor: a `null` (the
     * voice overlay hid when the voice session ended) is ignored and never dismisses a visible
     * card, so the card lives out its Card time (Section 4.10). A non-null geometry moves/resizes
     * a visible window, dismissing it only when no side of the new anchor has room: a visible card
     * (not fading out) is reported [CardSurfaceEvent.Dismissed] first, with its callback released
     * so a re-entrant hide cannot report twice, so the Stage hides a card the driver can no longer
     * see; lastAnchor stays at the no-room anchor, so a later showCard refuses until a roomier
     * anchor arrives.
     *
     * Fed the voice overlay's current geometry at startup and on every change (P2-U4). Cards
     * shown before the first non-null geometry use [fallbackOverlayGeometry] and move to the
     * overlay once it reports one.
     */
    internal fun onAnchor(geometry: OverlayGeometry?) = onMain(main) {
        if (geometry == null) {
            // The voice overlay hid (its geometry is null while hidden): keep the last-known
            // anchor so a visible card is not dismissed and lives out its Card time (Section 4.10).
            return@onMain
        }
        lastAnchor = geometry
        val current = state.value ?: return@onMain
        val profile = displayProfileOf(context)
        val base = cardLayoutFor(settings, geometry, profile, current.card.kind, contentHeightPx) ?: run {
            if (!current.hidden) {
                val callback = surfaceCallback?.takeIf { it.cardId == current.card.id }
                surfaceCallback = null
                callback?.onEvent(CardSurfaceEvent.Dismissed(current.card.id))
            }
            dismiss()
            return@onMain
        }
        applyPlacement(current, base, geometry, profile)
    }

    /**
     * The car's camera view opened or closed. While it is open the image viewer is closed and the
     * card is out of the way; it returns afterwards. A confirmation card stays: a spoken answer may
     * act on it, so the driver must be able to see it.
     */
    internal fun onCameraActive(active: Boolean) = onMain(main) {
        isCameraActive = active
        if (active) imageViewing.close()
        applyCameraVisibility(state.value?.card ?: return@onMain)
    }

    /** The geometry cards are placed against: [lastAnchor], or the bare screen before there is one. */
    private fun currentAnchor(profile: CardDisplayProfile): OverlayGeometry =
        lastAnchor ?: fallbackOverlayGeometry(context, profile)

    private fun applyCameraVisibility(card: CardSpec) {
        val isCovered = isCameraActive && card.kind != VisibleCardKind.CONFIRMATION
        window?.view?.visibility = if (isCovered) View.GONE else View.VISIBLE
    }

    /**
     * Moves the window to [base] plus the drag offset, clamped to the safe area, and hands the
     * resulting height cap and title budget to the content. Main thread only.
     */
    private fun applyPlacement(
        current: CardPresentation,
        base: CardWindowLayout,
        anchor: OverlayGeometry,
        profile: CardDisplayProfile,
    ) {
        baseLayout = base
        activeProfile = profile
        val placement = placeCardLayout(base, anchor, profile, dragOffsetXPx, dragOffsetYPx)
        dragOffsetXPx = placement.offsetXPx
        dragOffsetYPx = placement.offsetYPx
        val nextLayout = placement.layout
        windowLayout = nextLayout
        window?.let { updateWindowLayout(it, nextLayout) }
        val titleMaxLines = CardLayoutProfile.of(profile).titleMaxLines
        if (current.maxHeightPx != nextLayout.maxHeightPx || current.titleMaxLines != titleMaxLines) {
            state.value = current.copy(maxHeightPx = nextLayout.maxHeightPx, titleMaxLines = titleMaxLines)
        }
    }

    /**
     * Records the measured size of the card [cardId] and, when its natural height changed, places
     * the window again: on the side that now suits it, or, once dragged, where the driver left it.
     */
    private fun onContentMeasured(cardId: String, size: IntSize) {
        val current = state.value ?: return
        if (current.card.id != cardId || current.hidden) return
        measured = CardContentMeasure(cardId, size.width, size.height)
        if (size.height == contentHeightPx) return
        contentHeightPx = size.height
        val profile = activeProfile ?: return
        val anchor = currentAnchor(profile)
        val base = cardLayoutFor(settings, anchor, profile, current.card.kind, size.height) ?: return
        val shown = windowLayout
        val isDragged = dragOffsetXPx != 0f || dragOffsetYPx != 0f
        if (isDragged && shown != null) {
            // The base depends on the height: re-express the position on screen against the new
            // base, so neither this measure nor the next anchor update moves the card.
            dragOffsetXPx = (shown.xPx - base.xPx).toFloat()
            dragOffsetYPx = (shown.yPx - base.yPx).toFloat()
        }
        applyPlacement(current, base, anchor, profile)
    }

    /**
     * Last measured size of the visible card in pixels, or null when no card is attached. Read by
     * the debug fixture to log the fit check; safe to call from any thread.
     */
    internal fun lastMetrics(): CardWindowMetrics? {
        val current = state.value ?: return null
        val currentLayout = windowLayout ?: return null
        val content = measured?.takeIf { it.cardId == current.card.id } ?: return null
        val profile = displayProfiles.of(DisplayProfileKey.of(context)) { displayProfileOf(context) }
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

    /**
     * Shows [card] in the attached (or newly attached) window. Main thread only; returns false
     * when the anchor no longer leaves room or the window could not be attached (logged), leaving
     * any previously visible card and its callback untouched. On success the callback is stored
     * and [CardSurfaceEvent.Attached] is reported after the window state holds the card.
     */
    private fun showLocked(
        card: CardSpec,
        countdown: CardCountdown,
        profile: CardDisplayProfile,
        onEvent: (CardSurfaceEvent) -> Unit,
    ): Boolean {
        val anchor = currentAnchor(profile)
        val targetLayout = cardLayoutFor(settings, anchor, profile, card.kind) ?: run {
            Log.w(TAG, "showCard(${card.id}): no room for a card around the anchor; card stays hidden")
            return false
        }
        val placement = placeCardLayout(targetLayout, anchor, profile, 0f, 0f)
        val placed = placement.layout
        if (window == null) window = attachCardWindow(context, placed) { CardWindowContent() } ?: return false
        applyCameraVisibility(card)
        imageViewing.close()
        contentHeightPx = null
        dragOffsetXPx = 0f
        dragOffsetYPx = 0f
        baseLayout = targetLayout
        activeProfile = profile
        windowLayout = placed
        window?.let { updateWindowLayout(it, placed) }
        measured = null
        surfaceCallback = SurfaceCallback(card.id, onEvent)
        val titleMaxLines = CardLayoutProfile.of(profile).titleMaxLines
        val cardTextSize = readCardTextSize(settings)
        val textScale = CardImageBudget.effectiveTextScale(
            fontScale = context.resources.configuration.fontScale,
            cardTextSize = cardTextSize,
        )
        val density = profile.density.takeIf { it > 0f && it.isFinite() } ?: 1f
        // Frozen with the presentation: anchor updates never re-budget the image slot.
        val imageSlotHeightDp = CardImageBudget.slotHeightDp(
            card = card,
            titleMaxLines = titleMaxLines,
            effectiveTextScale = textScale,
            // The screen cap, not this side's room: the card may change sides once measured.
            maxHeightDp = cardHeightCapPx(profile.heightPx, card.kind) / density,
        )
        state.value = CardPresentation(
            card = card,
            countdown = countdown,
            strings = cardStrings(context),
            cardTextSize = cardTextSize,
            titleMaxLines = titleMaxLines,
            maxHeightPx = placed.maxHeightPx,
            imageSlotHeightDp = imageSlotHeightDp,
            hidden = false,
        )
        // Emitted after the state holds the card: the callback may synchronously hide the
        // replaced card, which must already see the new presentation in place.
        onEvent(CardSurfaceEvent.Attached(card.id))
        return true
    }

    private fun dismiss() {
        imageViewing.close()
        contentHeightPx = null
        window?.destroy()
        window = null
        windowLayout = null
        baseLayout = null
        activeProfile = null
        dragOffsetXPx = 0f
        dragOffsetYPx = 0f
        surfaceCallback = null
        measured = null
        state.value = null
    }

    /**
     * Touch-drag modifier of the card window: moves the visible card by the pointer delta in
     * memory, clamped to the safe screen area. Only pointer events past the touch slop are
     * consumed, so taps still reach the card buttons and list rows.
     */
    private fun Modifier.cardDrag(cardId: String): Modifier = pointerInput(cardId) {
        detectDragGestures(
            onDrag = drag@{ change, dragAmount ->
                change.consume()
                val shown = state.value ?: return@drag
                if (shown.hidden) return@drag
                val base = baseLayout ?: return@drag
                val profile = activeProfile ?: return@drag
                val placement = placeCardLayout(
                    base = base,
                    anchor = currentAnchor(profile),
                    profile = profile,
                    offsetXPx = dragOffsetXPx + dragAmount.x,
                    offsetYPx = dragOffsetYPx + dragAmount.y,
                )
                dragOffsetXPx = placement.offsetXPx
                dragOffsetYPx = placement.offsetYPx
                if (placement.layout == windowLayout) return@drag
                windowLayout = placement.layout
                window?.let { updateWindowLayout(it, placement.layout) }
            },
        )
    }

    @Composable
    private fun CardWindowContent() {
        val presentation by state.collectAsState()
        BYDMateOverlayTheme(context = context, applyFontScale = true) {
            val current = presentation ?: return@BYDMateOverlayTheme
            val shownCard = current.card
            val imageState = if (shownCard is MessageCard) {
                rememberPictureState(shownCard.id, shownCard.content.image, current.imageSlotHeightDp)
            } else {
                rememberCardImageState(context, shownCard.id, shownCard.imageRefOrNull(), current.imageSlotHeightDp)
            }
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
                // Keyed so a replacing card starts unscrolled and reports its own size.
                key(current.card.id) {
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
                            imageState = imageState,
                            imageSlotHeight = current.imageSlotHeightDp.dp,
                            hooks = frameHooks(current, taps.onPauseChange),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun frameHooks(presentation: CardPresentation, onPauseChange: (Boolean) -> Unit): CardFrameHooks {
        val card = presentation.card
        // A confirmation's safety proposal has its own lifetime, so it cannot be paused.
        val pause = if (card is ConfirmationCard) {
            null
        } else {
            CardPauseControl(presentation.countdown.pausedByDriver, onPauseChange)
        }
        val picture = (card as? MessageCard)?.content?.image as? MessageImage.Picture
        val openRef: ((String?) -> Unit)? = card.imageRefOrNull()?.let { imageRef ->
            { description -> forwardTap(state, card.id) { imageViewing.open(card, imageRef, description) } }
        }
        val openImage = if (picture == null) {
            openRef
        } else {
            { _: String? -> forwardTap(state, card.id) { imageViewing.openPicture(card, picture) } }
        }
        return CardFrameHooks(
            pause = pause,
            dragModifier = Modifier.cardDrag(card.id),
            onMeasured = { size -> onContentMeasured(card.id, size) },
            onOpenImage = openImage,
        )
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

/**
 * Adds the card's overlay window showing [content] at [target]; null when the overlay permission
 * is missing or the window manager refuses the view (both logged). Main thread only.
 */
@Suppress("TooGenericExceptionCaught") // window-manager boundary: an attach failure leaves no window
private fun attachCardWindow(
    context: Context,
    target: CardWindowLayout,
    content: @Composable () -> Unit,
): WindowHandle? {
    if (!Settings.canDrawOverlays(context)) {
        Log.w(TAG, "SYSTEM_ALERT_WINDOW is not granted; card stays hidden")
        return null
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
            setContent(content)
        }
        windowManager.addView(view, params)
        WindowHandle(windowManager, view, lifecycleOwner, params)
    } catch (e: RuntimeException) {
        Log.e(TAG, "card window attach failed", e)
        owner?.onDestroy()
        null
    }
}

/**
 * Opens and closes the one fullscreen [CardImageViewer] of the card window, created on the first
 * image tap, and reports each opening and closing to [listener]. Main thread only.
 */
private class CardImageViewing(private val context: Context, private val listener: () -> CardTapListener?) {
    private var viewer: CardImageViewer? = null

    /** Shows the image [imageRef] of [card]; ignored while the viewer is already open. */
    fun open(card: CardSpec, imageRef: String, description: String?) =
        showInViewer(card) { viewer, onClosed -> viewer.show(imageRef, description, onClosed) }

    /** Shows the in-memory [picture] of the message card [card]; ignored while already open. */
    fun openPicture(card: CardSpec, picture: MessageImage.Picture) =
        showInViewer(card) { viewer, onClosed -> viewer.show(picture.bytes, onClosed) }

    private fun showInViewer(card: CardSpec, show: (CardImageViewer, onClosed: () -> Unit) -> Boolean) {
        val current = viewer ?: CardImageViewer(context).also { viewer = it }
        if (current.isShowing) return
        val isShown = show(current) { listener()?.onImageViewerChanged(card, false) }
        if (isShown) listener()?.onImageViewerChanged(card, true)
    }

    /** Closes the viewer when it is open. */
    fun close() {
        viewer?.dismiss()
    }
}

/** Measured size of the visible card: its window rectangle and its natural (unscrolled) content size. */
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
    /** True when the natural card content fits inside the height cap (no scrolling). */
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
    val imageSlotHeightDp: Float,
    val hidden: Boolean,
)

private data class CardContentMeasure(val cardId: String, val widthPx: Int, val heightPx: Int)

/** A show posted to the main thread, kept until its runnable claims it or [CardWindow.hideCard] revokes it. */
private class PendingPostedShow(val cardId: String)

/** The show callback of one card, kept while that card is attached (main thread only). */
private class SurfaceCallback(val cardId: String, val onEvent: (CardSurfaceEvent) -> Unit)

/** Tap relays forwarded to [CardWindow.listener]; functions, so the holder needs no stability. */
private class CardTapCallbacks(
    val onEntityButton: (EntityCardButton) -> Unit,
    val onInfoButton: (InfoCardButton) -> Unit,
    val onListRow: (ListCardRow) -> Unit,
    val onConfirmationButton: (ConfirmationCardButton) -> Unit,
    val onClose: () -> Unit,
    val onPauseChange: (Boolean) -> Unit,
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

/** Reads the user's "Card text size" setting through the injected preferences flow. */
private fun readCardTextSize(settings: AssistantSettings): CardTextSize = settings.cardTextSize()

/**
 * Computes the card placement for [kind] around [anchor] at the user's preferred side from
 * [AssistantSettings.cardPosition], falling back to the side with more room; [contentHeightPx]
 * is the measured natural height, null before the card was composed.
 */
private fun cardLayoutFor(
    settings: AssistantSettings,
    anchor: OverlayGeometry,
    profile: CardDisplayProfile,
    kind: VisibleCardKind,
    contentHeightPx: Int? = null,
): CardWindowLayout? = computeAssistantCardLayout(
    CardPlacementRequest(
        geometry = anchor,
        profile = profile,
        kind = kind,
        preferred = settings.cardPosition(),
        contentHeightPx = contentHeightPx,
    ),
)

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
    val running = countdown.counting && !countdown.paused && !countdown.pausedByDriver && !presentation.hidden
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
        onPauseChange = { paused ->
            state.value?.card?.let { card ->
                forwardTap(state, card.id) { listener()?.onPauseToggled(card, paused) }
            }
        },
    )
}
