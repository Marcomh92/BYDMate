package com.bydmate.app.data.automation

import android.content.Context
import android.graphics.PixelFormat
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.R
import com.bydmate.app.assistant.core.ConfirmationSurfacePin
import com.bydmate.app.assistant.core.ConfirmationSurfacePinToken
import com.bydmate.app.assistant.core.SystemConfirmationSurfaces
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "ConfirmOverlay"

private fun notifySurfaceListener(listener: (() -> Unit)?, label: String) {
    if (listener == null) return
    runCatching { listener() }
        .onFailure { Log.w(TAG, "$label listener failed: ${it.javaClass.simpleName}") }
}

private fun completePending(completed: Boolean, outstanding: AtomicInteger) {
    if (completed) outstanding.decrementAndGet()
}

@Suppress("TooGenericExceptionCaught") // system ringtone failure must never break the overlay
private fun playConfirmSound(context: Context) {
    try {
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        RingtoneManager.getRingtone(context, uri)?.play()
    } catch (e: Exception) {
        Log.w(TAG, "sound failed: ${e.message}")
    }
}

/**
 * A show() onCancel that tells «Отмена» from «nobody answered»: the timeout runs [onTimeout]
 * instead. Any other onCancel gets both, as before.
 */
class CancelOrTimeout(private val onCancel: () -> Unit, val onTimeout: () -> Unit) : () -> Unit {
    override fun invoke() = onCancel()
}

/**
 * Shows a SYSTEM_ALERT_WINDOW overlay asking the user to confirm execution
 * of an automation rule. Replaces the legacy notification-based confirm flow
 * for rules that have `confirmBeforeExecute = true`.
 *
 * Caller passes callbacks; the manager handles timeout auto-cancel, sound,
 * and teardown. Singleton object (same shape as OverlayNotificationManager) that remembers the
 * overlay currently on screen and queues newer requests behind it.
 *
 * Overlapping confirmations are queued on the main thread instead of replacing each other: each
 * request gets its own full answer window and its own terminal callback (confirm, cancel or
 * timeout), and the next queued request is shown after the current one is torn down. The surface
 * broker is notified when a confirmation takes the foreground (so a visible card is requeued)
 * and when the last confirmation finishes. Every accepted confirmation registers as a visible
 * system surface in [SystemConfirmationSurfaces] from acceptance until its terminal outcome, so
 * the assistant's [ScreenState] reports it and the sensitive-action gate refuses sensitive
 * actions while it is visible.
 *
 * A confirmation shown through [showLeased] may also carry a [ConfirmationSurfacePin], held
 * from acceptance while it waits in the queue and while it is visible and released when the
 * request leaves the queue or on confirm, cancel or timeout. [show] (automation rules) carries no
 * pin, and an automation-origin call (non-null pin whose `allowsAcquire` is false) is refused
 * without showing, so it never acquires a pin or leaves an orphan overlay. No production caller
 * passes a pin today: the assistant's own confirmation cards are Stage cards resolved by the
 * sensitive-action gate, which denies automation-origin calls before any surface; the pin
 * contract remains for callers that track a session of their own.
 */
@Suppress("TooManyFunctions") // one confirmation surface manager: queue, lease hooks, rendering
object ConfirmOverlayManager {

    /** Default answer window of one confirmation surface; the legacy bridge defaults to it too. */
    internal const val DEFAULT_TIMEOUT_MS = 15_000L
    private const val SURFACE_ID = "confirm-overlay"
    private val TEXT_MAX_HEIGHT = 300.dp
    private val nextRequestId = AtomicLong(0)
    private val outstanding = AtomicInteger(0)

    @Volatile
    private var releaseListener: (() -> Unit)? = null

    @Volatile
    private var foregroundListener: (() -> Unit)? = null

