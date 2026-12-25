package com.bydmate.app.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Persistent "Слушаю"/"Думаю" pill shown for the whole lifetime of a continuous voice session
 * (Wave B). Unlike [OverlayNotificationManager] this has no auto-dismiss and no ringtone; its text
 * updates in place via [textState] instead of tearing the window down and rebuilding it.
 *
 * v2 (Wave D2): the pill sits below the DiLink status bar and is draggable; a second window below
 * it shows the running dialog ("Ты: …" / "Агент: …"). The dialog starts [OverlayClamp.PILL_DIALOG_GAP_DP]
 * below the pill's measured bottom edge (falling back to [PILL_OFFSET_DP] before the first
 * measure) so a taller pill never overlaps it. Both windows share one x position, which is
 * persisted across sessions through [AssistantSettings] and clamped inside the safe screen area by
 * [OverlayClamp] on restore, first layout and every drag tick.
 *
 * v3 (Wave F): both windows are anchored at TOP|START instead of TOP|CENTER_HORIZONTAL, so x is an
 * absolute left-edge offset that does not shift when the pill's content width changes.
 */
object ListeningOverlay {

    private const val TAG = "ListeningOverlay"
    // Distance from the top edge to the pill; below the DiLink status bar so the pill is not clipped.
    internal const val TOP_MARGIN_DP = 56
    // Fallback offset from the pill window's top edge to the dialog window's top edge until the
    // pill has been measured; afterwards the dialog sits [OverlayClamp.PILL_DIALOG_GAP_DP] below
    // the pill's measured bottom edge.
    internal const val PILL_OFFSET_DP = OverlayClamp.PILL_DIALOG_OFFSET_DP
    // The dialog block grows with the answer up to this share of the screen height; beyond that
    // it would cover the road view behind the overlay.
    private const val DIALOG_MAX_HEIGHT_FRACTION = 0.5f

    private val textState = MutableStateFlow("")
    private val heardState = MutableStateFlow<String?>(null)   // "Ты: …" row text (no label)
    // Interim "Ты: …" text shown while the driver is still speaking; rendered in the heard row
    // in place of [heardState] until the final utterance replaces or clears it. Kept apart from
    // [heardState] so clearing an interim partial never drops the previous final phrase.
    private val partialState = MutableStateFlow<String?>(null)
    // Last "Агент: …" row text; kept in sync with [messagesState] for single-answer callers.
    private val answerState = MutableStateFlow<String?>(null)
    private val messagesState = MutableStateFlow<List<String>>(emptyList()) // "Агент:" rows in order
    // The "Ты:" / "Агент:" captions in the app language; set at attach and by [relocale].
    private val labelsState = MutableStateFlow("" to "")

    // Test-visible reads of the dialog state; the flows themselves stay private so only the
    // mutators below can change them.
    internal val heardText: String? get() = heardState.value
    internal val partialText: String? get() = partialState.value
    internal val answerText: String? get() = answerState.value
    internal val messages: List<String> get() = messagesState.value
    internal val dialogLabels: Pair<String, String> get() = labelsState.value

    /**
     * Latest geometry of the shown pill/dialog windows; null while the overlay is hidden. The first
     * value after attach can be unmeasured until the first layout pass. Published synchronously on
     * the publishing thread and not replayed to a newly assigned listener — read this flow for the
     * current value.
     */
    internal val overlayGeometry = MutableStateFlow<OverlayGeometry?>(null)

    /**
     * Set by the voice layer: notified synchronously whenever [overlayGeometry] changes (null on
     * hide). Fires on the publishing thread — main for layout/centering/drag/show, the caller's
     * thread for hide — so consumers must marshal to their own thread. Not replayed on assignment;
     * read [overlayGeometry] for the current geometry.
     */
    @Volatile
    internal var onGeometryChanged: ((OverlayGeometry?) -> Unit)? = null

    /** Re-reads the dialog captions in the app language (the application context keeps the system
     *  one). Called at every attach and after a language switch; harmless when not shown. */
    fun relocale(context: Context) {
        val lc = context.appLocalizedContext()
        labelsState.value = lc.getString(R.string.orb_you) to lc.getString(R.string.orb_agent)
    }

    /** Shows the recognized user phrase and clears any previous answer. No-op-safe when not shown --
     *  it only mutates state the dialog window observes, so calling it before [show] is harmless. */
    fun showHeard(text: String) {
        answerState.value = null
        messagesState.value = emptyList()
        partialState.value = null
        heardState.value = text
    }

