package com.bydmate.app.voice

import android.content.Context
import android.media.AudioManager
import com.bydmate.app.R
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.DetachedTurnResult
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.util.AppStrings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Voice actions fired by automations ("speak" / "agent_query" kinds). Lives ABOVE both the
 * voice stack and the dispatcher: ActionDispatcher reaches it via dagger.Lazy, because a plain
 * edge would close the DI cycle ActionDispatcher -> here -> AssistantEngine -> TurnRunner tools
 * -> automation port -> ActionDispatcher. Owns what the voice session normally owns: orb
 * lifecycle (announce() alone never shows the orb), music ducking (TtsEngine plays raw, no
 * audio focus; none of its own when the speaking action is PAUSE, which the media coordinator
 * handles), and busy arbitration (a live voice session always wins; automation requests
 * are dropped with a journaled reason, never queued — a stale morning summary must not play
 * after a real dialog).
 *
 * A spoken `agent_query` answer is also reported to the [SessionTranscriptRecorder] when one is
 * injected, for the detached turn's chain, so the transcript's TTS line is complete even though
 * this speech runs outside the Stage.
 */
@Singleton
class VoiceAutomationActions @Inject @Suppress("LongParameterList") constructor( // Hilt-injected dependencies
    private val ttsEngine: TtsEngine,
    private val audioCapture: AudioCapture,
    private val gate: VoiceGate,
    private val assistantEngine: dagger.Lazy<AssistantEngine>,
    private val voiceController: dagger.Lazy<VoiceController>,
    private val settings: AssistantSettings,
    @ApplicationContext private val context: Context,
    private val strings: AppStrings,
    private val autoVoiceDuck: AutoVoiceDuck = AutoVoiceDuck.OFF,
    private val echoFilter: SelfEchoFilter = SelfEchoFilter(),
    private val speechStream: SpeechStreamRecord = SpeechStreamRecord(),
    private val transcript: SessionTranscriptRecorder? = null,
) {
    private val ownBusy = AtomicBoolean(false)
    @Volatile private var lastAgentQueryAt = 0L

    /** Test seams (JVM tests must not touch the real static overlay / clock). */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }
    internal var isOrbShowing: () -> Boolean = { ListeningOverlay.isShowing() }
    internal var canShowOrb: () -> Boolean = { ListeningOverlay.canShow(context) }
    internal var showOrb: suspend (String) -> Unit = { ListeningOverlay.show(context, it) }
    internal var showOrbAnswer: (String) -> Unit = { ListeningOverlay.showAnswer(it) }
    internal var hideOrb: () -> Unit = { ListeningOverlay.hide() }
    internal var speakAction: () -> MediaAction = {
        VoiceAudioPrefs.mediaOnSpeak(
            context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE),
        )
    }

    /** Automation action "speak": say [text] verbatim (no persona wrapper -- the text is the
     *  user's own rule content, not an agent reply). */
    suspend fun speak(text: String): DispatchResult {
        val t = text.trim()
        if (t.isEmpty()) return DispatchResult(false, strings.get(R.string.dispatch_speak_text_missing))
        gateReason()?.let { return DispatchResult(false, it) }
        return speakGuarded(t)
    }

    /** Common gates for both actions. Null = allowed. */
    private fun gateReason(): String? = when {
        !gate.isEnabled() -> strings.get(R.string.dispatch_voice_assistant_off)
        !gate.ttsEnabled() -> strings.get(R.string.dispatch_voice_tts_off)
        voiceController.get().sessionActive() -> strings.get(R.string.dispatch_voice_session_active)
        else -> null
    }

    /**
     * Speaks [text] as raw TTS outside a voice session and waits for it to drain. A `speak` that
     * took the text primes the shared [SelfEchoFilter] with it, so a voice session the driver
     * starts while it plays recognizes an echo of it as our own speech.
     */
    private suspend fun speakGuarded(text: String): DispatchResult {
        // Re-check before acquiring anything: a live voice session may have started while
        // the agent query was in flight (up to AGENT_QUERY_TIMEOUT_MS). Nothing was acquired
        // yet so no cleanup is needed -- return the same reason the entry gate uses.
        if (voiceController.get().sessionActive()) {
            return DispatchResult(false, strings.get(R.string.dispatch_voice_session_active))
        }
        if (!ownBusy.compareAndSet(false, true)) {
            return DispatchResult(false, strings.get(R.string.dispatch_voice_busy))
        }
        try {
            val showedOrb = showOrbIfFree(text)
            // TtsEngine plays raw AudioTrack audio: no audio focus, no ducking -- duck here.
            // restoreMusic and hideOrb are in a finally so cancellation mid-drain never leaks
            // the duck (music stuck silent) or the orb (stranded on screen). #353: the firmware
            // ducks instead when it takes the stock assistant's call; otherwise the duck runs the
            // media duck and gives it back on deactivate.
            var duckLease: AutoVoiceDuck.Lease? = null
            var focusTaken = false
            var ok = false
            var timedOut = false
            try {
                // With PAUSE the media coordinator handles the players on the speaking edge.
                val isPauseOnSpeak = runCatching { speakAction() == MediaAction.PAUSE }.getOrDefault(false)
                val duckMedia: () -> Int? = { if (isPauseOnSpeak) null else audioCapture.duckMusic() }
                duckLease = autoVoiceDuck.activate(duckMedia, audioCapture::restoreMusic)
                focusTaken = !isPauseOnSpeak && prepareSharedMediaSpeech()
                ok = runCatching { ttsEngine.speak(text) }.getOrDefault(false)
                if (ok) {
                    echoFilter.noteSpoken(text)
                    timedOut = !awaitSpeechDrained()
                }
            } finally {
                if (focusTaken) runCatching { audioCapture.abandonTransientMediaFocus() }
                duckLease?.let { autoVoiceDuck.deactivate(it) }
                if (showedOrb) runCatching { hideOrb() }
            }
            return when {
                timedOut -> DispatchResult(false, strings.get(R.string.dispatch_voice_speak_timeout))
                ok -> DispatchResult(true)
                else -> DispatchResult(false, strings.get(R.string.dispatch_voice_speak_failed))
            }
        } finally {
            ownBusy.set(false)
        }
    }

    /**
     * Shows the orb with [text] only if nobody else owns it, so someone else's orb is never hidden
     * later. Returns true when this call showed it. A [CancellationException] is rethrown so the
     * caller's scope cancellation still propagates through the `runCatching`.
     */
    private suspend fun showOrbIfFree(text: String): Boolean {
        if (isOrbShowing() || !canShowOrb()) return false
        val showed = runCatching { showOrb(text) }
            .onFailure { if (it is CancellationException) throw it }
            .isSuccess
        if (showed) runCatching { showOrbAnswer(text) }
        return showed
    }

    /**
     * Waits for enqueued speech to start playing and then drain. Returns false after stopping TTS
     * when it did not finish within [SPEAK_TIMEOUT_MS], so it does not keep playing after the action returns.
     */
    private suspend fun awaitSpeechDrained(): Boolean {
        val completed = withTimeoutOrNull(SPEAK_TIMEOUT_MS) {
            // speak() only enqueues; wait for playback to start, then to drain.
            withTimeoutOrNull(SPEAK_START_TIMEOUT_MS) { ttsEngine.speaking.first { it } }
            ttsEngine.speaking.first { !it }
        }
        if (completed != null) return true
        runCatching { ttsEngine.stop() }
        return false
    }

    /**
     * When speech plays on the media stream the lease's media duck would keep the speech itself
     * at the duck index, so the stream goes back to the driver's level and other players are
     * paused with transient focus instead; the lease's restore on deactivate is unchanged (the
     * duck depth is not touched). Does nothing while the firmware owns the duck or a voice session
     * is open (its media coordinator owns the policy then). Returns true when focus was taken and
     * must be abandoned by the caller.
     */
    private fun prepareSharedMediaSpeech(): Boolean {
        val sharesMedia = runCatching { speechStream.streamType() == AudioManager.STREAM_MUSIC }.getOrDefault(false)
        if (!sharesMedia || autoVoiceDuck.isActive() || voiceController.get().sessionActive()) return false
        runCatching { audioCapture.setDuckLevel(Int.MAX_VALUE) }
        return runCatching { audioCapture.requestTransientMediaFocus() }.getOrDefault(false)
    }

    /** Automation action "agent_query": run [prompt] as an isolated detached turn of the assistant
     *  engine and speak the answer (Section 4.17). A live or detached turn already running reports
     *  busy; the engine's switched-off gate ([AssistantFailure.DISABLED]) reports the agent-off
     *  reason without a request. Cooldown is a runaway brake on top of the per-rule cooldown:
     *  fireVoiceRule bypasses rule cooldowns, so a misconfigured rule chain must hit a wall here. */
    suspend fun agentQuery(prompt: String): DispatchResult {
        val p = prompt.trim().take(MAX_PROMPT_CHARS)
        if (p.isEmpty()) return DispatchResult(false, strings.get(R.string.dispatch_agent_query_prompt_missing))
        gateReason()?.let { return DispatchResult(false, it) }
        val now = nowMs()
        if (now - lastAgentQueryAt < AGENT_QUERY_COOLDOWN_MS) {
            return DispatchResult(false, strings.get(R.string.dispatch_agent_query_cooldown, AGENT_QUERY_COOLDOWN_MS / 1000))
        }
        lastAgentQueryAt = now
        val result = withTimeoutOrNull(AGENT_QUERY_TIMEOUT_MS) { assistantEngine.get().runDetached(p) }
            ?: return DispatchResult(false, strings.get(R.string.dispatch_agent_timeout))
        return when (result) {
            DetachedTurnResult.Busy -> DispatchResult(false, strings.get(R.string.dispatch_voice_busy))
            is DetachedTurnResult.Completed -> speakAgentOutput(result.output)
        }
    }

    /** Speaks a completed detached turn's reply. A failed turn reports its localized failure
     *  phrase, except the switched-off assistant ([AssistantFailure.DISABLED]) which reports the
     *  agent-off reason; a turn preempted by a live voice session reports that session as active. */
    private suspend fun speakAgentOutput(output: TurnOutput): DispatchResult = when (output.outcome) {
        TurnOutcome.COMPLETED -> {
            val reply = output.finalReply?.trim().orEmpty()
            if (reply.isEmpty()) {
                DispatchResult(false, strings.get(R.string.dispatch_voice_speak_failed))
            } else {
                val result = speakGuarded(reply)
                if (result.success) {
                    transcript?.onDetachedSpokenLine(output.chainId.ifEmpty { output.sessionId }, reply)
                }
                result
            }
        }
        TurnOutcome.FAILED -> {
            val failure = output.failure ?: AssistantFailure.INTERNAL_ERROR
            if (failure == AssistantFailure.DISABLED) {
                DispatchResult(false, strings.get(R.string.dispatch_agent_off))
            } else {
                DispatchResult(false, VoiceOverlayText.failurePhrase(settings.voiceLanguage(), failure))
            }
        }
        TurnOutcome.CANCELLED -> DispatchResult(false, strings.get(R.string.dispatch_voice_session_active))
    }

    companion object {
        internal const val SPEAK_TIMEOUT_MS = 30_000L
        internal const val SPEAK_START_TIMEOUT_MS = 3_000L
        internal const val AGENT_QUERY_COOLDOWN_MS = 30_000L
        internal const val AGENT_QUERY_TIMEOUT_MS = 60_000L
        internal const val MAX_PROMPT_CHARS = 500
    }
}
