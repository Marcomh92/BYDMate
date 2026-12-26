package com.bydmate.app.ui.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.deriveFallbackInsets
import kotlin.math.roundToInt

/**
 * The geometry an assistant window is placed against while the voice overlay reports none: no
 * pill or dialog, only the screen of [profile] (the real display size) inside its system bars.
 */
internal fun fallbackOverlayGeometry(context: Context, profile: CardDisplayProfile): OverlayGeometry {
    val insets = displayInsets(context, profile)
    return OverlayGeometry(
        x = 0,
        pillBottomY = 0,
        dialogBottomY = 0,
        screenHeightPx = profile.heightPx,
        screenWidthPx = profile.widthPx,
        density = profile.density,
        insetTopPx = insets.topPx,
        insetBottomPx = insets.bottomPx,
    )
}

/** System-bar insets of the full display in pixels. */
private data class DisplayInsets(val topPx: Int, val bottomPx: Int)

/**
 * API 30+ maximum window metrics ignoring visibility (system bars and cutout); API 29
 * (minSdk/targetSdk) and the unreadable-metrics fallback derive them from the real versus
 * app-usable bounds with [deriveFallbackInsets] and the status-bar height, like the voice
 * overlay's insets.
 */
@Suppress("DEPRECATION") // Display.getMetrics is the API 29-compatible usable-bounds read
private fun displayInsets(context: Context, profile: CardDisplayProfile): DisplayInsets {
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    if (windowManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val insets = runCatching {
            windowManager.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
        }.getOrNull()
        if (insets != null) return DisplayInsets(insets.top.coerceAtLeast(0), insets.bottom.coerceAtLeast(0))
    }
    val usable = runCatching {
        val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = manager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
        DisplayMetrics().also { display.getMetrics(it) }
    }.getOrNull() ?: return DisplayInsets(0, 0)
    val fallback = deriveFallbackInsets(
        realWidthPx = profile.widthPx,
        realHeightPx = profile.heightPx,
        usableWidthPx = usable.widthPixels,
        usableHeightPx = usable.heightPixels,
        statusBarPx = statusBarHeightPx(context),
    )
    return DisplayInsets(fallback.topPx, fallback.bottomPx)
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