    /**
     * Shows the interim recognized phrase while the driver is still speaking, or clears it with
     * null. Only the heard row changes: answer rows and the previous final phrase stay untouched.
     * Blank text is treated as null. No-op-safe when not shown.
     */
    fun showPartial(text: String?) {
        partialState.value = text?.takeIf { it.isNotBlank() }
    }

    /** Shows the agent's answer under the last heard phrase. No-op-safe when not shown. */
    fun showAnswer(text: String) {
        answerState.value = text.ifBlank { null }
        messagesState.value = if (text.isBlank()) emptyList() else listOf(text)
    }

    /** Shows the agent's output messages in arrival order, one row each, replacing the previous
     *  list (blank entries are dropped). No-op-safe when not shown. */
    fun showMessages(shown: List<String>) {
        val nonBlank = shown.filter { it.isNotBlank() }
        messagesState.value = nonBlank
        answerState.value = nonBlank.lastOrNull()
    }

    /** Clears both dialog rows (the block collapses to nothing). No-op-safe when not shown. */
    fun clearDialog() {
        heardState.value = null
        partialState.value = null
        answerState.value = null
        messagesState.value = emptyList()
    }

    /** Whatever is needed to tear a shown window down again. Kept behind an interface (rather than
     *  raw WindowManager/ComposeView fields) so [hide]'s deferred cleanup can capture a fully
     *  self-contained snapshot -- see [hide] -- and so this object is exercisable from a JVM unit
     *  test without a real Android view/window (ListeningOverlayTest fakes this). */
    internal interface OverlayHandle {
        fun destroy()

        /** Current overlay geometry when this handle owns real windows; null for test fakes. */
        fun geometry(): OverlayGeometry? = null
    }

    private class RealOverlayHandle(
        private val wm: WindowManager,
        private val view: ComposeView,
        private val owner: OverlayLifecycleOwner,
        private val beforeRemove: () -> Unit = {},
    ) : OverlayHandle {
        override fun destroy() {
            beforeRemove()
            try {
                wm.removeView(view)
            } catch (e: Exception) {
                Log.w(TAG, "hide failed: ${e.message}")
            }
            owner.onDestroy()
        }
    }

    /** Wraps the pill and dialog handles so [hide]'s single-handle logic tears both windows down. */
    internal class CompositeOverlayHandle(
        private val handles: List<OverlayHandle>,
        private val geometryProvider: (() -> OverlayGeometry?)? = null,
    ) : OverlayHandle {
        override fun destroy() {
            handles.forEach { it.destroy() }
        }

        override fun geometry(): OverlayGeometry? = geometryProvider?.invoke()
    }

    // The currently shown window, or null if none. Volatile: show() commits this on the main
    // thread (see show()'s withContext(Dispatchers.Main)) while hide() may run on any thread (the
    // continuous voice session's own coroutine dispatcher) -- a plain var would not guarantee hide()'s
    // synchronous null-out below is visible to a show() racing in on a different thread.
    @Volatile private var active: OverlayHandle? = null

    // Serializes geometry publication with hide()/show() ownership changes so a late layout or
    // drag tick from an old window can never overwrite the null/current-window geometry.
    private val geometryLock = Any()

    // Test seam: whether SYSTEM_ALERT_WINDOW is granted. Defaults to the real Settings check;
    // ListeningOverlayTest overrides this so attachWindow actually runs without a real Context.
    internal var permissionCheck: (Context) -> Boolean = { context -> canShow(context) }

    // Test seam: builds and attaches the real window in production. Tests substitute a fake that
    // returns a lightweight OverlayHandle without ever touching WindowManager/ComposeView, so this
    // object is JVM-testable without an Android runtime. Any exception here propagates out of
    // show()'s try block, which must not have committed `active` yet -- attachWindow only returns
    // once the window is actually attached (addView succeeds), so a thrown exception can never
    // leave a half-built handle behind.
    internal var attachWindow: (Context, String) -> OverlayHandle = { context, initial -> realAttach(context, initial) }