    /** One queued or visible confirmation request. */
    @Suppress("LongParameterList") // mirrors the show() call surface
    private class PendingConfirm(
        val context: Context,
        val ruleName: String,
        val actionsSummary: String,
        val onConfirm: () -> Unit,
        val onCancel: () -> Unit,
        val timeoutMs: Long,
        val confirmationPin: ConfirmationSurfacePin?,
        val pinId: String?,
        val surfaceRegistration: SystemConfirmationSurfaces.Registration,
    ) {
        @Volatile
        var pinToken: ConfirmationSurfacePinToken? = null
        private val completed = AtomicBoolean(false)

        /** Releases whichever queue-time or visible pin this request holds and its surface registration. */
        fun releaseSurface() {
            pinToken?.release()
            pinToken = null
            surfaceRegistration.release()
        }

        /** Marks this request finished once; true only for the first completion. */
        fun markCompleted(): Boolean = completed.compareAndSet(false, true)
    }

    /** Dismisses the overlay currently on screen, if any; main thread only. */
    @Volatile
    private var activeDismiss: ((String) -> Unit)? = null

    /** Requests waiting for the visible overlay to finish; main thread only. */
    private val queue = ArrayDeque<PendingConfirm>()

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    /**
     * True while a confirmation request is accepted and either visible or queued to become
     * visible. The card/choice surface broker consults this instead of taking over this
     * manager's own FIFO queue.
     */
    fun hasVisible(): Boolean = activeDismiss != null || outstanding.get() > 0

    /**
     * Registers the single visibility-release hook invoked when the last accepted confirmation
     * finishes and no confirmation remains active or queued. Used by the surface broker to drain
     * queued cards without merging this manager's queue.
     */
    internal fun setReleaseListener(listener: (() -> Unit)?) {
        releaseListener = listener
    }

    /**
     * Registers the visibility-recognition hook invoked when a confirmation is accepted, so the
     * surface broker can requeue and hide a visible card without merging this manager's FIFO.
     */
    internal fun setForegroundListener(listener: (() -> Unit)?) {
        foregroundListener = listener
    }

    /** Clears the broker hooks; tests call this between broker instances. */
    internal fun clearSurfaceListeners() {
        releaseListener = null
        foregroundListener = null
    }

    /** (cancel, run) button labels in the app language; the caller's context is usually the
     *  application one, which stays on the system locale. Resolved at every show. */
    internal fun buttonLabels(context: Context): Pair<String, String> {
        val lc = context.appLocalizedContext()
        return lc.getString(R.string.confirm_overlay_cancel) to lc.getString(R.string.confirm_overlay_run)
    }

