package com.bydmate.app.assistant.signals

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.bydmate.app.voice.ReportOnChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Current call state (Section 4.7.4): an active call and/or a ringing phone. */
data class CallState(
    val active: Boolean = false,
    val ringing: Boolean = false,
) {
    /** True while a call is ringing or active. */
    val busy: Boolean get() = active || ringing
}

/**
 * Process-wide call-activity probe for consumers built before [CallStatePort] is created (the
 * conversation idle timer, the dialer and the voice controller). [AndroidCallStatePort] keeps
 * both readings current; a caller may also replace them in tests. Defaults to no call.
 */
object CallActivityProbe {
    /** True while a call is ringing or active (the idle timer and speech-suppression hold). */
    @Volatile
    var active: () -> Boolean = { false }

    /** True only while a call is off-hook; a merely ringing phone is not in a call (CLL-04, CLL-12). */
    @Volatile
    var inCall: () -> Boolean = { false }
}

/**
 * Call state for the harness (Section 4.7.4). With the link connected, call state comes from
 * the `calls.state` push; without it an active call comes from `TelecomManager.isInCall` and the
 * [AudioManager] call mode, and ringing from the ringtone mode ([AndroidCallStatePort]).
 *
 * The hold rules wait while [CallState.busy], and call events start from here (P12-U2).
 */
interface CallStatePort {
    /** Latest call state. */
    val state: StateFlow<CallState>

    /** Current call state. */
    fun current(): CallState = state.value
}

/**
 * [CallStatePort] backed by the link push, `TelecomManager.isInCall` and the [AudioManager] mode.
 * A call is active when any of the three says so, except that a ringing push from the link wins
 * over telecom and audio mode:
 *
 * - [onLinkState] and [onLinkRinging] receive the `calls.state` push when the link is connected
 *   (active/ringing); [clearLinkState] drops it.
 * - [onCallAudioMode] records the AudioManager mode the car reports for a call: ringtone mode
 *   means ringing, in-call or in-communication mode means active (plan CLL-06). The
 *   `AudioManager` poll in `CallControlService` feeds it when `audioModeRingingEnabled` is on.
 * - `TelecomManager.isInCall` (with the phone-state permission) also covers a ringing phone, so
 *   it only counts as active when nothing reports ringing.
 *
 * An in-call audio mode that is left behind must not block the assistant: it is ignored once the
 * link reported the end of that call, or after it was the only evidence for
 * [MAX_AUDIO_ONLY_CALL_MS] ([MAX_AUDIO_ONLY_LINK_IDLE_MS] while the link reports no call), until
 * the mode leaves the call. Gate G5 decides which reading the car actually supports. The poll
 * loop [start] re-reads the state at [pollIntervalMs].
 */