    // Test seam: how hide()'s deferred teardown is scheduled. WindowManager.removeView must run on
    // the thread that owns the window, so production posts to the main looper; tests inject a
    // synchronous (or manually-fired) poster so no real Looper is needed.
    internal var poster: (Runnable) -> Unit = { r -> Handler(Looper.getMainLooper()).post(r) }

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** True while the pill overlay is attached (a live voice session or another announcement owns it). */
    fun isShowing(): Boolean = active != null

    /** No-op if already shown -- a continuous session must never stack a second window. */
    suspend fun show(context: Context, initial: String) {
        if (active != null) return // cheap fast path; not authoritative, see recheck below
        if (!permissionCheck(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted -- cannot show overlay")
            return
        }
        withContext(Dispatchers.Main) {
            // Authoritative guard: two concurrent show() calls can both pass the check above
            // before either reaches this block (it runs on the caller's thread, before the
            // dispatch to Main). Rechecking here means both the check and the `active = ...`
            // commit run on the main thread, so they serialize and only one call can attach.
            if (active != null) return@withContext
            try {
                textState.value = initial
                // Commit `active` only after attachWindow returns successfully -- if it throws
                // (e.g. addView failure), `active` is never assigned and stays null, so the next
                // show() retries instead of silently no-op'ing forever.
                val handle = attachWindow(context, initial)
                synchronized(geometryLock) {
                    active = handle
                    publishGeometryLocked(handle.geometry())
                }
            } catch (e: Exception) {
                Log.e(TAG, "show failed: ${e.message}")
            }
        }
    }

    /** Updates the pill's text in place; a no-op (Compose just never observes it) if not shown. */
    fun update(text: String) {
        textState.value = text
    }

    /** Tears the window down. Safe to call when not showing. Captures the current handle into a
     *  local and clears [active] synchronously so a show() racing in right after hide() builds a
     *  genuinely new window instead of no-op'ing against a handle that is about to be destroyed;
     *  the deferred destroy() below only ever touches the captured local [handle], never the
     *  [active] field, so it can never tear down that newer window. */
    fun hide() {
        // The interim phrase belongs to the listening session: a cancelled session must not
        // leave it to resurface in the next session's dialog.
        partialState.value = null
        val handle = synchronized(geometryLock) {
            val current = active
            active = null
            publishGeometryLocked(null)
            current
        }
        if (handle != null) poster(Runnable { handle.destroy() })
    }

    /**
     * Publishes [geometry] only while [expected] is still the active overlay handle; a late layout
     * or drag callback from a torn-down window is dropped so it cannot overwrite [hide]'s null or a
     * newer window's geometry. Synchronous on the caller's thread; listener failures are contained.
     */
    internal fun publishGeometry(expected: OverlayHandle?, geometry: OverlayGeometry?) {
        synchronized(geometryLock) {
            if (expected == null || active !== expected) return
            publishGeometryLocked(geometry)
        }
    }

    /**
     * Updates [overlayGeometry] and notifies the geometry listener. A listener failure must never
     * break the overlay's own drag/hide path, so it is contained here.
     */
    @Suppress("TooGenericExceptionCaught") // listener boundary: card failures must not break the overlay
    private fun publishGeometryLocked(geometry: OverlayGeometry?) {
        overlayGeometry.value = geometry
        val listener = onGeometryChanged ?: return
        try {
            listener(geometry)
        } catch (e: Exception) {
            Log.w(TAG, "geometry listener failed: ${e.message}")
        }
    }

    private fun overlayType(): Int =
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    @Suppress("CyclomaticComplexMethod", "LongMethod") // one attach wiring: pill/dialog windows, geometry and position lambdas
    private fun realAttach(context: Context, initial: String): OverlayHandle {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.density
        val settings = AssistantSettings.from(context)
        val pillOffsetPx = (PILL_OFFSET_DP * density).roundToInt()
        val pillDialogGapPx = (OverlayClamp.PILL_DIALOG_GAP_DP * density).roundToInt()
        val savedPosition = readSavedPosition(settings)
        // Rough centered estimate until the first layout pass reports the real pill width below.
        val rawStartX = savedPosition?.x ?: (realDisplayMetrics(context).widthPixels / 2 - (90 * density).toInt())
        val rawStartY = savedPosition?.y ?: (TOP_MARGIN_DP * density).toInt()
        val start = clampPillToScreen(context, rawStartX, rawStartY, density)

        relocale(context)

        // Pill window: touchable so it can be dragged; NOT_TOUCH_MODAL lets touches outside the pill
        // still reach whatever is behind the overlay.
        val pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = start.x
            y = start.y
        }

        // Dialog window: NOT_TOUCHABLE so touches pass straight through the text; it follows the
        // pill's x and sits below the pill's measured bottom plus the visual gap.
        val dialogParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = start.x
            y = start.y + pillOffsetPx
        }

