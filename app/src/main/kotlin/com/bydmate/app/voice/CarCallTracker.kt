package com.bydmate.app.voice

import android.os.SystemClock
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.diagnostics.AudioMonitor

/** How a phone call stands for the media policy; every value but [IDLE] means the car owns STREAM_MUSIC. */
enum class CarCallPhase {
    IDLE,

    /** Ringing with no call running. */
    RINGING,
    IN_CALL,

    /** The short time after a call or ringing, while the head unit may still be changing the stream. */
    JUST_ENDED,
}

/**
 * The phone call as the media policy sees it, read from [CallActivityProbe].
 *
 * The end of a call is only noticed by a reading, so the after-call time starts at the first
 * [phase] call that finds no call; something has to keep calling it while the app runs
 * ([AudioCapture.watchCarCall]). A ringing that lasts longer than [MAX_RINGING_MS] is a state left
 * behind and counts as no call. Thread-safe and non-blocking; a failing probe reads as no call.
 */
class CarCallTracker(
    private val isRingingOrActive: () -> Boolean = { CallActivityProbe.active() },
    private val isActive: () -> Boolean = { CallActivityProbe.inCall() },
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
) {
    /** Counts the calls seen so far, so a caller can tell a new call from the one it already knew. */
    @Volatile
    var callNumber: Int = 0
        private set

    // All guarded by this.
    private var isLive = false
    private var ringingSinceMs: Long? = null
    private var endedAtMs: Long? = null
    private val phaseReport = ReportOnChange("call", "car-phase")

    /** The time of the clock the phases are measured on. */
    fun nowMs(): Long = elapsedClock()

    /** Reads the call state now. */
    @Synchronized
    fun phase(): CarCallPhase = readPhase().also { phase ->
        // Read about twice a second, so this also notices the monitor having been off.
        if (phase != CarCallPhase.IDLE || !AudioMonitor.isOn) SpeechSnapshot.expire()
        phaseReport.report {
            listOf("phase" to phase, "call" to callNumber, "ringing_since_ms" to ringingSinceMs)
        }
    }

    // Callers hold this.
    private fun readPhase(): CarCallPhase {
        val live = livePhase()
        if (live != null) {
            if (!isLive) callNumber++
            isLive = true
            endedAtMs = null
            return live
        }
        if (isLive) endedAtMs = elapsedClock()
        isLive = false
        val endedAt = endedAtMs ?: return CarCallPhase.IDLE
        if (elapsedClock() - endedAt < AFTER_CALL_MS) return CarCallPhase.JUST_ENDED
        endedAtMs = null
        return CarCallPhase.IDLE
    }

    private fun livePhase(): CarCallPhase? {
        val isInCall = runCatching(isActive).getOrDefault(false)
        val isOnlyRinging = !isInCall && runCatching(isRingingOrActive).getOrDefault(false)
        if (!isOnlyRinging) {
            ringingSinceMs = null
            return if (isInCall) CarCallPhase.IN_CALL else null
        }
        val since = ringingSinceMs ?: elapsedClock().also { ringingSinceMs = it }
        return if (elapsedClock() - since <= MAX_RINGING_MS) CarCallPhase.RINGING else null
    }

    private companion object {
        private const val AFTER_CALL_MS = 2_000L
        private const val MAX_RINGING_MS = 2 * 60_000L
    }
}
