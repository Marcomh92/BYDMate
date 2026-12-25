package com.bydmate.app.navdata

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.media.GoogleMapsStartButton

/**
 * Passive a11y feed of destination candidates from Google Maps into [NavGuidanceHub]. Independent
 * of [NavA11yFeed] so it works with the HUD off, and feeds no guidance. Runs while the assistant
 * is enabled; window reads are debounced by [DEBOUNCE_MS] and full tree walks by
 * [WALK_DEBOUNCE_MS], clicks are not.
 */
internal object GoogleDestinationCapture {
    private const val TAG = "GoogleDestination"
    private const val DEBOUNCE_MS = 500L
    private const val WALK_DEBOUNCE_MS = 1_500L

    private var lastReadMs = 0L
    private var lastWalkMs = 0L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var isSettledReadPending = false
    // The preview or place page still on screen as far as the reads tell; a static page sends no events.
    private var shown: Shown? = null
    private var lastLoggedShape = ""

    private data class Shown(val destination: String, val stops: Int, val isPreview: Boolean)

    /** Test seam: forgets the debounce stamp, the last place page and the last logged shape. */
    internal fun reset() {
        lastReadMs = 0L
        lastWalkMs = 0L
        main.removeCallbacksAndMessages(null)
        isSettledReadPending = false
        shown = null
        lastLoggedShape = ""
    }

    fun onEvent(service: SteeringWheelKeyService, event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (!NavPackages.isGoogle(pkg)) return
        val isClick = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        val isWindowEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!isClick && !isWindowEvent) return
        val nowMs = System.currentTimeMillis()
        if (!isClick) readOnceSettled(service)
        if (!isClick && nowMs - lastReadMs < DEBOUNCE_MS) return
        runCatching {
            lastReadMs = nowMs
            if (!isAssistantEnabled(service)) return
            // The click first: a Start press takes its own screen away.
            if (isClick && shown != null && noteClick(event, nowMs)) return
            readWindow(service, nowMs, isClick)
            if (isClick) noteClick(event, nowMs)
        }.onFailure { Log.w(TAG, "destination read failed: ${it.javaClass.simpleName}") }
    }

    /**
     * One more read [WALK_DEBOUNCE_MS] from now: the debounce may drop the last event of a screen
     * that then stays still, and a still screen sends no other.
     */
    private fun readOnceSettled(service: SteeringWheelKeyService) {
        if (isSettledReadPending) return
        isSettledReadPending = true
        main.postDelayed({
            isSettledReadPending = false
            runCatching {
                val nowMs = System.currentTimeMillis()
                lastReadMs = nowMs
                if (isAssistantEnabled(service)) readWindow(service, nowMs, isWalkWanted = true)
            }.onFailure { Log.w(TAG, "destination read failed: ${it.javaClass.simpleName}") }
        }, WALK_DEBOUNCE_MS)
    }

    private fun isAssistantEnabled(context: Context): Boolean =
        context.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .getBoolean(SettingsRepository.KEY_VOICE_ENABLED, false)

    private fun readWindow(service: SteeringWheelKeyService, nowMs: Long, isWalkWanted: Boolean) {
        val root = service.findNavigatorRoot() ?: return
        try {
            val pkg = root.packageName?.toString() ?: return
            if (!NavPackages.isGoogle(pkg)) return
            val isWalkDue = isWalkWanted || nowMs - lastWalkMs >= WALK_DEBOUNCE_MS
            val allowWalk = isWalkDue && !NavGuidanceHub.isGoogleRouteEstablished(nowMs)
            if (allowWalk) lastWalkMs = nowMs
            when (val result = GoogleMapsDestinationReader.read(root, allowWalk)) {
                is GoogleMapsDestinationReader.Result.Preview -> {
                    sight(Shown(result.destination, result.stops, isPreview = true), nowMs)
                    logShape("preview stops=${result.stops}", result.destination)
                }
                is GoogleMapsDestinationReader.Result.Place -> {
                    sight(Shown(result.destination, stops = 1, isPreview = false), nowMs)
                    logShape("place", result.destination)
                }
                // A read without the due walk proves nothing about a page known by its structure only.
                GoogleMapsDestinationReader.Result.None -> if (isWalkDue) shown = null
            }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }

    private fun sight(screen: Shown, nowMs: Long) {
        shown = screen
        NavGuidanceHub.sightGoogleDestination(screen.destination, nowMs, screen.stops, screen.isPreview)
    }

    /** Reports a click on a Start control, for the destination [shown] at that moment; false for other clicks. */
    private fun noteClick(event: AccessibilityEvent, nowMs: Long): Boolean {
        if (!isStartClick(event)) return false
        Log.i(TAG, "start click seen")
        shown?.let { sight(it, nowMs) }
        NavGuidanceHub.noteGoogleStart(nowMs)
        return true
    }

    private fun isStartClick(event: AccessibilityEvent): Boolean {
        val source = event.source
            ?: return GoogleMapsStartButton.isStartLabel(event.text.orEmpty() + event.contentDescription)
        try {
            val place = shown?.takeIf { !it.isPreview }?.destination
            return GoogleMapsDestinationReader.isStartControl(source, place)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { source.recycle() }
        }
    }

    /** Logs the shape only (kind and length bucket), once per change; never the text. */
    private fun logShape(kind: String, destination: String) {
        val shape = "$kind len=${destination.length / 20 * 20}+"
        if (shape == lastLoggedShape) return
        lastLoggedShape = shape
        Log.i(TAG, "destination candidate: $shape")
    }
}