        val pillOwner = OverlayLifecycleOwner().also { it.onCreate() }
        val dialogOwner = OverlayLifecycleOwner().also { it.onCreate() }
        val pillView = ComposeView(context)
        val dialogView = ComposeView(context)
        var selfHandle: OverlayHandle? = null
        // Offset of the dialog's top edge below the pill's top edge: the pill's measured bottom
        // plus the visual gap, or the fixed fallback until the pill has been measured.
        val dialogOffsetFromPillTopPx: () -> Int = {
            if (pillView.height > 0) pillView.height + pillDialogGapPx else pillOffsetPx
        }
        // System-bar insets and the display metrics are re-read on every geometry pass, so a
        // resize, rotation or cutout change reaches the clamp with the frame WindowManager now
        // enforces. Builds the geometry snapshot for a pill top-left corner; the dialog shares the
        // pill's x and sits below the pill's measured bottom plus the gap, so both rects derive
        // from the same corner.
        val geometryAt: (Int, Int, DisplayMetrics) -> OverlayGeometry = { x, y, metrics ->
            val insets = overlayInsets(context, wm, metrics)
            val dialogOffset = dialogOffsetFromPillTopPx()
            computeOverlayGeometry(
                x = x,
                pillTopY = y,
                pillHeight = pillView.height,
                dialogTopY = y + dialogOffset,
                dialogHeight = dialogView.height,
                screenHeightPx = metrics.heightPixels,
                screenWidthPx = metrics.widthPixels,
                density = density,
                pillRect = OverlayRect(x, y, pillView.width, pillView.height),
                dialogRect = OverlayRect(x, y + dialogOffset, dialogView.width, dialogView.height),
                insetTopPx = insets.topPx,
                insetBottomPx = insets.bottomPx,
            )
        }
        val geometryNow: () -> OverlayGeometry = {
            geometryAt(pillParams.x, pillParams.y, realDisplayMetrics(context))
        }
        val publishGeometryWith: (OverlayGeometry) -> Unit = { geometry ->
            selfHandle?.let { current -> publishGeometry(current, geometry) }
        }
        // Applies one clamped pill position to both windows (the dialog keeps the pill's x and
        // sits below the pill's measured bottom plus the visual gap) and publishes the geometry
        // snapshot the clamp was computed from, re-anchored at the new position, so one event reads
        // the display metrics and the bar insets only once.
        val applyPosition: (OverlayPosition, OverlayGeometry) -> Unit = { position, snapshot ->
            val dialogOffset = dialogOffsetFromPillTopPx()
            pillParams.x = position.x
            pillParams.y = position.y
            dialogParams.x = position.x
            dialogParams.y = position.y + dialogOffset
            try {
                wm.updateViewLayout(pillView, pillParams)
                wm.updateViewLayout(dialogView, dialogParams)
            } catch (e: Exception) {
                Log.w(TAG, "overlay position update failed: ${e.message}")
            }
            val geometry = snapshot.copy(
                x = position.x,
                pillBottomY = position.y + pillView.height,
                dialogBottomY = dialogParams.y + dialogView.height,
                pillRect = OverlayRect(position.x, position.y, pillView.width, pillView.height),
                dialogRect = OverlayRect(position.x, dialogParams.y, dialogView.width, dialogView.height),
            )
            publishGeometryWith(geometry)
        }
        // Clamps a raw pill position against the current measured window sizes and returns the
        // clamped position together with the geometry snapshot it was computed from, so one event
        // reads the display metrics and the bar insets only once.
        val clampWith: (Int, Int, DisplayMetrics) -> ClampedPill = { rawX, rawY, metrics ->
            val snapshot = geometryAt(pillParams.x, pillParams.y, metrics)
            ClampedPill(
                position = OverlayClamp.clampPillPosition(
                    x = rawX,
                    y = rawY,
                    pillWidthPx = pillView.width,
                    pillHeightPx = pillView.height,
                    dialogWidthPx = dialogView.width,
                    dialogHeightPx = dialogView.height,
                    geometry = snapshot,
                    dialogOffsetPx = dialogOffsetFromPillTopPx(),
                ),
                geometry = snapshot,
            )
        }
        // Keeps the dialog's top on the pill's current position and measured bottom plus the gap:
        // a pill that grows taller (long announcement text wrapping) pushes the dialog down even
        // when the clamp keeps the pill itself in place.
        val syncDialogPosition: () -> Unit = {
            val targetX = pillParams.x
            val targetY = pillParams.y + dialogOffsetFromPillTopPx()
            if (dialogParams.x != targetX || dialogParams.y != targetY) {
                dialogParams.x = targetX
                dialogParams.y = targetY
                try {
                    wm.updateViewLayout(dialogView, dialogParams)
                } catch (e: Exception) {
                    Log.w(TAG, "overlay dialog position update failed: ${e.message}")
                }
            }
        }
        // Re-clamps the pill+dialog block against the current layout: pill height growth, dialog
        // content growth and the dialog's first measure (the pill window lays out first) reach it
        // through the layout listeners, and a display size/orientation change reaches it through
        // the display listener registered below. Applies a new position only when the clamp
        // actually moves the block, so the updateViewLayout-triggered relayout settles after one
        // pass instead of looping.
        val reclampFromViews: () -> Unit = {
            val clamped = clampWith(pillParams.x, pillParams.y, realDisplayMetrics(context))
            if (clamped.position.x != pillParams.x || clamped.position.y != pillParams.y) {
                applyPosition(clamped.position, clamped.geometry)
            } else {
                syncDialogPosition()
                publishGeometryWith(clamped.geometry)
            }
        }

