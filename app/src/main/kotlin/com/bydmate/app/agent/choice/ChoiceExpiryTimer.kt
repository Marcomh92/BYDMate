package com.bydmate.app.agent.choice

import android.os.Handler
import android.os.Looper
import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Main-looper timer that expires a presented choice session after its TTL, whether or not the
 * choice overlay was actually shown (missing overlay permission, or a confirmation was visible
 * when it was presented). Keeps a per-choice-id task so replacing, resolving or cancelling a
 * session cancels its pending expiry; the callback runs outside this timer's lock.
 */
@Singleton
class ChoiceExpiryTimer @Inject constructor() {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val pending = HashMap<String, Runnable>()

    /** Schedules [onExpire] for [choiceId] in [delayMs], replacing any earlier task for that id. */
    fun schedule(choiceId: String, delayMs: Long, onExpire: (String) -> Unit) {
        val task = Runnable {
            synchronized(lock) { pending.remove(choiceId) }
            runCatching { onExpire(choiceId) }
                .onFailure { Log.w(TAG, "choice expiry failed: ${it.javaClass.simpleName}") }
        }
        synchronized(lock) {
            pending.remove(choiceId)?.let(main::removeCallbacks)
            pending[choiceId] = task
            if (!main.postDelayed(task, delayMs.coerceAtLeast(1L))) {
                pending.remove(choiceId)
                Log.w(TAG, "choice expiry schedule failed")
            }
        }
    }

    /** Cancels the pending expiry for [choiceId], if any. */
    fun cancel(choiceId: String) {
        synchronized(lock) { pending.remove(choiceId)?.let(main::removeCallbacks) }
    }

    private companion object {
        const val TAG = "ChoiceExpiry"
    }
}
