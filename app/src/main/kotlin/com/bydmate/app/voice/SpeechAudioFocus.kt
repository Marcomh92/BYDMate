package com.bydmate.app.voice

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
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
 * Holds transient audio focus with the attributes of an [AssistantOutputMethod] that
 * [uses focus][AssistantOutputMethod.usesFocus] while assistant speech or beeps sound: the car seems
 * to pick the volume it applies from the focus holder. One instance serves every player.
 *
 * The focus is given back once no registered sound was left for a short tail, which bridges the
 * clause gaps of one reply. It is never asked for while a call rings or runs, and is given back when
 * one starts. Without the focus the sound plays anyway.
 */
class SpeechAudioFocus(
    private val context: Context,
    private val isCallActive: () -> Boolean = { CallActivityProbe.active() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }

    private class Hold(val method: AssistantOutputMethod) {
        var request: AudioFocusRequest? = null
        var watch: Job? = null
        val sounds = mutableListOf<() -> Boolean>()
        var quietMs = 0L
    }

    // Guarded by this.
    private var hold: Hold? = null
    // Every write of speech asks again, so only a changed refusal is reported.
    private val refusalReport = ReportOnChange("focus", "refused")

    /**
     * What the last attempt since [release] got: `granted`, `refused` or `not requested: call`.
     * Null when there was none.
     */
    @Volatile
    var lastResult: String? = null
        private set

    /**
     * Takes the focus of [method] when [isSounding] and keeps it until no registered sound is left.
     * A held focus of another method is given back first, also when [method] is null or uses none.
     */
    @Synchronized
    fun sync(method: AssistantOutputMethod?, isSounding: () -> Boolean) {
        if (hold?.method != method) drop("method-change")
        if (method == null || !method.usesFocus || !isSounding()) return
        val manager = audioManager ?: return
        if (isCall(manager)) {
            drop("call")
            lastResult = "not requested: call"
            return
        }
        val current = hold ?: request(manager, method) ?: return
        if (isSounding !in current.sounds) current.sounds += isSounding
        current.quietMs = 0L
    }

    /** Gives the focus back at once, whatever still sounds, and clears [lastResult]. */
    @Synchronized
    fun release() {
        drop("stopped")
        lastResult = null
    }

    private fun request(manager: AudioManager, method: AssistantOutputMethod): Hold? {
        val created = Hold(method)
        val result = runCatching {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(method.candidate.toAudioAttributes())
                .setOnAudioFocusChangeListener { change -> onFocusChange(created, change) }
                .build()
            created.request = request
            manager.requestAudioFocus(request)
        }.onFailure { Log.w(TAG, "audio focus not requested", it) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val stream = (method.candidate as? RouteCandidate.Stream)?.streamType
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            lastResult = "refused"
            refusalReport.report { listOf("result" to result, "stream" to stream) }
            return null
        }
        lastResult = "granted"
        refusalReport.forget()
        AudioMonitor.event("focus", "request") { listOf("result" to result, "stream" to stream) }
        hold = created
        created.watch = scope.launch {
            do delay(POLL_MS) while (!releaseWhenQuiet(manager, created))
        }
        return created
    }

    // True once [current] is no longer held, which ends its watch.
    @Synchronized
    private fun releaseWhenQuiet(manager: AudioManager, current: Hold): Boolean {
        if (hold !== current) return true
        // A sound whose track is gone may throw: it no longer sounds.
        current.sounds.removeAll { !runCatching(it).getOrDefault(false) }
        current.quietMs = if (current.sounds.isEmpty()) current.quietMs + POLL_MS else 0L
        val why = when {
            isCall(manager) -> "call"
            current.quietMs >= TAIL_MS -> "sounds-done"
            else -> return false
        }
        drop(why)
        return true
    }

    @Synchronized
    private fun onFocusChange(changed: Hold, change: Int) {
        if (hold !== changed || change >= 0) return
        AudioMonitor.event("focus", "loss") { listOf("change" to change) }
        // Only a permanent loss ends the request; the next sound then asks again.
        if (change == AudioManager.AUDIOFOCUS_LOSS) drop("lost")
    }

    private fun drop(why: String) {
        val current = hold ?: return
        hold = null
        current.watch?.cancel()
        runCatching { current.request?.let { audioManager?.abandonAudioFocusRequest(it) } }
            .onFailure { Log.w(TAG, "audio focus not abandoned", it) }
        AudioMonitor.event("focus", "release") { listOf("why" to why) }
    }

    private fun isCall(manager: AudioManager): Boolean {
        val mode = manager.mode
        val isOtherMode = mode != AudioManager.MODE_NORMAL && !CommunicationSpeechMode.isOwnMode(mode)
        return isCallActive() || isOtherMode
    }

    private companion object {
        const val TAG = "SpeechAudioFocus"
        const val POLL_MS = 100L
        const val TAIL_MS = 1_000L
    }
}