        // One-shot first-layout pass for the pill: centers a fresh pill (no saved position) and
        // clamps it with the pill's measured size (moving the dialog below its measured bottom);
        // the dialog may still be unmeasured here, so its own layout change runs reclampFromViews
        // and tightens the bounds once it has a size.
        // Registered before the geometry listener so the first publish carries the centered position.
        pillView.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, l: Int, t: Int, r: Int, b: Int,
                ol: Int, ot: Int, orr: Int, ob: Int,
            ) {
                if (v.width == 0) return
                v.removeOnLayoutChangeListener(this)
                val metrics = realDisplayMetrics(context)
                val rawX = if (savedPosition == null) {
                    (metrics.widthPixels - v.width) / 2
                } else {
                    pillParams.x
                }
                val clamped = clampWith(rawX, pillParams.y, metrics)
                applyPosition(clamped.position, clamped.geometry)
            }
        })
        val geometryListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            reclampFromViews()
        }
        pillView.addOnLayoutChangeListener(geometryListener)
        dialogView.addOnLayoutChangeListener(geometryListener)

        // Gravity is TOP|START, so x is an absolute offset from the left edge. With the old
        // TOP|CENTER_HORIZONTAL anchor a WRAP_CONTENT window re-centered itself whenever its
        // content width changed, so the pill/dialog visibly jumped when the "Ты:/Агент:" text
        // appeared (field defect APK 336). A start anchor keeps the left edge fixed instead.
        val onDrag: (Int, Int) -> Unit = { dx, dy ->
            val metrics = realDisplayMetrics(context)
            val clamped = clampWith(pillParams.x + dx, pillParams.y + dy, metrics)
            applyPosition(clamped.position, clamped.geometry)
        }
        // Persist only on drag end (not per frame) to avoid a SharedPreferences write every gesture tick.
        val onDragEnd: () -> Unit = {
            settings.setPillPosition(pillParams.x, pillParams.y)
        }

        pillView.apply {
            // Dispose tied to view detach, not the external OverlayLifecycleOwner.
            // Prevents attach-vs-onDestroy race: DisposeOnViewTreeLifecycleDestroyed registers
            // on the owner asynchronously (next traversal), so a rapid show→hide could destroy
            // the lifecycle before attach observes it → IllegalStateException at DESTROYED.
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(pillOwner)
            setViewTreeSavedStateRegistryOwner(pillOwner)
            setContent {
                BYDMateOverlayTheme(context = context, applyFontScale = false) {
                    PillContent(onDrag, onDragEnd)
                }
            }
        }
        dialogView.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(dialogOwner)
            setViewTreeSavedStateRegistryOwner(dialogOwner)
            setContent {
                BYDMateOverlayTheme(context = context, applyFontScale = true) {
                    DialogContent()
                }
            }
        }

        wm.addView(pillView, pillParams)
        wm.addView(dialogView, dialogParams)

        // A display size/orientation change can leave both WRAP_CONTENT windows' own bounds
        // unchanged, so their OnLayoutChangeListeners may never fire; re-clamp directly from the
        // display change instead.
        val unregisterDisplayListener = registerDisplayReclamp(context) { reclampFromViews() }

        val handle = CompositeOverlayHandle(
            listOf(
                RealOverlayHandle(wm, pillView, pillOwner) {
                    pillView.removeOnLayoutChangeListener(geometryListener)
                    unregisterDisplayListener()
                },
                RealOverlayHandle(wm, dialogView, dialogOwner) {
                    dialogView.removeOnLayoutChangeListener(geometryListener)
                    unregisterDisplayListener()
                },
            ),
            geometryNow,
        )
        selfHandle = handle
        return handle
    }

    /**
     * Registers a main-looper [DisplayManager.DisplayListener] that invokes [onDefaultDisplayChanged]
     * when the default display changes size or orientation, and returns the matching unregister
     * action. The unregister action is a no-op when the display service is unavailable or the
     * registration itself failed.
     */
    private fun registerDisplayReclamp(
        context: Context,
        onDefaultDisplayChanged: () -> Unit,
    ): () -> Unit {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) onDefaultDisplayChanged()
            }
        }
        val registered = displayManager?.let { manager ->
            runCatching {
                manager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            }.isSuccess
        } ?: false
        return {
            if (registered) {
                runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            }
        }
    }

    /** Saved pill position, or null when either coordinate is unset (both are written together). */
    private fun readSavedPosition(settings: AssistantSettings): OverlayPosition? {
        val x = settings.pillX() ?: return null
        val y = settings.pillY() ?: return null
        return OverlayPosition(x, y)
    }

    /**
     * Clamps the attach-time pill position before any view is measured: only the screen bounds,
     * system-bar insets, margins and density are known here (the clamp uses its default
     * top-to-top dialog offset). The layout listeners re-clamp with the measured pill/dialog
     * sizes once the windows have been laid out.
     */
    private fun clampPillToScreen(
        context: Context,
        rawX: Int,
        rawY: Int,
        density: Float,
    ): OverlayPosition {
        val metrics = realDisplayMetrics(context)
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val insets = if (wm != null) overlayInsets(context, wm, metrics) else OverlayInsets(0, 0)
        // Only screen bounds, density and insets are read by the clamp; the anchor coordinates
        // and window rects are placeholders until the views are measured.
        val geometry = OverlayGeometry(
            x = 0,
            pillBottomY = 0,
            dialogBottomY = 0,
            screenHeightPx = metrics.heightPixels,
            screenWidthPx = metrics.widthPixels,
            density = density,
            insetTopPx = insets.topPx,
            insetBottomPx = insets.bottomPx,
        )
        return OverlayClamp.clampPillPosition(
            x = rawX,
            y = rawY,
            pillWidthPx = 0,
            pillHeightPx = 0,
            dialogWidthPx = 0,
            dialogHeightPx = 0,
            geometry = geometry,
        )
    }

    /**
     * Current real display metrics read fresh from the default display; falls back to
     * `resources.displayMetrics` when the display service is unavailable or reports no size.
     * `resources.displayMetrics` reflects the app configuration and compatibility scaling rather
     * than the full real display, so it cannot stand in for the real bounds.
     */
    @Suppress("DEPRECATION") // Display.getRealMetrics is the API 29-compatible full-bounds read
    private fun realDisplayMetrics(context: Context): DisplayMetrics {
        val fallback = context.resources.displayMetrics
        val real = DisplayMetrics()
        val read = runCatching {
            val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = manager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching false
            display.getRealMetrics(real)
            real.widthPixels > 0 && real.heightPixels > 0
        }.getOrDefault(false)
        return if (read) real else fallback
    }

    /**
     * System-bar insets (top, bottom) of the full-display frame the overlay windows are laid out
     * in, in screen pixels.
     *
     * The view's `rootWindowInsets` reports 0 for these `FLAG_LAYOUT_IN_SCREEN` overlay windows
     * (the visible insets are clamped to the window's overlap with the system bars), so the clamp
     * would allow the block above the display frame while WindowManager pins the pill window below
     * the status bar and the dialog lands on top of it. API 30+ reads the stable system-bar and
     * display-cutout insets of the display's maximum window metrics (the full display, not the
     * bounds of the app's own activity). API 29, and the API 30+ fallback when those metrics
     * cannot be read, derives them from the display's real versus app-usable bounds with
     * [deriveFallbackInsets].
     */
    @Suppress("DEPRECATION") // Display.getMetrics is the API 29-compatible usable-bounds read
    private fun overlayInsets(
        context: Context,
        wm: WindowManager,
        realMetrics: DisplayMetrics,
    ): OverlayInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = runCatching {
                wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
            }.getOrNull()
            if (insets != null) {
                return OverlayInsets(insets.top.coerceAtLeast(0), insets.bottom.coerceAtLeast(0))
            }
        }
        val usable = runCatching {
            val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = manager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
            DisplayMetrics().also { display.getMetrics(it) }
        }.getOrNull() ?: return OverlayInsets(0, 0)
        return deriveFallbackInsets(
            realWidthPx = realMetrics.widthPixels,
            realHeightPx = realMetrics.heightPixels,
            usableWidthPx = usable.widthPixels,
            usableHeightPx = usable.heightPixels,
            statusBarPx = statusBarHeightPx(context),
        )
    }

    @Composable
    private fun PillContent(onDrag: (Int, Int) -> Unit, onDragEnd: () -> Unit) {
        val colors = BydTheme.colors
        val text by textState.collectAsState()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .background(colors.cardSurface, RoundedCornerShape(20.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = { onDragEnd() },
                    ) { _, drag -> onDrag(drag.x.toInt(), drag.y.toInt()) }
                },
        ) {
            Icon(imageVector = Icons.Outlined.Mic, contentDescription = null, tint = colors.accentGreen)
            Spacer(Modifier.width(8.dp))
            Text(text = text, fontSize = 14.sp, color = colors.textPrimary)
        }
    }

    @Composable
    private fun DialogContent() {
        val colors = BydTheme.colors
        val (youLabel, agentLabel) = labelsState.collectAsState().value
        val heard by heardState.collectAsState()
        val partial by partialState.collectAsState()
        val rows by messagesState.collectAsState()
        // The interim phrase occupies the heard row while the driver is still speaking; the
        // previous final phrase underneath reappears if the interim text is cleared.
        val shownHeard = partial ?: heard
        if (shownHeard != null || rows.isNotEmpty()) {
            // The dialog window is WRAP_CONTENT and NOT_TOUCHABLE, so the block grows with the
            // agent's output messages (one row each) until it would cover half the screen; past
            // that bound it scrolls programmatically to the newest row.
            val maxHeight = (LocalConfiguration.current.screenHeightDp * DIALOG_MAX_HEIGHT_FRACTION).dp
            val scroll = rememberScrollState()
            LaunchedEffect(rows) {
                snapshotFlow { scroll.maxValue }.collect { max -> scroll.scrollTo(max) }
            }
            Column(
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .heightIn(max = maxHeight)
                    .background(colors.cardSurface.copy(alpha = 0.92f), RoundedCornerShape(10.dp))
                    .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .verticalScroll(scroll),
            ) {
                shownHeard?.let {
                    DialogRow(
                        label = youLabel,
                        labelColor = colors.textMuted,
                        text = it,
                        // Muted body marks the interim phrase as not yet final.
                        textColor = if (partial != null) colors.textSecondary else colors.textPrimary,
                    )
                }
                rows.forEach {
                    DialogRow(label = agentLabel, labelColor = colors.accentGreen, text = it, textColor = colors.textPrimary)
                }
            }
        }
    }

    @Composable
    private fun DialogRow(label: String, labelColor: Color, text: String, textColor: Color) {
        Row(verticalAlignment = Alignment.Top) {
            Text(text = label, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = labelColor)
            Spacer(Modifier.width(6.dp))
            // No line cap: a long answer must be readable in full for a driver with TTS off.
            // Ellipsis still applies at the height bound of the block above.
            Text(
                text = text,
                fontSize = 13.sp,
                color = textColor,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Maps the pill/dialog window metrics into the absolute-pixel geometry consumed by the card
 * overlay. Top edges and heights are separate so the pure mapping stays testable off-device; the
 * display size, density, measured window rectangles and system-bar insets are appended with
 * defaults so anchor-only callers keep their old geometry.
 */
@Suppress("LongParameterList") // one coordinate/metric per overlay window edge and display field
internal fun computeOverlayGeometry(
    x: Int,
    pillTopY: Int,
    pillHeight: Int,
    dialogTopY: Int,
    dialogHeight: Int,
    screenHeightPx: Int,
    screenWidthPx: Int = 0,
    density: Float = 1f,
    pillRect: OverlayRect = OverlayRect(0, 0, 0, 0),
    dialogRect: OverlayRect = OverlayRect(0, 0, 0, 0),
    insetTopPx: Int = 0,
    insetBottomPx: Int = 0,
): OverlayGeometry = OverlayGeometry(
    x = x,
    pillBottomY = pillTopY + pillHeight,
    dialogBottomY = dialogTopY + dialogHeight,
    screenHeightPx = screenHeightPx,
    screenWidthPx = screenWidthPx,
    density = density,
    pillRect = pillRect,
    dialogRect = dialogRect,
    insetTopPx = insetTopPx,
    insetBottomPx = insetBottomPx,
)

/** A clamped pill position together with the geometry snapshot the clamp was computed from. */
private data class ClampedPill(val position: OverlayPosition, val geometry: OverlayGeometry)

/** Top and bottom insets of the display frame the overlay windows are laid out in, in pixels. */
internal data class OverlayInsets(val topPx: Int, val bottomPx: Int)

/** Status bar height assumed by [deriveFallbackInsets] when the framework dimension is missing. */
private const val FALLBACK_STATUS_BAR_DP = 24

/**
 * Derives the system-bar insets (top, bottom) of the overlay display frame from the display's
 * real and app-usable bounds, for platforms without stable window-metrics insets (API 29 and the
 * API 30+ fallback path).
 *
 * The vertical difference between the real and the app-usable display height is the height of the
 * system decorations the usable bounds exclude. In portrait the status bar takes at most that
 * difference from the top and the remainder is the bottom navigation bar. In landscape a side
 * navigation bar takes the horizontal difference, so the whole vertical difference is the top
 * decoration (the status bar, or nothing when it is hidden) and nothing is charged to the bottom.
 *
 * Pure and safe for any input: a non-positive dimension yields `(0, 0)`, a usable height at least
 * the real height yields `(0, 0)`, a usable width at least the real width disables the landscape
 * side-bar branch (the height still splits as in portrait), and a negative or oversized
 * [statusBarPx] is clamped to the available vertical difference.
 */
internal fun deriveFallbackInsets(
    realWidthPx: Int,
    realHeightPx: Int,
    usableWidthPx: Int,
    usableHeightPx: Int,
    statusBarPx: Int,
): OverlayInsets {
    if (realWidthPx <= 0 || realHeightPx <= 0) {
        return OverlayInsets(0, 0)
    }
    if (usableWidthPx <= 0 || usableHeightPx <= 0) {
        return OverlayInsets(0, 0)
    }
    val verticalPx = (realHeightPx - usableHeightPx).coerceAtLeast(0)
    val sideBarPx = (realWidthPx - usableWidthPx).coerceAtLeast(0)
    if (realWidthPx > realHeightPx && sideBarPx > 0) {
        return OverlayInsets(topPx = verticalPx, bottomPx = 0)
    }
    val topPx = statusBarPx.coerceAtLeast(0).coerceAtMost(verticalPx)
    return OverlayInsets(topPx = topPx, bottomPx = verticalPx - topPx)
}

/**
 * Height of the system status bar in pixels: the framework `status_bar_height` dimension, or
 * [FALLBACK_STATUS_BAR_DP] dp when that resource cannot be resolved (e.g. a vendor ROM that hides
 * the identifier). The dimension is not part of the public `android.R` API, so it is resolved by
 * name; used only by [deriveFallbackInsets].
 */
@SuppressLint("DiscouragedApi") // status_bar_height is not in the public android.R.dimen API
private fun statusBarHeightPx(context: Context): Int {
    val resources = context.resources
    val id = runCatching { resources.getIdentifier("status_bar_height", "dimen", "android") }
        .getOrDefault(0)
    val heightPx = if (id > 0) {
        runCatching { resources.getDimensionPixelSize(id) }.getOrNull()
    } else {
        null
    }
    return heightPx?.takeIf { it > 0 }
        ?: (FALLBACK_STATUS_BAR_DP * resources.displayMetrics.density).roundToInt()
}
