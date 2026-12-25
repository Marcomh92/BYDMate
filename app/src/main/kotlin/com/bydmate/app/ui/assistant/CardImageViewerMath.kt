package com.bydmate.app.ui.assistant

import kotlin.math.hypot
import kotlin.math.roundToInt

/** A width and height in pixels. */
internal data class PixelSize(val width: Int, val height: Int)

/**
 * Zoom and pan of the fullscreen image: [scale] about the container centre followed by a
 * translation of [offsetX], [offsetY] pixels.
 */
internal data class ViewerTransform(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    val isZoomed: Boolean get() = scale > 1f
}

/**
 * One gesture step: a relative [zoom] factor around the point that was at [centroidX],
 * [centroidY] and has moved by [panX], [panY]. Points are relative to the container centre.
 */
internal data class ViewerZoomStep(
    val zoom: Float,
    val centroidX: Float,
    val centroidY: Float,
    val panX: Float = 0f,
    val panY: Float = 0f,
)

/** The [image] at its fitted 1x size inside the [container]. */
internal data class ViewerLayout(val image: PixelSize, val container: PixelSize)

/** Zoom, pan and clamping maths of the fullscreen image viewer. */
internal object ViewerZoom {
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.5f

    /** Scales below this snap back to 1x, so a nearly released pinch does not block swipe-to-close. */
    private const val SNAP_SCALE = 1.05f

    /**
     * Applies [step] to [current]. The scale stays within 1x..[MAX_SCALE] and the offset is
     * limited so the image keeps covering the container on every axis where it is larger, and
     * stays centred where it is smaller.
     */
    fun transform(current: ViewerTransform, step: ViewerZoomStep, layout: ViewerLayout): ViewerTransform {
        val scale = (current.scale * step.zoom).coerceIn(1f, MAX_SCALE)
        val ratio = scale / current.scale
        val offsetX = step.centroidX + step.panX - (step.centroidX - current.offsetX) * ratio
        val offsetY = step.centroidY + step.panY - (step.centroidY - current.offsetY) * ratio
        val limitX = panLimit(layout.image.width, scale, layout.container.width)
        val limitY = panLimit(layout.image.height, scale, layout.container.height)
        return ViewerTransform(scale, offsetX.coerceIn(-limitX, limitX), offsetY.coerceIn(-limitY, limitY))
    }

    /** The identity transform when [current] is barely zoomed, otherwise [current]. */
    fun settle(current: ViewerTransform): ViewerTransform =
        if (current.scale < SNAP_SCALE) ViewerTransform() else current

    /**
     * Target of a double tap at [tapX], [tapY] (relative to the container centre): 1x when
     * zoomed, otherwise [DOUBLE_TAP_SCALE] keeping the tapped point in place where the clamp allows.
     */
    fun doubleTap(current: ViewerTransform, tapX: Float, tapY: Float, layout: ViewerLayout): ViewerTransform {
        if (current.isZoomed) return ViewerTransform()
        return transform(current, ViewerZoomStep(DOUBLE_TAP_SCALE, tapX, tapY), layout)
    }

    /** Size of [image] fitted into [container] with the aspect ratio kept, upscaling included. */
    fun fittedSize(image: PixelSize, container: PixelSize): PixelSize {
        if (image.width <= 0 || image.height <= 0) return PixelSize(0, 0)
        val ratio = minOf(container.width.toFloat() / image.width, container.height.toFloat() / image.height)
        return PixelSize((image.width * ratio).roundToInt(), (image.height * ratio).roundToInt())
    }

    private fun panLimit(imageSide: Int, scale: Float, containerSide: Int): Float =
        ((imageSide * scale - containerSide) / 2f).coerceAtLeast(0f)
}

/** A released swipe: the drag in pixels and the release velocity in pixels per second. */
internal data class ViewerSwipeRelease(
    val dragX: Float,
    val dragY: Float,
    val velocityX: Float,
    val velocityY: Float,
)

/** Drag distance in pixels and fling velocity in pixels per second that close the viewer. */
internal data class ViewerSwipeThresholds(val distance: Float, val velocity: Float)

/** Swipe-to-close maths of the fullscreen image viewer. */
internal object ViewerSwipe {
    /** Drags shorter than this fraction of the distance threshold never close, however fast. */
    private const val MIN_FLING_FRACTION = 0.25f

    /**
     * True when [release] closes the viewer: the drag travelled at least the threshold distance,
     * or was flung outwards at the threshold velocity or faster. A fling back towards the start
     * position never closes.
     */
    fun shouldDismiss(release: ViewerSwipeRelease, thresholds: ViewerSwipeThresholds): Boolean {
        val distance = hypot(release.dragX, release.dragY)
        if (distance <= 0f) return false
        val outwardVelocity = (release.velocityX * release.dragX + release.velocityY * release.dragY) / distance
        if (outwardVelocity <= -thresholds.velocity) return false
        if (distance >= thresholds.distance) return true
        return distance >= thresholds.distance * MIN_FLING_FRACTION && outwardVelocity >= thresholds.velocity
    }

    /** Opacity factor of the scrim for a drag of [distance] pixels, fading to 0 at [fadeDistance]. */
    fun scrimFraction(distance: Float, fadeDistance: Float): Float {
        if (fadeDistance <= 0f) return 1f
        return (1f - distance / fadeDistance).coerceIn(0f, 1f)
    }
}

/** Decode sizing of the fullscreen bitmap. */
internal object ViewerDecodeSize {
    const val MAX_LONG_SIDE_PX = 1920
    const val MAX_SHORT_SIDE_PX = 1080

    /** The display size limited to 1920x1080 in the display's own orientation. */
    fun bounds(displayWidth: Int, displayHeight: Int): PixelSize {
        val landscape = displayWidth >= displayHeight
        val maxWidth = if (landscape) MAX_LONG_SIDE_PX else MAX_SHORT_SIDE_PX
        val maxHeight = if (landscape) MAX_SHORT_SIDE_PX else MAX_LONG_SIDE_PX
        return PixelSize(displayWidth.coerceIn(1, maxWidth), displayHeight.coerceIn(1, maxHeight))
    }

    /** [source] shrunk to fit inside [bounds] with the aspect ratio kept; never upscaled. */
    fun target(source: PixelSize, bounds: PixelSize): PixelSize {
        val ratio = minOf(
            1f,
            bounds.width.toFloat() / source.width,
            bounds.height.toFloat() / source.height,
        )
        return PixelSize(
            (source.width * ratio).roundToInt().coerceAtLeast(1),
            (source.height * ratio).roundToInt().coerceAtLeast(1),
        )
    }

    /** Largest power-of-two `inSampleSize` that keeps [source] at least as large as [target]. */
    fun sampleSize(source: PixelSize, target: PixelSize): Int {
        var sample = 1
        while (source.width / (sample * 2) >= target.width && source.height / (sample * 2) >= target.height) {
            sample *= 2
        }
        return sample
    }
}
