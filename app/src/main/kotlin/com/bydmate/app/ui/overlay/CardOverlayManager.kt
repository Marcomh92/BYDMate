package com.bydmate.app.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.CardSurfaceArbiter
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Renders the active assistant information card in its own overlay window beneath the assistant
 * dialog (top-start), following the assistant pill when it is dragged.
 *
 * Window choice mirrors the choice overlay: `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` so card
 * buttons receive taps while everything outside the card still reaches Google Maps, and no key
 * focus is taken from navigation. The window is touchable (unlike the assistant dialog), because
 * the close button and context actions must work while driving.
 *
 * Only one card is active at a time. State is memory-only; a new card replaces the previous one
 * and its fresh [AssistantCard.cardId] restarts the countdown ring. Foreground ownership and the
 * FIFO queue behind choices/confirmations live in [CardSurfaceArbiter]: when it drains a queued
 * card this manager attaches it through [show] and acquires the visible `card:<id>` lease while
 * the queued `card-queue:<id>` lease is still held, so the surface count never dips; a queued
 * informational card keeps that queue lease until it leaves the screen. A visible card replaced
 * while a choice or confirmation is foreground is requeued by the broker rather than lost. The
 * auto-dismiss timer lives here on the main looper — not in a ViewModel — because the card
 * outlives any screen. A replacement card and a non-Call card action clear a pending
 * place/contact call confirmation through [PlaceCallDispatcher] and [ContactCallDispatcher],
 * except the incoming card's own Call/CallContact ref, queued cards' refs and an in-flight tap
 * ref; a Call or CallContact action leaves the opaque ref for [PlaceCallDispatcher.dialByRef] /
 * [ContactCallDispatcher.dialByRef] to consume. Close, hide, the auto-hide timeout and geometry
 * loss drop the card UI and notify the broker to drain the next surface: the pending
 * confirmation (unless replaced by a non-Call action) and its own [SessionSurfaceLease] stay
 * alive until the dispatcher's 60 s TTL, consumption or an explicit cancel. A refusal returns false
 * without attaching; the broker requeues the incoming card and has already requeued a replaced
 * visible card when a choice or confirmation took the foreground. All window work runs
 * on the main looper; teardown removes the view before destroying its lifecycle owner, matching
 * the other overlays in this package.
 *
 * A card with [AssistantCard.actions] is awaiting the driver: while it is visible, this manager
 * holds an unbounded [SessionSurfaceLease] through a lease slot, so a replacement acquires the new
 * lease before dropping the old one and a delayed auto-hide timer can never let the lease expire
 * while the card is still on screen. An informational card without actions (e.g. weather) acquires
 * no visible lease unless it was queued, in which case the broker retains the queue lease. This
 * card's lease is released on every path that takes the card off screen — action dispatch, close,
 * auto-hide timeout, replacement by an informational card, geometry-loss dismissal and attach
 * failure.
 */
