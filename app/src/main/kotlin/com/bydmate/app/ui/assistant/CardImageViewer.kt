package com.bydmate.app.ui.assistant

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.R
import com.bydmate.app.ui.overlay.OverlayInsets
import com.bydmate.app.ui.overlay.OverlayLifecycleOwner
import com.bydmate.app.ui.overlay.deriveFallbackInsets
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fullscreen viewer of one card image in its own `TYPE_APPLICATION_OVERLAY` window, attached on
 * top of the card window. Supports pinch zoom, double-tap zoom, pan while zoomed, swipe-to-close
 * at 1x, a close button and the back key.
 *
 * The window covers the screen and is focusable, so no touch reaches the app beneath and the back
 * key arrives here; it never interacts with the input method, and steering-wheel keys are
 * unaffected because the accessibility service filters them before window dispatch.
 *
 * All members must be called on the main thread.
 */
internal class CardImageViewer(private val context: Context) {
    private val request = mutableStateOf<ViewerRequest?>(null)
    private val closedCallbacks = mutableListOf<() -> Unit>()
    private var window: ViewerWindow? = null
    private var nextRequestId = 0

    val isShowing: Boolean get() = window != null

    /**
     * Shows the image registered under [imageRef], replacing the image when already showing.
     * [contentDescription] is read by accessibility services; blank or URL-shaped values are
     * replaced by a generic label.
     *
     * Returns false when the overlay cannot be attached, and [onClosed] is then never called.
     * Otherwise [onClosed] is called exactly once when the viewer closes; callbacks of replaced
     * images are kept and called at that same moment.
     */
    fun show(imageRef: String, contentDescription: String?, onClosed: () -> Unit): Boolean =
        show(ViewerSource.Ref(imageRef), contentDescription, onClosed)

    /** [show] for a picture held in memory, such as a message's; it is decoded here and never cached. */
    fun show(bytes: ByteArray, onClosed: () -> Unit): Boolean =
        show(ViewerSource.Bytes(bytes), contentDescription = null, onClosed)

    private fun show(source: ViewerSource, contentDescription: String?, onClosed: () -> Unit): Boolean {
        if (window == null) {
            window = attachWindow() ?: return false
        }
        closedCallbacks += onClosed
        nextRequestId += 1
        val description = contentDescription?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains("://") && !it.startsWith("data:", ignoreCase = true) }
        request.value = ViewerRequest(nextRequestId, source, description)
        return true
    }

    /** Closes the viewer and reports it to the `onClosed` callbacks; does nothing when not showing. */
    fun dismiss() {
        val shown = window ?: return
        window = null
        request.value = null
        shown.destroy()
        // Copied first: a callback may show the viewer again.
        val callbacks = closedCallbacks.toList()
        closedCallbacks.clear()
        callbacks.forEach { it() }
    }

    @Suppress("TooGenericExceptionCaught") // window-manager boundary: an attach failure leaves no window
    private fun attachWindow(): ViewerWindow? {
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW is not granted; image viewer not shown")
            return null
        }
        var owner: OverlayLifecycleOwner? = null
        return try {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT,
            )
            val lifecycleOwner = OverlayLifecycleOwner().also { it.onCreate() }
            owner = lifecycleOwner
            val view = createView(lifecycleOwner)
            windowManager.addView(view, params)
            view.requestFocus()
            ViewerWindow(windowManager, view, lifecycleOwner)
        } catch (e: RuntimeException) {
            Log.e(TAG, "image viewer attach failed", e)
            owner?.onDestroy()
            null
        }
    }

    private fun createView(lifecycleOwner: OverlayLifecycleOwner): ComposeView {
        val localizedContext = context.appLocalizedContext()
        return ComposeView(localizedContext).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            // Focus stays on this view, so the key listener always receives back.
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setOnKeyListener { _, keyCode, event ->
                if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) dismiss()
                true
            }
            setContent {
                BYDMateOverlayTheme(context = localizedContext) {
                    val shown = request.value ?: return@BYDMateOverlayTheme
                    // A replaced image starts over: no zoom, drag or running animation carries over.
                    key(shown.id) { ViewerContent(shown, onClose = this@CardImageViewer::dismiss) }
                }
            }
        }
    }
}

/** Where the viewer's picture comes from. */
private sealed interface ViewerSource {
    /** A registered card image, fetched again at fullscreen size. */
    data class Ref(val imageRef: String) : ViewerSource

