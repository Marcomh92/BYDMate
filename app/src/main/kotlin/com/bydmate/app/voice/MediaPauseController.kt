package com.bydmate.app.voice

/**
 * Minimal pause/resume actuator for playing media, used by [AssistantMediaCoordinator] for
 * [MediaAction.PAUSE]. Implementations fail soft: a missing notification-listener grant or a dead
 * session token reports "not paused" instead of throwing.
 */
interface MediaPauseController {

    /**
     * Pauses the currently playing media session. Any pending [resume] retry is superseded.
     *
     * @return true only when a playing session was actually paused (or the previously paused
     * session is still paused); false tells the caller to fall back to volume ducking.
     */
    fun pause(): Boolean

    /**
     * Resumes the session paused by the last successful [pause], only while it is still the
     * remembered session and still paused/present. Implementations may retry asynchronously for
     * a short bounded window while a pause settles or `play()` fails; a later [pause] or [resume]
     * supersedes those retries. Does nothing when nothing was paused or the session moved on.
     */
    fun resume()
}
