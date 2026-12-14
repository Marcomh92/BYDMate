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
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders the assistant's "pick one" list in its own overlay window.
 *
 * Window choice: `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` (the same pair the voice pill uses), so
 * a tap inside a row selects it while every touch outside the card goes straight through to Google
 * Maps — navigation keeps working, and no key focus is taken from it. The window is anchored
 * top-end because Maps owns the bottom panel and the voice pill owns top-start.
 *
 * All window work is posted to the main looper: `WindowManager.addView`/`removeView` must run on the
 * thread that owns the window. Teardown removes the view first and only then destroys the lifecycle
 * owner, which is the order the other overlays in this package document as required.
 */
@Singleton
class ChoiceOverlayManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : ChoicePresenter {

    /** Set by the voice layer: receives the id of the option the user tapped. */
    @Volatile
    var onOptionTapped: ((String) -> Unit)? = null

    /** Set by the voice layer: the user dismissed the list by touch. */
    @Volatile
    var onCancelled: (() -> Unit)? = null

    /** Set by the voice layer: the window's own TTL timer fired, so its session must die too. */
    @Volatile
    var onExpired: ((String) -> Unit)? = null

    private val state = MutableStateFlow<ChoiceSession?>(null)
    private val main = Handler(Looper.getMainLooper())
    private var window: WindowHandle? = null
    private var autoHide: Runnable? = null

    override fun isAvailable(): Boolean = Settings.canDrawOverlays(context)

    /**
     * Attaches the window and reports whether it is really on screen.
     *
     * A permission check alone would be a lie: the attach runs on the main looper and can still fail
     * there. When the caller is already on that thread it attaches inline; otherwise it posts and
     * waits for the result, because the tool result the model sees depends on it — a false "the
     * options are on screen" leaves the driver asked a question with nothing to look at.
     */
    override fun show(session: ChoiceSession): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return attach(session)
        val latch = CountDownLatch(1)
        val attached = AtomicBoolean(false)
        if (!main.post { attached.set(attach(session)); latch.countDown() }) return false
        if (!latch.await(ATTACH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            // Unknown state must not contradict what the caller reports: a late attach from the
            // queued task would put a card on screen after the model was told "spoken only".
            main.post { hideSession(session.id) }
            return false
        }
        return attached.get()
    }

    override fun hide(choiceId: String) {
        main.post {
            if (state.value?.id != choiceId) return@post
            state.value = null
            detach()
        }
    }

    /** Tears the window down unconditionally when the session behind [choiceId] is over. */
    private fun hideSession(choiceId: String) {
        if (state.value?.id != choiceId) return
        state.value = null
        detach()
    }

    private fun attach(session: ChoiceSession): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted -- choice list stays spoken-only")
            return false
        }
        state.value = session
        if (window == null) {
            window = try {
                realAttach()
            } catch (e: WindowManager.BadTokenException) {
                // Overlay permission was revoked or the token is dead: the session must not pretend
                // to be on screen.
                attachFailed(e)
            } catch (e: IllegalStateException) {
                // The view was already attached or the window session is gone.
                attachFailed(e)
            }
        }
        if (window == null) return false
        scheduleAutoHide(session.id)
        return true
    }

    private fun scheduleAutoHide(choiceId: String) {
        autoHide?.let { main.removeCallbacks(it) }
        val task = Runnable {
            if (state.value?.id == choiceId) {
                state.value = null
                detach()
                // The window is the session's only visible form: once it is gone, so is the pick.
                onExpired?.invoke(choiceId)
            }
        }
        autoHide = task
        main.postDelayed(task, ChoiceSessionManager.TTL_MS)
    }

    private fun detach() {
        autoHide?.let { main.removeCallbacks(it) }
        autoHide = null
        val handle = window ?: return
        window = null
        handle.destroy()
    }

    /** Clears the shared state when the window could not be attached, so no session claims to be
     *  on screen while nothing is drawn. */
    private fun attachFailed(e: RuntimeException): WindowHandle? {
        Log.e(TAG, "attach failed: ${e.message}")
        state.value = null
        return null
    }

    private fun realAttach(): WindowHandle {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (MARGIN_DP * density).toInt()
            y = (TOP_MARGIN_DP * density).toInt()
        }

        val owner = OverlayLifecycleOwner().also { it.onCreate() }
        val view = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val session by state.collectAsState()
                BYDMateOverlayTheme(context = context, applyFontScale = true) {
                    ChoiceOverlayContent(
                        session = session,
                        onPick = { option: ChoiceOption -> onOptionTapped?.invoke(option.id) },
                        onCancel = { onCancelled?.invoke() },
                    )
                }
            }
        }

        wm.addView(view, params)
        return WindowHandle(wm, view, owner)
    }

    private class WindowHandle(
        private val wm: WindowManager,
        private val view: ComposeView,
        private val owner: OverlayLifecycleOwner,
    ) {
        fun destroy() {
            try {
                wm.removeView(view)
            } catch (e: IllegalArgumentException) {
                // The view was never attached or already removed; the owner teardown below still runs.
                Log.w(TAG, "removeView failed: ${e.message}")
            }
            // Only after the view is gone: destroying the owner first races the recomposer teardown.
            owner.onDestroy()
        }
    }

    private companion object {
        const val TAG = "ChoiceOverlay"
        /** Clear of the DiLink status bar, same as the voice pill. */
        const val TOP_MARGIN_DP = 56
        const val MARGIN_DP = 16
        /** Bounded wait for the main looper to attach the window; the tool result depends on it. */
        const val ATTACH_TIMEOUT_MS = 500L
    }
}
