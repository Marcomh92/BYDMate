package com.bydmate.app.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.diagnostics.AudioMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Puts the car in communication mode with the built-in speaker while assistant speech or beeps
 * sound, so voice-communication audio does not go to the silent earpiece or telephony output. One
 * instance serves every player.
 *
 * The mode is never taken during a call or while another mode is set, and is given back as soon as
 * the last sound ends or a call starts. The system drops it by itself when the process dies. The
 * platform does not tell an app who holds the mode, so another app that takes it while our sound
 * plays only shows once that sound has ended.
 */
class CommunicationSpeechMode(
    private val context: Context,
    private val isCallActive: () -> Boolean = { CallActivityProbe.active() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }

    // Non-null while the mode is ours. Guarded by this, like [sounds].
    private var watch: Job? = null
    private val sounds = mutableListOf<() -> Boolean>()
    // Every write of speech asks again, so only a changed refusal is reported.
    private val refusalReport = ReportOnChange("comm", "refused")

    /** Takes the mode when [isSounding] and keeps it until no registered sound is left. */
    @Synchronized
    fun sync(isSounding: () -> Boolean) {
        if (!isSounding()) return
        val manager = audioManager ?: return
        if (watch == null) {
            val mode = manager.mode
            if (isCallActive() || (mode != AudioManager.MODE_NORMAL && !isOwnMode(mode))) {
                refusalReport.report { listOf("why" to if (isCallActive()) "call" else "mode", "mode" to mode) }
                return
            }
            refusalReport.forget()
            engage(manager)
            watch = scope.launch {
                do delay(POLL_MS) while (!releaseWhenDone(manager))
            }
        }
        if (isSounding !in sounds) sounds += isSounding
    }

    @Synchronized
    private fun releaseWhenDone(manager: AudioManager): Boolean {
        sounds.removeAll { !it() }
        val callMode = manager.mode == AudioManager.MODE_RINGTONE || manager.mode == AudioManager.MODE_IN_CALL
        if (sounds.isNotEmpty() && !isCallActive() && !callMode) return false
        AudioMonitor.event("comm", "released") {
            val why = if (sounds.isEmpty()) "sounds-done" else "call"
            listOf("why" to why, "mode" to manager.mode)
        }
        sounds.clear()
        release(manager)
        watch = null
        return true
    }

    private fun engage(manager: AudioManager) {
        ownModeUntilMs = Long.MAX_VALUE
        val result = runCatching {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.availableCommunicationDevices
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let(manager::setCommunicationDevice)
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = true
                true
            }
        }.onFailure { Log.w(TAG, "communication mode not set", it) }
        AudioMonitor.event("comm", "engaged") {
            listOf(
                "ok" to result.isSuccess, "speaker_set" to result.getOrNull(), "mode" to manager.mode,
                "error" to result.exceptionOrNull()?.let(::errorText),
            )
        }
    }

    private fun release(manager: AudioManager) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = false
            }
        }
        runCatching { manager.mode = AudioManager.MODE_NORMAL }
            .onFailure { Log.w(TAG, "communication mode not cleared", it) }
        ownModeUntilMs = SystemClock.elapsedRealtime() + MODE_SETTLE_MS
    }

    companion object {
        private const val TAG = "CommunicationSpeech"
        private const val POLL_MS = 100L
        // getMode() may still report the old mode shortly after it was cleared.
        private const val MODE_SETTLE_MS = 600L

        @Volatile
        private var ownModeUntilMs = 0L

        /**
         * True when [mode] is the communication mode set by assistant speech, not by a call. Once
         * another mode is seen after our release, a later communication mode is never ours.
         */
        fun isOwnMode(mode: Int): Boolean {
            if (mode != AudioManager.MODE_IN_COMMUNICATION) {
                if (ownModeUntilMs != Long.MAX_VALUE) ownModeUntilMs = 0L
                return false
            }
            return SystemClock.elapsedRealtime() < ownModeUntilMs
        }
    }
}