    /**
     * Shows an automation-rule confirmation. Carries no [ConfirmationSurfacePin], so automation
     * prompts never acquire a session pin; the confirmation still registers as a visible system
     * surface while it is accepted or visible. Queueing is described on the object KDoc.
     */
    fun show(
        context: Context,
        ruleName: String,
        actionsSummary: String,
        onConfirm: () -> Unit,
        onCancel: () -> Unit,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Boolean = showLeased(context, ruleName, actionsSummary, onConfirm, onCancel, null, timeoutMs)

    /**
     * Shows a confirmation, queued behind any overlay still visible, and registers it as a
     * visible system surface in [SystemConfirmationSurfaces] until its terminal outcome. When
     * [confirmationPin] is non-null it holds a surface pin for the request from acceptance through
     * the queue wait and while the overlay is visible, so the assistant session that requested
     * confirmation survives a delayed answer; the pin is released when a queued request is
     * cancelled or fails to show, and on confirm, cancel or timeout. A request that cannot be
     * shown calls its own [onCancel]. An automation-origin call (pin with `allowsAcquire` false)
     * is refused (`false`) without showing, registering or acquiring a pin.
     */
    @Suppress("LongParameterList") // mirrors the baseline-exempt show() signature plus the v2 pin
    fun showLeased(
        context: Context,
        ruleName: String,
        actionsSummary: String,
        onConfirm: () -> Unit,
        onCancel: () -> Unit,
        confirmationPin: ConfirmationSurfacePin?,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Boolean {
        // An automation-origin assistant confirmation carries a pin but must not leave an orphan
        // confirmation or session pin on screen. Automation-rule confirmations use show()
        // (null pin) and stay allowed.
        if (confirmationPin != null && !confirmationPin.allowsAcquire()) {
            Log.w(TAG, "automation-origin confirmation refused")
            return false
        }
        if (!canShow(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted — caller must fall back")
            return false
        }
        // Decided on the caller's thread: an automation-origin tool call gets no pin even
        // though the overlay itself is rendered later on the main thread.
        val surfaceId = "$SURFACE_ID#${nextRequestId.incrementAndGet()}"
        val registration = SystemConfirmationSurfaces.register(surfaceId = surfaceId, title = ruleName)
        val request = PendingConfirm(
            context, ruleName, actionsSummary, onConfirm, onCancel, timeoutMs,
            confirmationPin, confirmationPin?.let { surfaceId }, registration,
        )
        if (confirmationPin != null) {
            // Queue-time pin: unbounded because the queue wait can exceed one answer window;
            // render replaces it with the visible overlay's pin on the same id.
            request.pinToken = confirmationPin.acquire(surfaceId)
        }
        // Accepted requests count as foreground until their single terminal transition, even
        // while their main-looper post is still waiting behind the current request. Notify before
        // posting so a visible card's hide task is queued ahead of the confirmation render.
        outstanding.incrementAndGet()
        notifySurfaceListener(foregroundListener, "foreground")
        val posted = Handler(Looper.getMainLooper()).post {
            if (activeDismiss != null || queue.isNotEmpty()) {
                queue.addLast(request)
            } else {
                showNow(request)
            }
        }
        if (!posted) {
            completePending(request.markCompleted(), outstanding)
            request.releaseSurface()
            Log.w(TAG, "post failed — confirmation not shown")
            if (outstanding.get() == 0) notifySurfaceListener(releaseListener, "release")
            return false
        }
        return true
    }

    @Suppress("TooGenericExceptionCaught") // main-looper boundary: a failed show cancels only itself
    private fun showNow(request: PendingConfirm) {
        try {
            render(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            // Release the surface registration and pin even for Errors, so the gate's
            // confirmation_visible probe is never left stuck until process restart.
            Log.e(TAG, "show failed: ${e.javaClass.simpleName}")
            cleanupFailedShow(request)
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "show failed: ${e.javaClass.simpleName}")
            cleanupFailedShow(request)
        }
    }

    /** Releases the surface registration/pin and moves a failed render on to the next request. */
    private fun cleanupFailedShow(request: PendingConfirm) {
        request.releaseSurface()
        completePending(request.markCompleted(), outstanding)
        val active = activeDismiss
        if (active != null) {
            runCatching { active("cancel") }
            // dismiss() drains the queue in its finally; re-run showNext only if that dismiss
            // did not leave a next overlay active (e.g. it threw before reaching the finally).
            if (activeDismiss == null) showNext()
        } else {
            runCatching { request.onCancel() }
            showNext()
        }
    }

    private fun showNext() {
        try {
            while (true) {
                val next = queue.removeFirstOrNull() ?: return
                if (!canShow(next.context)) {
                    Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted — queued confirmation cancelled")
                    next.releaseSurface()
                    completePending(next.markCompleted(), outstanding)
                    runCatching { next.onCancel() }
                    continue
                }
                showNow(next)
                return
            }
        } finally {
            if (outstanding.get() == 0) notifySurfaceListener(releaseListener, "release")
        }
    }

    @Suppress("LongMethod", "NestedBlockDepth") // pre-existing baseline shape
    private fun render(request: PendingConfirm) {
        val context = request.context
        val ruleName = request.ruleName
        val actionsSummary = request.actionsSummary
        val onConfirm = request.onConfirm
        val onCancel = request.onCancel
        val timeoutMs = request.timeoutMs
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val lifecycleOwner = OverlayLifecycleOwner()
        lifecycleOwner.onCreate()

        val composeView = ComposeView(context).apply {
            // Dispose on view detach to avoid attach-vs-onDestroy race (see ListeningOverlay).
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
        }
        composeView.setViewTreeLifecycleOwner(lifecycleOwner)
        composeView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.CENTER }

        var handled = false
        val handler = Handler(Looper.getMainLooper())

        val dismiss: (String) -> Unit = { outcome ->
            if (!handled) {
                handled = true
                activeDismiss = null
                request.releaseSurface()
                completePending(request.markCompleted(), outstanding)
                try {
                    // removeView must precede onDestroy: detach triggers composition dispose,
                    // so the recomposer is torn down cleanly before the lifecycle is destroyed.
                    wm.removeView(composeView)
                    lifecycleOwner.onDestroy()
                } catch (e: Exception) {
                    Log.w(TAG, "dismiss failed: ${e.message}")
                }
                try {
                    runCatching {
                        when (outcome) {
                            "confirm" -> onConfirm()
                            "timeout" -> if (onCancel is CancelOrTimeout) onCancel.onTimeout() else onCancel()
                            else -> onCancel()
                        }
                    }.onFailure { Log.w(TAG, "confirm callback failed: ${it.javaClass.simpleName}") }
                } finally {
                    showNext()
                }
            }
        }

        val (cancelLabel, runLabel) = buttonLabels(context)
        val lc = context.appLocalizedContext()
        val seconds = ((timeoutMs + 999) / 1000).toInt().coerceAtLeast(1)
        composeView.setContent {
            BYDMateOverlayTheme(context = context, applyFontScale = true) {
                val colors = BydTheme.colors
                // Seconds left: the bar and the line count down together, once a second.
                var left by remember { mutableIntStateOf(seconds) }
                LaunchedEffect(Unit) {
                    while (left > 0) {
                        delay(1000)
                        left--
                    }
                }
                Column(
                    modifier = Modifier
                        .width(640.dp)
                        .background(colors.cardSurface, RoundedCornerShape(16.dp))
                        .border(1.5.dp, colors.cardBorder, RoundedCornerShape(16.dp))
                        .padding(24.dp),
                ) {
                    // The name and the actions scroll within a capped height and take only what the
                    // countdown and the buttons leave: a long text never pushes them off the window.
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .heightIn(max = TEXT_MAX_HEIGHT)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = lc.getString(R.string.auto_ui_confirm_rule, ruleName),
                            fontSize = 16.sp,
                            color = colors.textSecondary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = actionsSummary.ifBlank { ruleName },
                            fontSize = 26.sp,
                            lineHeight = 32.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.barTrack)
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(left.toFloat() / seconds)
                                .fillMaxHeight()
                                .background(colors.accentGreen)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = lc.getString(R.string.auto_ui_confirm_countdown, left),
                        fontSize = 18.sp,
                        color = colors.textSecondary,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                    Spacer(Modifier.height(20.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { dismiss("cancel") },
                            modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.socRed,
                                contentColor = colors.onDanger,
                            ),
                        ) {
                            Text(cancelLabel, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = { dismiss("confirm") },
                            modifier = Modifier.weight(1f).heightIn(min = 64.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentGreen,
                                contentColor = colors.onAccent,
                            ),
                        ) {
                            Text(runLabel, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        wm.addView(composeView, params)
        activeDismiss = dismiss
        playConfirmSound(context)
        // Keep the pin unbounded while the overlay is visible: it is released exactly in dismiss
        // (confirm, cancel or the timeout handler), so a delayed main-looper timer can never let a
        // shorter TTL expire the session pin before the overlay itself times out.
        if (!handled && request.confirmationPin != null && request.pinId != null) {
            request.pinToken = request.confirmationPin.acquire(request.pinId)
        }
        if (!handled) {
            handler.postDelayed({ dismiss("timeout") }, timeoutMs)
        }
    }
}
