package com.bydmate.app.voice

/**
 * The legacy volume stream assistant speech really plays on.
 *
 * [SherpaTtsEngine] [publish]es the stream of the candidate it actually opened a track for, so the
 * media policy decides "speech shares the media stream" from observed playback instead of a
 * prediction that can be wrong when the engine fell back to another candidate. [streamType]
 * returns that observed value while it was opened under the route that is selected now, and the
 * [predict]ion for the selected route otherwise (before the first track, or after a route change).
 *
 * Thread-safe; the same instance is shared by the engine, the media coordinator and automation.
 * [onChanged] runs on the publishing thread, outside the record's lock, after every [publish] that
 * changed the record, so a policy already latched on the prediction can re-evaluate.
 */
class SpeechStreamRecord(
    private val currentRoute: () -> AssistantOutputRoute = { AssistantOutputRoute.AUTO },
    private val predict: (AssistantOutputRoute) -> Int? = { null },
) {
    private val lock = Any()
    private var openedStream: Int? = null
    private var openedRoute: AssistantOutputRoute? = null

    /** Invoked after the record changed; a failing callback never surfaces to [publish]'s caller. */
    @Volatile var onChanged: (() -> Unit)? = null

    /**
     * Records the stream of a track opened under [route]; a null [stream] is speech with a volume
     * of its own. Returns true when the record changed.
     */
    fun publish(stream: Int?, route: AssistantOutputRoute): Boolean {
        val changed = synchronized(lock) {
            val differs = openedStream != stream || openedRoute != route
            openedStream = stream
            openedRoute = route
            differs
        }
        if (changed) runCatching { onChanged?.invoke() }
        return changed
    }

    /** Drops the observed stream: the output of the selected route changed without a new track. */
    fun forget() {
        synchronized(lock) {
            openedStream = null
            openedRoute = null
        }
    }

    /**
     * Returns the stream speech plays on, or null when it is neither observed nor predictable or
     * has a volume of its own.
     */
    fun streamType(): Int? {
        val route = currentRoute()
        synchronized(lock) {
            if (openedRoute == route) return openedStream
        }
        return predict(route)
    }
}
