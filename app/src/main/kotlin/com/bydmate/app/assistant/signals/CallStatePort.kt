package com.bydmate.app.assistant.signals

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * conversation idle timer). [AndroidCallStatePort] keeps it current; a caller may also replace
 * it in tests. Defaults to no call.
 */
object CallActivityProbe {
    @Volatile
    var active: () -> Boolean = { false }
}

/**
 * Call state for the harness (Section 4.7.4). With the link connected, call state comes from
 * the `calls.state` push; without it an active call comes from `TelecomManager.isInCall`
 * (READ_PHONE_STATE is declared). Ringing stays link-driven until P12-U2 wires the link push
 * and the P8-S2-confirmed AudioManager ringtone/in-call mode.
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
 * [CallStatePort] backed by `TelecomManager.isInCall`, with hooks for P12-U2:
 *
 * - [onLinkState] receives the `calls.state` push when the link is connected (active/ringing)
 *   and takes precedence over the Telecom reading; [clearLinkState] returns to it.
 * - [onCallAudioMode] is the extension point for the spike-confirmed AudioManager mode; it stays
 *   ineffective until P12-U2 wires it after P8-S2 confirms that the mode reflects calls.
 *
 * P12-U2 may edit this file sequentially to complete both sources. The poll loop [start]
 * re-reads the state at [pollIntervalMs].
 */
class AndroidCallStatePort(
    context: Context,
    private val pollIntervalMs: Long = 1_000L,
) : CallStatePort {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val _state = MutableStateFlow(CallState())

    override val state: StateFlow<CallState> = _state.asStateFlow()

    private var linkActive: Boolean? = null
    private var linkRinging: Boolean? = null
    private var audioModeInCall: Boolean = false
    private var audioModeRinging: Boolean = false

    /** Feeds the link `calls.state` push; a null field leaves that field on the fallback source. */
    fun onLinkState(active: Boolean? = null, ringing: Boolean? = null) {
        synchronized(lock) {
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
     * Records the AudioManager mode for the spike-confirmed ringing/in-call signal. P12-U2 wires
     * this after P8-S2; until then the default values (false) leave ringing link-driven and an
     * active call on `TelecomManager.isInCall`.
     */
    fun onCallAudioMode(mode: Int?) {
        synchronized(lock) {
            audioModeRinging = mode == AudioManager.MODE_RINGTONE
            audioModeInCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        }
        refresh()
    }

    override fun current(): CallState {
        val active = synchronized(lock) { linkActive } ?: (telecomInCall() || synchronized(lock) { audioModeInCall })
        val ringing = synchronized(lock) { linkRinging } ?: synchronized(lock) { audioModeRinging }
        return CallState(active = active, ringing = ringing)
    }

    /** Polls [current] into [state] while [scope] is active. */
    fun start(scope: CoroutineScope) {
        refresh()
        scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                refresh()
            }
        }
    }

    /** Re-reads the sources and publishes the result to [state]. */
    fun refresh() {
        val current = current()
        _state.value = current
        CallActivityProbe.active = { _state.value.busy }
    }

    private fun telecomInCall(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val granted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val telecom = runCatching { appContext.getSystemService(TelecomManager::class.java) }.getOrNull()
            ?: return false
        return runCatching { telecom.isInCall }.getOrDefault(false)
    }
}
