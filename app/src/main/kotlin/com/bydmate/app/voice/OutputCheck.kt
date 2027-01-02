package com.bydmate.app.voice

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.bydmate.app.assistant.signals.CallActivityProbe
import com.bydmate.app.data.vehicle.AutoVoiceReply
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.AudioMonitor
import com.bydmate.app.helper.HelperBinderProtocol
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/** What the firmware voice mode did not do during an [OutputCheck]. */
enum class VoiceModeProblem {
    /** It did not switch on, so the method that needs it was not played. */
    NOT_SWITCHED_ON,

    /** It could not be confirmed off; no method was played while that was so. */
    STILL_ON,
}

/**
 * The in-car output check: beeps and speaks a numbered phrase through every
 * [AssistantOutputMethod] of one route while STREAM_MUSIC is at zero, so only a method with a
 * volume of its own can be heard, and writes a report of what the car did with each. A method
 * without the voice mode only plays while that mode is confirmed off.
 *
 * The media level is held as a paused-media hold on [AudioCapture], which restores it on release,
 * over anything the driver turned meanwhile, and after a process death at service start. Plays
 * through its own engine so the media policy of real speech does not react. All calls belong on
 * the main thread; only one [run] at a time.
 */
@Singleton
@Suppress("TooManyFunctions", "LongParameterList") // one run: its collaborators, steps, restore and report
class OutputCheck @Inject constructor(
    @ApplicationContext context: Context,
    @Named(ENGINE_NAME) private val engine: Lazy<TtsEngine>,
    private val target: OutputCheckTarget,
    private val audioCapture: AudioCapture,
    private val autoVoiceDuck: AutoVoiceDuck,
    private val helper: HelperClient,
    private val beeper: MethodBeeper? = null,
    private val speechFocus: SpeechAudioFocus? = null,
) {
    private val prefs = context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var voiceLease: AutoVoiceDuck.Lease? = null
    private var isMediaHeld = false
    private var isRunning = false

    /** The voice mode trouble of the last [run], or null. */
    var voiceModeProblem: VoiceModeProblem? = null
        private set

    private val played = mutableListOf<AssistantOutputMethod>()

    /** The methods that made a sound in the last [run]: the only ones to choose from. */
    val playedMethods: List<AssistantOutputMethod>
        get() = played.toList()

    private var voiceModeReply: AutoVoiceReply? = null

    /** The methods [run] plays for [route] on this car, in that order. */
    fun methods(route: AssistantOutputRoute): List<AssistantOutputMethod> =
        AssistantOutputMethod.forRoute(route).filter { method ->
            method != AssistantOutputMethod.STREAM_6 ||
                audioStreamAvailable(audioManager, (method.candidate as RouteCandidate.Stream).streamType)
        }

    /**
     * True while a phone call rings or runs, another app holds a call audio mode, or the media
     * volume still belongs to the car just after a call ([AudioCapture.carCall]).
     */
    fun isCallActive(): Boolean {
        val mode = audioManager.mode
        val isOtherMode = mode != AudioManager.MODE_NORMAL && !CommunicationSpeechMode.isOwnMode(mode)
        return CallActivityProbe.active() || isOtherMode || audioCapture.carCall.phase() != CarCallPhase.IDLE
    }

    /** True while something else already owns the media volume. */
    fun isMediaVolumeOwned(): Boolean = audioCapture.pendingRestoreVolume() != null

    /**
     * Plays the [methods] of [route] in order, reporting each index to [onStep] before it sounds.
     * Returns false when a call cut the check short or the voice mode could not be confirmed off
     * beforehand ([voiceModeProblem]). The media volume is back when this returns, throws or is
     * cancelled.
     */
    suspend fun run(route: AssistantOutputRoute, onStep: (Int) -> Unit): Boolean {
        val report = mutableListOf("output check: route=${route.prefValue} sdk=${Build.VERSION.SDK_INT}")
        voiceModeProblem = null
        voiceModeReply = null
        played.clear()
        isRunning = true
        AudioMonitor.event("tts", "output-check-start") { listOf("route" to route.prefValue) }
        try {
            // A level left low by a killed process must not be taken for the driver's own.
            audioCapture.restoreStuckDuck()
            if (!isVoiceModeOffBeforeStart(report)) return false
            return playAll(route, report, onStep)
        } finally {
            abort()
            save(report)
            AudioMonitor.event("tts", "output-check-end") { listOf("played" to played.map { it.prefValue }) }
        }
    }

    private suspend fun playAll(
        route: AssistantOutputRoute,
        report: MutableList<String>,
        onStep: (Int) -> Unit,
    ): Boolean {
        report += "before: ${audioSnapshot()}"
        val baseline = helper.readAudioDiag()
        report += baseline?.streamState?.lines() ?: listOf("dumpsys audio: helper unavailable")
        val seenMcuLines = baseline?.mcuVolumeLines?.lines().orEmpty().toMutableSet()
        methods(route).forEachIndexed { index, method ->
            if (isStoppedByCall(report)) return false
            onStep(index)
            report += "--- ${index + 1}. ${method.prefValue}"
            play(method, index + 1, report)
            if (isStoppedByCall(report)) return false
            // The voice mode method plays last: nothing else would follow a failed off call.
            if (method.usesVoiceMode && !confirmVoiceModeOff(report, voiceModeReply)) return true
            val newLines = helper.readAudioDiag()?.mcuVolumeLines?.lines().orEmpty()
                .filter { it.isNotBlank() && seenMcuLines.add(it) }
            report += newLines.ifEmpty { listOf("no new setMCUVolume lines") }
            delay(GAP_MS)
        }
        return true
    }

    private fun isStoppedByCall(report: MutableList<String>): Boolean {
        val isStopped = isCallActive()
        if (isStopped) report += "stopped: call"
        return isStopped
    }

    // A marker of an earlier version does not say whether its on call ever got through, so one on
    // call of our own settles that before the check gives up.
    private suspend fun isVoiceModeOffBeforeStart(report: MutableList<String>): Boolean {
        if (autoVoiceDuck.confirmOff(VOICE_MODE_WAIT_MS)) return true
        if (isStoppedByCall(report)) return false
        val (lease, reply) = autoVoiceDuck.activateForCheck(VOICE_MODE_WAIT_MS)
        autoVoiceDuck.deactivate(lease)
        report += "voice mode probe: ${replyText(reply)}"
        return confirmVoiceModeOff(report, reply)
    }

    // An on call that threw or is unsupported cannot have left the voice mode on, whatever the off
    // call says. Waits for the queued off call either way.
    private suspend fun confirmVoiceModeOff(report: MutableList<String>, onReply: AutoVoiceReply?): Boolean {
        val isOff = autoVoiceDuck.confirmOff(VOICE_MODE_WAIT_MS)
        val isRuledOut = onReply?.outcome == HelperBinderProtocol.AUTO_VOICE_FAILED ||
            onReply?.outcome == HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED
        if (isOff || isRuledOut) return true
        voiceModeProblem = VoiceModeProblem.STILL_ON
        report += "voice mode: off not confirmed"
        return false
    }

    private fun replyText(reply: AutoVoiceReply?): String {
        val answer = when (reply?.outcome) {
            null -> "no answer"
            HelperBinderProtocol.AUTO_VOICE_APPLIED -> "applied"
            HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED -> "unsupported"
            else -> "failed"
        }
        return "$answer ${reply?.detail.orEmpty()}".trim()
    }

    /** Stops the playing method and gives back its audio focus, the voice mode and the media volume; idempotent. */
    fun abort() {
        if (!isRunning) return
        stopMethod()
        releaseMedia()
        isRunning = false
    }

    private suspend fun play(method: AssistantOutputMethod, number: Int, report: MutableList<String>) {
        muteMedia()
        target.method = method
        target.openedTrack = null
        // Clears the focus result of whatever played before.
        speechFocus?.release()
        try {
            if (method.usesVoiceMode && !takeVoiceMode(report)) return
            val isBeepPlayed = beeper?.playThrough(method)
            if (isBeepPlayed == true) played += method
            if (isBeepPlayed == false) report += "beep: not played"
            speakNumber(method, number, report)
            if (method.usesFocus) report += "focus: ${speechFocus?.lastResult ?: "not requested"}"
        } finally {
            stopMethod()
        }
    }

    private suspend fun speakNumber(method: AssistantOutputMethod, number: Int, report: MutableList<String>) {
        val speech = engine.get()
        speech.reload()
        val queue = speech.startQueue()
        if (queue == null) {
            report += "not played: no voice available"
            return
        }
        queue.enqueue(phrase(number))
        queue.finish()
        var snapshot: String? = null
        val finished = withTimeoutOrNull(PLAY_TIMEOUT_MS) {
            coroutineScope {
                val playback = async { queue.awaitPlayed() }
                while (!playback.isCompleted && !isCallActive()) {
                    if (snapshot == null && speech.audible()) {
                        delay(SNAPSHOT_DELAY_MS)
                        snapshot = audioSnapshot()
                    }
                    delay(POLL_MS)
                }
                playback.cancel()
            }
        }
        val isSpeechPlayed = target.openedTrack != null || snapshot != null
        if (isSpeechPlayed && method !in played) played += method
        report += "track: ${trackText(method, target.openedTrack)}"
        report += "playing: ${snapshot ?: "never audible"}"
        if (finished == null) report += "playback did not finish"
    }

    private fun stopMethod() {
        if (target.method != null) engine.get().stop()
        target.method = null
        // At once, without the tail: the focus of one method must not overlap the next one.
        speechFocus?.release()
        voiceLease?.let(autoVoiceDuck::deactivate)
        voiceLease = null
    }

    // Asks through AutoVoiceDuck for its marker and off retries, and waits for the daemon's answer.
    private suspend fun takeVoiceMode(report: MutableList<String>): Boolean {
        val (lease, reply) = autoVoiceDuck.activateForCheck(VOICE_MODE_WAIT_MS)
        voiceLease = lease
        voiceModeReply = reply
        report += "voice mode: ${replyText(reply)}"
        if (reply?.outcome == HelperBinderProtocol.AUTO_VOICE_APPLIED) return true
        voiceModeProblem = VoiceModeProblem.NOT_SWITCHED_ON
        report += "not played: voice mode not on"
        return false
    }

    // A driver who turned the knob ends the hold's writing: give the level back and hold again.
    private fun muteMedia() {
        if (isMediaHeld && audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) return
        releaseMedia()
        audioCapture.claimPausedMedia(knobSetsAssistantVolume = true)
        isMediaHeld = true
        audioCapture.setPausedMediaLevel(0)
    }

    private fun releaseMedia() {
        if (!isMediaHeld) return
        isMediaHeld = false
        audioCapture.releasePausedMedia()
    }

    private fun audioSnapshot(): String {
        val volumes = (0..LAST_STREAM).mapNotNull { stream ->
            val max = runCatching { audioManager.getStreamMaxVolume(stream) }.getOrDefault(0)
            if (max <= 0) return@mapNotNull null
            val volume = runCatching { audioManager.getStreamVolume(stream) }.getOrNull()
            "$stream=$volume/$max"
        }
        return "mode=${audioManager.mode} volumes ${volumes.joinToString(" ")}"
    }

    private fun trackText(method: AssistantOutputMethod, track: OpenedTrack?): String {
        val requested = "requested ${method.candidate}"
        if (track == null) return "$requested, not created"
        return "$requested, granted stream=${track.stream} usage=${track.usage}"
    }

    private fun phrase(number: Int): String =
        VoiceOverlayText.outputCheckNumber(VoiceLanguage.fromCode(prefs.getString(VoiceLanguage.PREF_KEY, null)), number)

    private fun save(report: List<String>) {
        report.forEach { Log.i(TAG, it) }
        prefs.edit().putString(KEY_LAST_REPORT, report.joinToString("\n")).apply()
    }

    companion object {
        /** Name of the Hilt [TtsEngine] that only plays for this check. */
        const val ENGINE_NAME = "outputCheck"
        const val KEY_LAST_REPORT = "output_check_report"

        /** The report of the last check, or null when none ran. */
        fun lastReport(prefs: SharedPreferences): String? =
            runCatching { prefs.getString(KEY_LAST_REPORT, null) }.getOrNull()

        private const val TAG = "OutputCheck"
        // The highest BYD custom stream seen in public logs is 17.
        private const val LAST_STREAM = 20
        private const val PLAY_TIMEOUT_MS = 20_000L
        private const val VOICE_MODE_WAIT_MS = 3_000L
        private const val SNAPSHOT_DELAY_MS = 300L
        private const val POLL_MS = 50L
        // A pause the driver can tell the methods apart by.
        private const val GAP_MS = 700L
    }
}