@Singleton
@Suppress("TooManyFunctions") // window lifecycle, geometry and timer helpers live together
class CardOverlayManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val arbiter: CardSurfaceArbiter,
) : CardPresenter {

    private var placeCalls: PlaceCallDispatcher? = null
    private var contactCalls: ContactCallDispatcher? = null
    private var leaseSlot: SessionSurfaceLease.Slot? = null

    /** Called by Hilt after construction; cancels pending place-call state on replacement/action. */
    @Inject
    internal fun injectPlaceCalls(dispatcher: PlaceCallDispatcher) {
        placeCalls = dispatcher
    }

    /** Called by Hilt after construction; cancels pending contact-call state on replacement/action. */
    @Inject
    internal fun injectContactCalls(dispatcher: ContactCallDispatcher) {
        contactCalls = dispatcher
    }

    /** Called by Hilt after construction; pins the assistant session while an actionable card is up. */
    @Inject
    internal fun injectSurfaceLease(lease: SessionSurfaceLease) {
        leaseSlot = lease.slot()
    }

    /**
     * Set by the voice layer: receives the action of a tapped card button. Invoked on the main
     * thread from the card's click handler; callers must offload blocking work.
     */
    @Volatile
    var onAction: ((CardAction) -> Unit)? = null

    private data class SurfaceState(val card: AssistantCard, val maxHeightPx: Int)

    private val state = MutableStateFlow<SurfaceState?>(null)
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var geometry: OverlayGeometry? = null
    private var window: WindowHandle? = null
    private var autoHide: Runnable? = null

    override fun isAvailable(): Boolean = Settings.canDrawOverlays(context)

    /**
     * Attaches (or replaces) the visible card and reports whether it is really on screen.
     *
     * Refuses when the overlay permission is missing, a choice/confirmation foreground owns the
     * screen (per [CardSurfaceArbiter.canShow]), the assistant overlay is hidden, or the remaining
     * vertical space is below the minimum available height enforced by [computeCardLayout].
     * Like the choice overlay, a non-main caller waits for the posted attach result because the
     * tool result/hint depends on whether the card actually appeared.
     */
    @Suppress("TooGenericExceptionCaught") // main-looper boundary: attach failures return false
    override fun show(card: AssistantCard): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return attachSafely(card)
        val previousId = state.value?.card?.cardId
        val latch = CountDownLatch(1)
        val attached = AtomicBoolean(false)
        if (!main.post {
                try {
                    attached.set(attachSafely(card))
                } catch (e: RuntimeException) {
                    Log.e(TAG, "attach failed: ${e.javaClass.simpleName}")
                    state.value = null
                    releaseLease()
                    detach()
                    arbiter.onCardDismissed(previousId ?: card.cardId)
                } finally {
                    latch.countDown()
                }
            }
        ) return false
        if (!latch.await(ATTACH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // Unknown state must not contradict what the caller reports: drop a late attach.
            main.post { dismissIfCurrent(card.cardId) }
            return false
        }
        return attached.get()
    }

    @Suppress("TooGenericExceptionCaught") // main-looper boundary: attach failures return false, never crash
    private fun attachSafely(card: AssistantCard): Boolean = try {
        attach(card)
    } catch (e: RuntimeException) {
        Log.e(TAG, "attach failed: ${e.javaClass.simpleName}")
        val failedId = state.value?.card?.cardId
        state.value = null
        releaseLease()
        detach()
        if (failedId != null) arbiter.onCardDismissed(failedId)
        false
    }

    override fun hide(cardId: String) = runOnMain { dismissIfCurrent(cardId) }

    /**
     * Re-anchors the card under the assistant pill/dialog geometry. A null geometry (or too little
     * remaining space) dismisses the card and cancels its timer; a valid geometry moves/resizes the
     * window without restarting the countdown ring because the card id is unchanged.
     */
    internal fun onAnchor(geometry: OverlayGeometry?) = runOnMain { applyGeometry(geometry) }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    @Suppress("TooGenericExceptionCaught") // window-manager boundary: addView failures are contained
    private fun attach(card: AssistantCard): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted -- card stays hidden")
            return false
        }
        if (!arbiter.canShow()) {
            Log.i(TAG, "choice or confirmation foreground -- card suppressed")
            return false
        }
        val currentGeometry = geometry ?: return false
        val layout = layoutFor(currentGeometry) ?: return false
        // Replacing the previous card drops a stale pending call confirmation before the new card
        // takes over, except call refs of this incoming card, cards still waiting in the queue and
        // a Call/CallContact tap currently being consumed. Place refs use the `place-call-`
        // namespace and contact refs `contact-call-`, so the shared exemption set maps only to
        // the owning dispatcher's pending record.
        val exemptRefs = arbiter.exemptRefsForIncoming(card)
        placeCalls?.clearPendingExcept(exemptRefs)
        contactCalls?.clearPendingExcept(exemptRefs)
        // Acquire the replacement card's unbounded lease before releasing the previous card's lease
        // so the active surface count never dips to zero during an actionable-card handoff; the
        // card's own auto-hide timer releases it when visible duration ends.
        if (card.actions.isNotEmpty()) {
            leaseSlot?.acquire(CARD_SURFACE_PREFIX + card.cardId)
        } else {
            releaseLease()
        }
        val previousId = state.value?.card?.cardId
        state.value = SurfaceState(card, layout.maxHeightPx)
        if (window == null) {
            window = try {
                realAttach(layout)
            } catch (e: RuntimeException) {
                attachFailed(e, previousId)
            }
        }
        val handle = window ?: return false
        applyWindowLayout(handle, layout)
        scheduleAutoHide(card.cardId, card.ttlMs)
        return true
    }

    private fun applyGeometry(newGeometry: OverlayGeometry?) {
        geometry = newGeometry
        if (newGeometry == null) {
            dismissActive()
            return
        }
        val current = state.value ?: return
        val layout = layoutFor(newGeometry) ?: run {
            dismissActive()
            return
        }
        if (current.maxHeightPx != layout.maxHeightPx) {
            state.value = current.copy(maxHeightPx = layout.maxHeightPx)
        }
        window?.let { applyWindowLayout(it, layout) }
    }

    private fun layoutFor(g: OverlayGeometry): CardLayout? {
        val metrics = context.resources.displayMetrics
        return computeCardLayout(g, metrics.widthPixels, metrics.density)
    }

    @Suppress("TooGenericExceptionCaught") // window-manager boundary: update failures are logged
    private fun applyWindowLayout(handle: WindowHandle, layout: CardLayout) {
        val params = handle.params
        if (params.x == layout.x && params.y == layout.y && params.width == layout.width) return
        params.x = layout.x
        params.y = layout.y
        params.width = layout.width
        try {
            handle.wm.updateViewLayout(handle.view, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "updateViewLayout failed: ${e.javaClass.simpleName}")
        }
    }

    private fun realAttach(layout: CardLayout): WindowHandle {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            layout.width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = layout.x
            y = layout.y
        }
        val owner = OverlayLifecycleOwner().also { it.onCreate() }
        val view = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val surface by state.collectAsState()
                BYDMateOverlayTheme(context = context, applyFontScale = true) {
                    CardOverlayContent(
                        card = surface?.card,
                        maxHeightPx = surface?.maxHeightPx ?: 0,
                        onClose = { closeCard(surface?.card?.cardId) },
                        onAction = ::dispatchAction,
                    )
                }
            }
        }
        wm.addView(view, params)
        return WindowHandle(wm, view, owner, params)
    }

    private fun closeCard(cardId: String?) {
        if (cardId == null) return
        runOnMain { dismissIfCurrent(cardId) }
    }

    @Suppress("TooGenericExceptionCaught") // subscriber callback boundary: card must still dismiss
    private fun dispatchAction(action: CardAction) {
        // A Call/CallContact tap's ref must stay live until the launched executor coroutine
        // consumes it, even if draining the queue immediately shows the next queued card.
        arbiter.protectCallRef(action)
        try {
            onAction?.invoke(action)
        } catch (e: RuntimeException) {
            Log.w(TAG, "onAction failed: ${e.javaClass.simpleName}")
        } finally {
            // A Call/CallContact tap's ref must stay live for the launched executor coroutine to consume.
            if (action is CardAction.Call || action is CardAction.CallContact) {
                dismissActive(clearPending = false)
            } else {
                dismissActive(clearPending = true)
            }
        }
    }

    private fun scheduleAutoHide(cardId: String, ttlMs: Long) {
        autoHide?.let { main.removeCallbacks(it) }
        val task = Runnable { dismissIfCurrent(cardId) }
        autoHide = task
        main.postDelayed(task, ttlMs.coerceAtLeast(1L))
    }

    private fun dismissIfCurrent(cardId: String) {
        if (state.value?.card?.cardId != cardId) return
        dismissActive()
    }

    /**
     * Takes the active card off screen and releases this card's surface lease. [clearPending] is
     * true only for a non-Call card action, which cancels the pending place/contact call
     * confirmation; a close, hide, auto-hide timeout, geometry loss or refusal drops only the card
     * and keeps the pending confirmation and its own lease until the dispatcher's 60 s TTL,
     * consumption or an explicit cancel/replace.
     */
    private fun dismissActive(clearPending: Boolean = false) {
        val dismissedId = state.value?.card?.cardId
        releaseLease()
        if (clearPending) {
            val exemptRefs = arbiter.exemptQueuedRefs()
            placeCalls?.clearPendingExcept(exemptRefs)
            contactCalls?.clearPendingExcept(exemptRefs)
        }
        autoHide?.let { main.removeCallbacks(it) }
        autoHide = null
        state.value = null
        detach()
        if (dismissedId != null) arbiter.onCardDismissed(dismissedId)
    }

    /** Releases the visible card's session lease; safe when absent or already released. */
    private fun releaseLease() {
        leaseSlot?.release()
    }

    private fun detach() {
        val handle = window ?: return
        window = null
        handle.destroy()
    }

    private fun attachFailed(e: RuntimeException, previousId: String?): WindowHandle? {
        Log.e(TAG, "attach failed: ${e.javaClass.simpleName}")
        state.value = null
        releaseLease()
        detach()
        if (previousId != null) arbiter.onCardDismissed(previousId)
        return null
    }

    private class WindowHandle(
        val wm: WindowManager,
        val view: ComposeView,
        private val owner: OverlayLifecycleOwner,
        val params: WindowManager.LayoutParams,
    ) {
        @Suppress("TooGenericExceptionCaught") // window-manager boundary: view may already be gone
        fun destroy() {
            try {
                wm.removeView(view)
            } catch (e: RuntimeException) {
                // The view was never attached or already removed; the owner teardown below still runs.
                Log.w(TAG, "removeView failed: ${e.javaClass.simpleName}")
            }
            // Only after the view is gone: destroying the owner first races the recomposer teardown.
            owner.onDestroy()
        }
    }

    private companion object {
        const val TAG = "CardOverlay"
        const val ATTACH_TIMEOUT_MS = 500L
        const val CARD_SURFACE_PREFIX = "card:"
    }
}