class AndroidCallStatePort(
    context: Context,
    private val pollIntervalMs: Long = 1_000L,
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
) : CallStatePort {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val _state = MutableStateFlow(CallState())

    override val state: StateFlow<CallState> = _state.asStateFlow()

    private var linkActive: Boolean? = null
    private var linkRinging: Boolean? = null
    private var audioModeInCall: Boolean = false
    private var audioModeRinging: Boolean = false
    private var audioModeStale: Boolean = false
    private var audioOnlySinceMs: Long? = null
    private var telecomActive: Boolean = false
    // What the audio mode and telecom last said, for the monitor only. Guarded by lock.
    private var lastAudioMode: Int? = null
    private var lastTelecomInCall: Boolean = false
    private val sourcesReport = ReportOnChange("call", "sources")

    /**
     * Feeds a link `ringing` push and publishes it before returning. It overrules what telecom and
     * the audio mode said before it. Ignored while the link itself reports an active call, where
     * a second ringing call must leave that call active (CLL-03).
     */
    fun onLinkRinging() {
        synchronized(lock) {
            if (linkActive == true) return
            linkActive = false
            linkRinging = true
        }
        refresh()
    }

    /** Feeds the link `calls.state` push; a null field keeps what was pushed before. */
    fun onLinkState(active: Boolean? = null, ringing: Boolean? = null) {
        synchronized(lock) {
            // The link saw the call end while the car still reports an in-call audio mode.
            if (linkActive == true && active == false && audioModeInCall) audioModeStale = true
            if (active != null) linkActive = active
            if (ringing != null) linkRinging = ringing
        }
        refresh()
    }

    /** Clears the link-pushed state so the fallback sources apply again (link disconnected). */
    fun clearLinkState() {
        synchronized(lock) {
            linkActive = null
            linkRinging = null
        }
        refresh()
    }

    /**
     * Records the AudioManager mode for the ringing/in-call fallback signal: ringtone mode sets
     * ringing, in-call or in-communication mode sets active (plan CLL-06). Fed by the poll in
     * `CallControlService` when audio-mode ringing is enabled; null means no signal yet.
     */
    fun onCallAudioMode(mode: Int?) {
        synchronized(lock) {
            lastAudioMode = mode
            audioModeRinging = mode == AudioManager.MODE_RINGTONE
            audioModeInCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
            if (!audioModeInCall) audioModeStale = false
        }
        refresh()
    }

    override fun current(): CallState {
        val telecom = telecomInCall()
        return synchronized(lock) {
            lastTelecomInCall = telecom
            val ringing = linkRinging ?: audioModeRinging
            // A pushed ring overrules local evidence, also evidence that was there before it.
            val pushedRinging = linkRinging == true
            // TelecomManager counts a ringing phone as in a call: it starts to mean "active"
            // only when nothing rings, and stays so while it keeps reporting.
            telecomActive = telecom && !pushedRinging && (telecomActive || !(ringing || audioModeRinging))
            val audioActive = !pushedRinging && audioModeSaysActive()
            CallState(active = linkActive == true || telecomActive || audioActive, ringing = ringing)
        }
    }

    /** Whether the audio mode still counts as evidence of a call; callers hold [lock]. */
    private fun audioModeSaysActive(): Boolean {
        val audioOnly = audioModeInCall && linkActive != true && !telecomActive
        if (!audioOnly) {
            audioOnlySinceMs = null
            return audioModeInCall && !audioModeStale
        }
        val since = audioOnlySinceMs ?: elapsedClock().also { audioOnlySinceMs = it }
        val limitMs = if (linkActive == false) MAX_AUDIO_ONLY_LINK_IDLE_MS else MAX_AUDIO_ONLY_CALL_MS
        if (elapsedClock() - since >= limitMs) audioModeStale = true
        return !audioModeStale
    }

    /**
     * Polls [current] into [state] while [scope] is active. A throwing poll is logged and
     * skipped so one bad reading neither stops the poll nor kills [scope].
     */
    fun start(scope: CoroutineScope) {
        refreshOrLog()
        scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                refreshOrLog()
            }
        }
    }

    /** Re-reads the sources and publishes the result to [state]. */
    fun refresh() {
        // A slower reader must not overwrite a newer state: update re-reads when it lost the race.
        _state.update { current() }
        CallActivityProbe.active = { _state.value.busy }
        CallActivityProbe.inCall = { _state.value.active }
        sourcesReport.report {
            synchronized(lock) {
                listOf(
                    "link_active" to linkActive,
                    "link_ringing" to linkRinging,
                    "telecom_in_call" to lastTelecomInCall,
                    "telecom_counts" to telecomActive,
                    "audio_mode" to lastAudioMode,
                    "audio_stale" to audioModeStale,
                    "active" to _state.value.active,
                    "ringing" to _state.value.ringing,
                )
            }
        }
    }

    /** [refresh] for the poll: a failed read is logged so a bad reading never kills the poll. */
    private fun refreshOrLog() {
        runCatching { refresh() }
            .onFailure { error -> Log.w(TAG, "call-state refresh failed: ${error.javaClass.simpleName}") }
    }

    private fun telecomInCall(): Boolean {
        val granted = runCatching {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE)
        }.getOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val telecom = runCatching { appContext.getSystemService(TelecomManager::class.java) }.getOrNull()
            ?: return false
        return runCatching { telecom.isInCall }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "CallStatePort"

        /** Longest call the audio mode alone is believed to describe. */
        const val MAX_AUDIO_ONLY_CALL_MS = 2 * 60 * 60 * 1_000L

        /**
         * The same while the connected link reports no phone call, which leaves only calls the
         * phone does not report (an internet call) or a mode that was left behind.
         */
        const val MAX_AUDIO_ONLY_LINK_IDLE_MS = 15 * 60 * 1_000L
    }
}