    /** A picture already in memory. */
    class Bytes(val bytes: ByteArray) : ViewerSource
}

private data class ViewerRequest(val id: Int, val source: ViewerSource, val description: String?)

private class ViewerWindow(
    private val windowManager: WindowManager,
    private val view: ComposeView,
    private val owner: OverlayLifecycleOwner,
) {
    @Suppress("TooGenericExceptionCaught") // the window may already be gone
    fun destroy() {
        try {
            windowManager.removeView(view)
        } catch (e: RuntimeException) {
            Log.w(TAG, "image viewer remove failed", e)
        }
        owner.onDestroy()
    }
}

/** The image to draw and whether the fullscreen decode is still running. */
private data class ViewerImage(val bitmap: ImageBitmap?, val isLoading: Boolean)

/** Real display size in pixels and the system bar insets the content must keep clear of. */
private data class ViewerDisplay(val size: PixelSize, val insets: OverlayInsets, val sideInsetPx: Int)

@Composable
private fun ViewerContent(request: ViewerRequest, onClose: () -> Unit) {
    val context = LocalContext.current
    val colors = BydTheme.colors
    val scope = rememberCoroutineScope()
    val currentOnClose by rememberUpdatedState(onClose)
    val gestures = remember { ViewerGestureState(scope) { currentOnClose() } }
    val configuration = LocalConfiguration.current
    val display = remember(configuration) { readViewerDisplay(context) }
    val image by rememberViewerImage(request.source, display.size)
    val imageSize = rememberUpdatedState(image.bitmap?.let { PixelSize(it.width, it.height) } ?: PixelSize(0, 0))
    val padding = with(LocalDensity.current) {
        PaddingValues(
            start = display.sideInsetPx.toDp(),
            top = display.insets.topPx.toDp(),
            end = display.sideInsetPx.toDp(),
            bottom = display.insets.bottomPx.toDp(),
        )
    }
    val description = request.description ?: stringResource(R.string.assistant_image_viewer_image)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val fraction = ViewerSwipe.scrimFraction(gestures.drag.getDistance(), size.height * SCRIM_FADE_HEIGHT)
                drawRect(colors.scrim.copy(alpha = SCRIM_ALPHA * fraction))
            }
            .padding(padding),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxSize()
                .viewerGestures(gestures) { imageSize.value }
                .semantics { contentDescription = description },
        ) {
            ViewerPicture(image, gestures)
        }
        ViewerCloseButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp),
        )
    }
}

@Composable
private fun ViewerPicture(image: ViewerImage, gestures: ViewerGestureState) {
    val colors = BydTheme.colors
    val bitmap = image.bitmap
    when {
        bitmap != null -> Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val transform = gestures.transform
                    scaleX = transform.scale
                    scaleY = transform.scale
                    translationX = transform.offsetX + gestures.drag.x
                    translationY = transform.offsetY + gestures.drag.y
                },
        )
        image.isLoading -> CircularProgressIndicator(color = colors.accentGreen)
        else -> Icon(
            imageVector = Icons.Outlined.BrokenImage,
            contentDescription = stringResource(R.string.assistant_image_viewer_unavailable),
            tint = colors.textSecondary,
            modifier = Modifier.size(64.dp),
        )
    }
}

@Composable
private fun ViewerCloseButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    val label = stringResource(R.string.assistant_image_viewer_close)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(CLOSE_BUTTON_SIZE)
            .clip(CircleShape)
            .background(colors.cardSurfaceElevated, CircleShape)
            .border(2.dp, colors.cardBorder, CircleShape)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = null,
            tint = colors.textPrimary,
            modifier = Modifier.size(36.dp),
        )
    }
}

/**
 * Loads the picture of [source] decoded for [displaySize]. A registered image shows its cached
 * card bitmap at once and keeps it when the fullscreen decode fails. The fullscreen bitmap is
 * only referenced by this composition, so it becomes collectable when the viewer closes.
 */
@Composable
private fun rememberViewerImage(source: ViewerSource, displaySize: PixelSize): State<ViewerImage> {
    val context = LocalContext.current
    val image = remember(source) { mutableStateOf(ViewerImage(null, isLoading = true)) }
    LaunchedEffect(source) {
        val bounds = ViewerDecodeSize.bounds(displaySize.width, displaySize.height)
        image.value = when (source) {
            is ViewerSource.Bytes -> ViewerImage(decodeViewerBytes(source.bytes, bounds), isLoading = false)
            is ViewerSource.Ref -> {
                val loader = CardImageLoaderHolder.get(context)
                val preview = loader?.cached(source.imageRef)
                image.value = ViewerImage(preview, isLoading = true)
                val full = loader?.loadFullscreen(source.imageRef, bounds)
                ViewerImage(full ?: preview, isLoading = false)
            }
        }
    }
    return image
}

