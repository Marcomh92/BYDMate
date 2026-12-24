package com.bydmate.app.phonelink

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/** The link clock state: offset to the phone's clock, the phone's time zone and skew flags. */
data class LinkClockState(
    /** Phone `now_ms` minus the head unit's wall clock at the last sync. */
    val offsetMs: Long = 0L,
    /** IANA time zone reported by the phone, or null before the first sync. */
    val phoneTz: String? = null,
    /** Local wall clock at the last sync, in epoch milliseconds. */
    val syncedAtWallMs: Long = 0L,
    /** Whether the last sync saw a skew above [LinkClockSync.SKEW_LOG_MS]. */
    val skewed: Boolean = false,
) {
    /** Whether at least one sync happened. */
    val synced: Boolean get() = syncedAtWallMs != 0L
}

/**
 * Tracks the offset between the head unit's clock and the phone's clock from `session.hello`
 * and every `session.ping` response (LP.11).
 *
 * Calendar and reminder times use [LinkClockState.phoneTz]. A skew above
 * [SKEW_LOG_MS] is logged once and again when it grows by more than [SKEW_LOG_MS]; a skew above
 * [CLOCK_MISMATCH_MS] refuses writes through [isClockMismatch]. The log line carries only the
 * offset, never content (LP.12).
 */
class LinkClockSync(
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val logWarn: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    private val _state = MutableStateFlow(LinkClockState())

    /** Current clock state; updates on every `session.hello`, `session.status` and `session.ping`. */
    val state: StateFlow<LinkClockState> = _state.asStateFlow()

    /** Records the phone's [phoneNowMs] and [tz], observed against the local wall clock now. */
    @Synchronized
    fun onPhoneTime(phoneNowMs: Long, tz: String) {
        val local = wallClock()
        val previous = _state.value
        val offset = phoneNowMs - local
        val skewed = abs(offset) > SKEW_LOG_MS
        _state.value = LinkClockState(offsetMs = offset, phoneTz = tz, syncedAtWallMs = local, skewed = skewed)
        val grew = abs(offset - previous.offsetMs) > SKEW_LOG_MS
        if (skewed && (!previous.skewed || grew)) {
            logWarn("Phone link clock skew ${offset} ms")
        }
    }

    /** The phone's time zone from the last sync, or null before the first sync. */
    fun phoneTz(): String? = _state.value.phoneTz

    /** The phone's current clock time in epoch milliseconds, estimated from the last offset. */
    fun phoneNowMs(): Long = wallClock() + _state.value.offsetMs

    /** The head unit's current clock time in epoch milliseconds. */
    fun localNowMs(): Long = wallClock()

    /** True when the last sync saw a skew above [CLOCK_MISMATCH_MS]; writes are then refused. */
    fun isClockMismatch(): Boolean {
        val value = _state.value
        return value.synced && abs(value.offsetMs) > CLOCK_MISMATCH_MS
    }

    /** Drops the offset and zone (for tests or after unpairing). */
    fun reset() {
        _state.value = LinkClockState()
    }

    companion object {
        /** LP.11 / plan section 4.3.2: a skew above 60 s is logged. */
        const val SKEW_LOG_MS = 60_000L

        /** Plan section 4.3.2: above 5 minutes, writes are refused with `clock_mismatch`. */
        const val CLOCK_MISMATCH_MS = 5 * 60_000L

        private const val TAG = "LinkClock"
    }
}