@Suppress("TooGenericExceptionCaught", "SwallowedException") // decode failures are an unavailable image
private suspend fun decodeViewerBytes(bytes: ByteArray, bounds: PixelSize): ImageBitmap? =
    withContext(Dispatchers.Default) {
        try {
            CardImageDecoder.decodeFullscreen(bytes, bounds)
        } catch (ignored: RuntimeException) {
            null
        }
    }

/** Zoom, pan and swipe-to-close state of one shown image; animations run in [scope]. */
private class ViewerGestureState(
    private val scope: CoroutineScope,
    private val onDismiss: () -> Unit,
) {
    var transform by mutableStateOf(ViewerTransform())
    var drag by mutableStateOf(Offset.Zero)

    /** True once a swipe has passed the threshold; further gestures are ignored. */
    var isClosing = false
        private set
    private var animation: Job? = null

    fun stopAnimation() {
        animation?.cancel()
    }

    fun zoomTo(target: ViewerTransform) {
        stopAnimation()
        val start = transform
        animation = scope.launch {
            animate(0f, 1f, animationSpec = tween(ZOOM_ANIMATION_MS)) { fraction, _ ->
                transform = ViewerTransform(
                    scale = start.scale + (target.scale - start.scale) * fraction,
                    offsetX = start.offsetX + (target.offsetX - start.offsetX) * fraction,
                    offsetY = start.offsetY + (target.offsetY - start.offsetY) * fraction,
                )
            }
        }
    }

    fun springBack() {
        if (drag == Offset.Zero) return
        animateDrag(Offset.Zero) {}
    }

    /** Flies the image out and closes when the released swipe qualifies, otherwise springs back. */
    fun release(velocity: Velocity, thresholds: ViewerSwipeThresholds, flyDistance: Float) {
        if (drag == Offset.Zero) return
        val swipe = ViewerSwipeRelease(drag.x, drag.y, velocity.x, velocity.y)
        if (!ViewerSwipe.shouldDismiss(swipe, thresholds)) {
            springBack()
            return
        }
        isClosing = true
        animateDrag(drag / drag.getDistance() * flyDistance, onDismiss)
    }

    private fun animateDrag(target: Offset, onEnd: () -> Unit) {
        stopAnimation()
        animation = scope.launch {
            animate(Offset.VectorConverter, drag, target, animationSpec = tween(SWIPE_ANIMATION_MS)) { value, _ ->
                drag = value
            }
            onEnd()
        }
    }
}

/** Latches once a gesture has moved or pinched further than [touchSlop] pixels, so taps stay taps. */
private class SlopTracker(private val touchSlop: Float) {
    private var travelled = Offset.Zero
    private var zoomed = 1f
    private var isPastSlop = false

    fun isPassed(pan: Offset, zoom: Float, centroidSize: Float): Boolean {
        travelled += pan
        zoomed *= zoom
        val pinched = abs(1f - zoomed) * centroidSize
        isPastSlop = isPastSlop || travelled.getDistance() > touchSlop || pinched > touchSlop
        return isPastSlop
    }
}

private fun Modifier.viewerGestures(state: ViewerGestureState, imageSize: () -> PixelSize): Modifier =
    pointerInput(state) {
        detectTapGestures(
            onDoubleTap = { tap ->
                if (state.isClosing) return@detectTapGestures
                val container = PixelSize(size.width, size.height)
                val point = tap - Offset(size.width / 2f, size.height / 2f)
                val layout = ViewerLayout(ViewerZoom.fittedSize(imageSize(), container), container)
                state.zoomTo(ViewerZoom.doubleTap(state.transform, point.x, point.y, layout))
            },
        )
    }.pointerInput(state) { trackDragAndPinch(state, imageSize) }

/**
 * One finger at 1x drags the image towards closing it; two fingers, or one finger while zoomed,
 * zoom and pan. A second finger turns the whole gesture into a zoom, so it can no longer close.
 */
@Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // one touch loop reads best in one place
private suspend fun PointerInputScope.trackDragAndPinch(
    state: ViewerGestureState,
    imageSize: () -> PixelSize,
) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    if (state.isClosing) return@awaitEachGesture
    state.stopAnimation()
    val velocity = VelocityTracker()
    velocity.addPosition(down.uptimeMillis, state.drag)
    val slop = SlopTracker(viewConfiguration.touchSlop)
    var hadSecondPointer = false
    while (true) {
        val event = awaitPointerEvent()
        // A consumed change here means the system cancelled the gesture.
        if (event.changes.any { it.isConsumed }) {
            state.springBack()
            return@awaitEachGesture
        }
        val pressedCount = event.changes.count { it.pressed }
        if (pressedCount == 0) break
        if (pressedCount > 1 && !hadSecondPointer) {
            hadSecondPointer = true
            state.springBack()
        }
        val pan = event.calculatePan()
        val zoom = event.calculateZoom()
        if (!slop.isPassed(pan, zoom, event.calculateCentroidSize(useCurrent = false))) continue
        val centroid = event.calculateCentroid(useCurrent = false)
        if (hadSecondPointer || state.transform.isZoomed) {
            if (centroid.isSpecified) applyZoomStep(state, imageSize(), zoom, centroid, pan)
        } else {
            state.drag += pan
            velocity.addPosition(event.changes.first().uptimeMillis, state.drag)
        }
        event.changes.forEach { if (it.positionChanged()) it.consume() }
    }
    finishGesture(state, velocity, hadSecondPointer)
}

private fun AwaitPointerEventScope.applyZoomStep(
    state: ViewerGestureState,
    imageSize: PixelSize,
    zoom: Float,
    centroid: Offset,
    pan: Offset,
) {
    val container = PixelSize(size.width, size.height)
    val point = centroid - Offset(size.width / 2f, size.height / 2f)
    state.transform = ViewerZoom.transform(
        current = state.transform,
        step = ViewerZoomStep(zoom, point.x, point.y, pan.x, pan.y),
        layout = ViewerLayout(ViewerZoom.fittedSize(imageSize, container), container),
    )
}

private fun AwaitPointerEventScope.finishGesture(
    state: ViewerGestureState,
    velocity: VelocityTracker,
    hadSecondPointer: Boolean,
) {
    state.transform = ViewerZoom.settle(state.transform)
    if (hadSecondPointer || state.transform.isZoomed) {
        state.springBack()
        return
    }
    state.release(
        velocity = velocity.calculateVelocity(),
        thresholds = ViewerSwipeThresholds(DISMISS_DISTANCE.toPx(), DISMISS_VELOCITY.toPx()),
        flyDistance = hypot(size.width.toFloat(), size.height.toFloat()),
    )
}

@Suppress("DEPRECATION") // Display.getRealMetrics/getMetrics: minSdk 29 predates the WindowMetrics API (30)
private fun readViewerDisplay(context: Context): ViewerDisplay {
    val real = DisplayMetrics()
    val usable = DisplayMetrics()
    val display = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
        ?.getDisplay(Display.DEFAULT_DISPLAY)
    display?.getRealMetrics(real)
    display?.getMetrics(usable)
    if (real.widthPixels <= 0 || real.heightPixels <= 0) {
        val metrics = context.resources.displayMetrics
        return ViewerDisplay(PixelSize(metrics.widthPixels, metrics.heightPixels), OverlayInsets(0, 0), 0)
    }
    val statusBarId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
    val insets = deriveFallbackInsets(
        realWidthPx = real.widthPixels,
        realHeightPx = real.heightPixels,
        usableWidthPx = usable.widthPixels,
        usableHeightPx = usable.heightPixels,
        statusBarPx = if (statusBarId > 0) context.resources.getDimensionPixelSize(statusBarId) else 0,
    )
    // A landscape navigation bar may sit on either side, so both sides keep clear of it.
    val isLandscape = real.widthPixels > real.heightPixels
    val sideInsetPx = if (isLandscape) (real.widthPixels - usable.widthPixels).coerceAtLeast(0) else 0
    return ViewerDisplay(PixelSize(real.widthPixels, real.heightPixels), insets, sideInsetPx)
}

private const val TAG = "CardImageViewer"
private const val SCRIM_ALPHA = 0.96f
private const val SCRIM_FADE_HEIGHT = 0.6f
private const val ZOOM_ANIMATION_MS = 220
private const val SWIPE_ANIMATION_MS = 180
private val CLOSE_BUTTON_SIZE = 72.dp
private val DISMISS_DISTANCE = 160.dp
private val DISMISS_VELOCITY = 1000.dp
