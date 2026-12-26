package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
import com.bydmate.app.R
import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.formatClockTime
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Named

/** Mutes proactive P2 announcements for the rest of the drive (Section 4.8.4). */
fun interface BeQuietSink {
    fun muteForDrive()
}

/**
 * Incoming-call announcements, the ringing answer window and the missed-call strip
 * (Sections 4.7.2, 4.7.3, 4.7.4; AV-19).
 *
 * **Ringing.** On a `calls.state ringing` push ([phoneCallState]):
 * - a push that arrives while a call is already active (call waiting) is ignored: no speech,
 *   no window, no chime and no interruption of the active call (plan CLL-03); only a missed-call
 *   strip may follow;
 * - the first push of a call stops assistant speech and cancels a running turn like a barge-in
 *   ([AssistantVoiceBridge.interruptForCall]);
 * - with a caller (contact name or number) and `calls_announce_incoming` on, the Stage speaks
 *   `PhraseCatalog.incomingCallAnnouncement` (`<caller> is calling.`); a number without a
 *   contact name is an unknown caller and additionally needs `calls_announce_unknown`, and a
 *   hidden caller is not announced;
 * - with `calls_voice_answer` on (default off, plan O-1), the link ready for `call_control`
 *   ([CallControlService.canControl]) and a microphone that can really open
 *   ([AssistantVoiceBridge.canOpenMicrophone], plan CLL-09), `PhraseCatalog.answerPrompt`
 *   (`Answer?`) is appended and a QUESTION listening window of
 *   [AssistantBudgets.RING_ANSWER_LISTEN_MS] (doubled by [AssistantBudgets.answerWindowMs]) is
 *   opened through
 *   [AssistantVoiceBridge.openDirectWindow] only after the announcement finished playing
 *   (plan CLL-01). The window ends when a ringing state leaves ringing, when the voice answer
 *   is consumed, or when its timer elapses. The bridge revokes it — telling this announcer to
 *   cancel the timer — as soon as a listening output applied by the Stage, a turn start or
 *   interruption or the session end takes the microphone window over; the window only bounds
 *   listening, while an explicit ringing answer stays accepted while the call still rings
 *   (D-16). The session is closed only for a window that is still current
 *   ([AssistantVoiceBridge.closeDirectWindow]).
 * - While ringing and no call active, the bridge forwards only ringing-vocabulary utterances
 *   (D-16, plan CLL-02): [handle] consumes [AnswerIntent.ANSWER]/[YES] as `call_control.answer`
 *   and [AnswerIntent.DECLINE]/[NO] as `call_control.decline` once the ring's announcement has
 *   finished, while the call still rings, the voice-answer feature is on and the link is ready —
 *   also after the microphone window elapsed or was consumed, so an explicit "answer" or "yes"
 *   during ringing is never swallowed; before the announcement finished or with any other word
 *   it is ignored without starting a turn. If nothing is announced for a ring, that ring counts
 *   as finished at once.
 *   When the phone rejects an answer while the call still rings, a brief failure is spoken and
 *   the window reopens for another try (plan CLL-10). [AnswerIntent.HANG_UP] sends
 *   `call_control.hangup` during an active call; [AnswerIntent.BE_QUIET] mutes P2 through
 *   [BeQuietSink] and speaks `PhraseCatalog.beQuietAck`.
 * - When a call becomes active, every voice session (also one still warming up) and the
 *   ringing window are closed (plan CLL-04); only the driver's button may open a session during
 *   a call.
 * - With calls off (plan D-1, SET-03) a ringing push starts no ringing state, no speech window,
 *   no interruption of speech and no swallow of utterances: local commands and turns keep
 *   working. Switching calls off or clearing phone content also clears deferred missed-call
 *   strips, hides shown call strips and stops an in-flight announcement or answer window.
 *
 * **Missed calls.** On `calls.missed` with the car on and `calls_missed_strip` on, the strip
 * ([Notifier.show]) gets a [StripSpec.missedCall] with the caller, the call time and Call back
 * only when the stored number is dialable (a hidden caller has none). During an active call the
 * strip is deferred until that call ends (plan CLL-03: no surfaces into a call); the caller
 * event and contact are still recorded. The caller is registered as a `c<n>` contact in the
 * live conversation's entity store; the contact is queued with the
 * `missed call from <name> (c<n>)` event ([CallEventSink.recordMissedCall]) so both are
 * delivered into the same conversation (plan CLL-13). The strip itself carries no ref, because
 * that conversation may not be the live one. Call back mirrors the card's Call button: `DialerPort.preflight`, then
 * the app announces and dials through [Stage.announceCall] (AV-04 (c)); during an active call
 * the dialer opens only the dial screen (plan CLL-12). A hidden caller is labelled with the
 * app-language `R.string.assistant_calls_unknown_caller` (plan SET-13).
 *
 * The service starts itself when constructed (Hilt singletons are lazy; the app entry point or
 * an eager provider must touch it at launch so ringing pushes and missed calls are handled
 * before the first voice session).
 */
@Suppress("LongParameterList", "TooManyFunctions") // ports, flows, scope and settings; one small handler per concern
class IncomingCallAnnouncer(
    private val settings: AssistantSettings,
    private val stage: Stage,
    private val bridge: AssistantVoiceBridge,
    private val callControl: CallControlService,
    private val notifier: Notifier,
    private val dialer: DialerPort,
    private val phoneCallState: StateFlow<PhoneCallStateEvent>,
    private val missedCalls: SharedFlow<PhoneMissedCall>,
    private val entities: () -> EntityStore?,
    private val powered: () -> Boolean,
    private val events: CallEventSink,
    private val beQuiet: BeQuietSink,
    @Named(CallControlService.CALLS_SCOPE_NAME) private val scope: CoroutineScope,
    @ApplicationContext private val context: Context,
    private val phrases: PhraseCatalog = PhraseCatalog(),
    /**
     * Off-switch policy (D-1, SET-03/CLL-14): when calls are off there is no announcement,
     * answer window, missed-call strip, contact or call event; interruption during a call
     * stays so the assistant keeps quiet. Null treats calls as allowed for direct test calls.
     */
    private val phoneContent: PhoneContentAccess? = null,
    /**
     * The call-state port's flow (plan CLL-04): an active call closes every voice session and
     * the ringing window. Null for direct test calls that do not wire the port.
     */
    private val callStates: StateFlow<CallState>? = null,
    /**
     * Phone-content gate for D-1 eviction: registered for [PhoneContentKind.CALLS] so switching
     * calls off (and unpair/power-off clears) drops deferred missed-call strips, hides shown
     * call strips and stops an in-flight call announcement or answer window. Null in direct
     * test calls that do not wire the gate.
     */
    private val contentGate: LinkContentGate? = null,
) : AssistantVoiceBridge.CallAnswerHandler {

    private val started = AtomicBoolean(false)
    private val lock = Any()

    @Volatile
    private var ringing = false

    @Volatile
    private var ringingCaller: Caller? = null

    @Volatile
    private var answerWindowOpen = false

    /** Opaque token of the current direct answer window; null when no window is open. */
    private var answerWindowToken: Any? = null

    private var answerTimeoutJob: Job? = null

    /** Bumped for every new ringing call and when ringing ends, so a stale announcement callback opens nothing. */
    private var ringingGeneration = 0L

    /**
     * True once this ring's announcement finished (drained, was dropped by a barge-in/supersede,
     * or no announcement was made): D-16 allows an explicit ringing answer only after the
     * announcement finished. Reset for every new ringing generation and when ringing ends.
     */
    private var announcementFinished = false

    /** Ringing generation whose announcement batch is queued or speaking; null when none is. */
    private var speakingGeneration: Long? = null

    /** Generation revoked by a calls switch-off/purge; a late queued announcement stops itself. */
    private var withdrawnGeneration: Long? = null

    /** Missed-call strips held back for an active call; shown when that call ends. */
    private val deferredMissedStrips = ArrayList<StripSpec>()

    /** D-1 holder: calls switch-off and full clears drop call strips, pending speech and the answer window. */
    private val contentHolder = object : LinkContentHolder {
        override fun clearLinkContent() = withdrawCallContent()

        override fun resetLinkContent() = withdrawCallContent()
    }

    init {
        start()
    }

    /** Starts the collectors, registers the calls-content holder and installs the answer handler; idempotent. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        contentGate?.register(contentHolder, PhoneContentKind.CALLS)
        bridge.setCallAnswerHandler(this)
        scope.launch { phoneCallState.collect(::onPhoneCallState) }
        scope.launch { missedCalls.collect(::onMissedCall) }
        callStates?.let { states -> scope.launch { states.collect(::onCallStates) } }
    }

    /**
     * D-16: true while the phone rings, calls and voice answering are on and no call is active,
     * so the bridge forwards only ringing-vocabulary utterances and ignores everything else
     * without a turn (plan CLL-02). False with calls off (SET-03) or voice answering off, where
     * the ring must not swallow what the driver says.
     */
    override fun isRinging(): Boolean =
        callsAllowed() && settings.callsVoiceAnswer() && ringing && !isCallActiveNow()

    /** Local handling of a matched [AnswerIntent] (Section 4.7.3, Section 4.8.4). */
    override fun handle(intent: AnswerIntent): Boolean = when (intent) {
        AnswerIntent.BE_QUIET -> muteForDrive()
        AnswerIntent.ANSWER, AnswerIntent.YES -> takeRingingCall(answer = true)
        AnswerIntent.DECLINE, AnswerIntent.NO -> takeRingingCall(answer = false)
        AnswerIntent.HANG_UP -> hangUpActiveCall()
    }

    /** True while the driver allows phone calls (plan D-1, SET-03). */
    private fun callsAllowed(): Boolean = phoneContent?.allows(PhoneContentKind.CALLS) ?: true

    /** True while a call is off-hook, from the control service or the call-state port (plan CLL-03). */
    private fun isCallActiveNow(): Boolean = callControl.isCallActive() || callStates?.value?.active == true

    private fun onCallStates(state: CallState) {
        if (!state.active) {
            // The active call ended: missed-call strips held back during it may show now (MSG-05).
            showDeferredMissedStrips()
            // Phrases that waited for the call (a write result) are spoken once it is over.
            if (!state.busy) stage.onCallEnded()
            return
        }
        // Answering or a call starting closes the ringing window, stops all assistant speech and
        // closes every voice session, also one still starting: only the driver's button may open
        // one during a call (plan CLL-04).
        endRinging()
        bridge.stopForCall()
    }

    private fun onPhoneCallState(event: PhoneCallStateEvent) {
        if (event.state != PhoneCallState.RINGING) {
            endRinging()
            if (event.state == PhoneCallState.IDLE && !isCallActiveNow()) showDeferredMissedStrips()
            return
        }
        // A second call while a call is active stays invisible: no speech, no window and no
        // interruption of the active call (plan CLL-03).
        callControl.applyRingingPush()
        if (isCallActiveNow()) return
        // Calls off (D-1, SET-03): no ringing state, so nothing interrupts speech, opens a
        // window or swallows utterances; local commands and turns keep working.
        if (!callsAllowed()) return
        val caller = callerOf(event.name, event.number?.trim()?.takeIf { it.isNotEmpty() } ?: event.e164)
        val previousWindow = synchronized(lock) {
            if (ringing && ringingCaller == caller) return
            ringingGeneration++
            val previous = if (answerWindowOpen) answerWindowToken else null
            ringing = true
            ringingCaller = caller
            announcementFinished = false
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            previous
        }
        if (previousWindow != null) bridge.closeDirectWindow(previousWindow)
        bridge.interruptForCall()
        announceRinging(caller)
    }

    private fun endRinging() {
        val windowToken = synchronized(lock) {
            if (!ringing && ringingCaller == null) return
            ringingGeneration++
            val token = if (answerWindowOpen) answerWindowToken else null
            ringing = false
            ringingCaller = null
            announcementFinished = false
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            token
        }
        if (windowToken != null) bridge.closeDirectWindow(windowToken)
    }

    /**
     * D-1 withdrawal on the calls switch-off or a full content clear: drops deferred
     * missed-call strips, hides shown call strips, closes the answer window and stops an
     * in-flight call announcement.
     */
    private fun withdrawCallContent() {
        val windowToken: Any?
        val stopSpeech: Boolean
        synchronized(lock) {
            deferredMissedStrips.clear()
            withdrawnGeneration = ringingGeneration
            ringingGeneration++
            windowToken = if (answerWindowOpen) answerWindowToken else null
            ringing = false
            ringingCaller = null
            announcementFinished = false
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            stopSpeech = speakingGeneration != null
            speakingGeneration = null
        }
        events.dropPending()
        notifier.hideCallStrips()
        windowToken?.let(bridge::closeDirectWindow)
        if (stopSpeech) stage.interrupt()
    }

    /**
     * Marks the announcement of [generation] finished so an explicit ringing answer is allowed
     * from now on (D-16: only after the announcement finished). A stale generation changes
     * nothing.
     */
    private fun markAnnouncementFinished(generation: Long) {
        synchronized(lock) {
            if (ringing && ringingGeneration == generation) announcementFinished = true
        }
    }

    /** True when this ring's [caller] may be announced: calls on (D-1), announce on, caller known or unknown allowed. */
    private fun shouldAnnounceRinging(caller: Caller): Boolean {
        if (!callsAllowed()) return false
        if (!settings.callsAnnounceIncoming()) return false
        return caller.known || settings.callsAnnounceUnknown()
    }

    /** Announces the ringing [caller] and opens the answer window after it, unless nothing is announced. */
    private fun announceRinging(caller: Caller?) {
        val generation = synchronized(lock) { ringingGeneration }
        if (caller == null || !shouldAnnounceRinging(caller)) {
            // Nothing is announced for this ring, so there is nothing to wait for (D-16).
            markAnnouncementFinished(generation)
            return
        }
        PhoneContentPolicy.markSensitiveName(caller.spoken, PhoneContentKind.CALLS)
        val language = settings.voiceLanguage()
        val offerAnswer = settings.callsVoiceAnswer() && callControl.canControl() && bridge.canOpenMicrophone()
        val incoming = phrases.incomingCallAnnouncement(language, caller.spoken)
        val phrase = if (offerAnswer) incoming + " " + phrases.answerPrompt(language) else incoming
        // The answer window opens only after the announcement finished playing (plan CLL-01):
        // the Stage calls back once its speech drained, or at once when speech is unavailable.
        // The same drain is the D-16 instant after which an explicit answer is accepted.
        val queued = speakRingingAnnouncement(generation, phrase) {
            onRingingAnnouncementDrained(generation, openWindow = offerAnswer)
        }
        if (!queued) {
            markAnnouncementFinished(generation)
            if (offerAnswer) openAnswerWindowFor(generation)
        }
    }

    /**
     * Queues the ringing announcement of [generation] and marks it in flight so a calls
     * switch-off stops it; returns false when speech is unavailable or the ring was already
     * ended or revoked while queueing. A phrase that queued after a revocation is interrupted.
     */
    private fun speakRingingAnnouncement(generation: Long, phrase: String, onDrained: () -> Unit): Boolean {
        val current = synchronized(lock) {
            if (!ringing || ringingGeneration != generation) return false
            speakingGeneration = generation
            true
        }
        if (!current) return false
        // The phrase names the caller, so it must never reach the speech cache (D-9).
        PhoneContentPolicy.markSensitivePhrase(phrase, PhoneContentKind.CALLS)
        val queued = stage.announceAppPhrase(phrase, null, onDrained)
        val revoked = synchronized(lock) {
            if (!queued && speakingGeneration == generation) speakingGeneration = null
            withdrawnGeneration == generation
        }
        if (queued && revoked) stage.interrupt()
        return queued
    }

    /** The ringing announcement of [generation] drained or was dropped: allow an answer and open the window. */
    private fun onRingingAnnouncementDrained(generation: Long, openWindow: Boolean) {
        synchronized(lock) {
            if (speakingGeneration == generation) speakingGeneration = null
        }
        markAnnouncementFinished(generation)
        if (openWindow) openAnswerWindowFor(generation)
    }

    /**
     * Opens the answer window for the ringing call of [generation]; a stale callback opens
     * nothing. Calls, voice answer, link control and an openable microphone are re-checked at
     * every open (plan CLL-09): a switch-off or a busy microphone since the announcement queued
     * leaves the window closed.
     */
    private fun openAnswerWindowFor(generation: Long) {
        if (!callsAllowed() || !settings.callsVoiceAnswer()) return
        if (!callControl.canControl() || !bridge.canOpenMicrophone()) return
        val token = Any()
        val windowMs = AssistantBudgets.answerWindowMs(
            AssistantBudgets.RING_ANSWER_LISTEN_MS,
            settings.questionLongWait(),
        )
        synchronized(lock) {
            val windowClosed = !ringing || ringingGeneration != generation || answerWindowOpen
            if (windowClosed || isCallActiveNow()) return
            answerWindowOpen = true
            answerWindowToken = token
            cancelAnswerTimerLocked()
            answerTimeoutJob = scope.launch {
                delay(windowMs)
                onAnswerWindowTimeout(token)
            }
        }
        bridge.openDirectWindow(
            owner = token,
            output = ListeningOutput.Listen(
                mode = ListeningMode.QUESTION,
                windowMs = windowMs,
                canOpenSession = true,
            ),
            onRevoked = { onAnswerWindowRevoked(token) },
        )
        // A voice answer handled between the lock above and the registration above cleared this
        // token without finding a direct window to close; close the window just registered so an
        // already-answered call does not leave the microphone open for the whole window.
        val stillOpen = synchronized(lock) { answerWindowOpen && answerWindowToken === token }
        if (!stillOpen) bridge.closeDirectWindow(token)
    }

    /** The bridge took the window over (a turn, the Stage, a close or the session end). */
    private fun onAnswerWindowRevoked(token: Any) {
        synchronized(lock) {
            if (answerWindowToken !== token || !answerWindowOpen) return
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
        }
    }

    private fun onAnswerWindowTimeout(token: Any) {
        synchronized(lock) {
            if (answerWindowToken !== token || !answerWindowOpen) return
            answerWindowOpen = false
            answerWindowToken = null
            answerTimeoutJob = null
        }
        bridge.closeDirectWindow(token)
    }

    private fun cancelAnswerTimerLocked() {
        answerTimeoutJob?.cancel()
        answerTimeoutJob = null
    }

    /**
     * True when the driver's ringing answer may be taken right now: calls on, voice answer on,
     * ringing with no call active, link control ready and the ring's announcement finished
     * (D-16). Reads lock-guarded state, so call it under [lock].
     */
    private fun canTakeRingingCallLocked(): Boolean {
        if (!callsAllowed() || !settings.callsVoiceAnswer()) return false
        if (!ringing || !announcementFinished) return false
        return !isCallActiveNow() && callControl.canControl()
    }

    /**
     * Answers or declines the ringing call. D-16 requires calls on, the voice-answer feature on,
     * the phone ringing with no call active, link control ready, and the ring's announcement
     * finished; an explicit answer/decline phrase or bare yes/no is then taken also after the
     * microphone window elapsed or was consumed (CLL-01: the window only bounds listening, not
     * the driver's explicit word). A failed answer while the call still rings is retryable the
     * same way (CLL-10).
     */
    private fun takeRingingCall(answer: Boolean): Boolean {
        val taken = synchronized(lock) {
            if (!canTakeRingingCallLocked()) {
                return false
            }
            val window = if (answerWindowOpen) answerWindowToken else null
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            window to ringingGeneration
        }
        taken.first?.let(bridge::closeDirectWindow)
        val generation = taken.second
        val onResult: (Boolean) -> Unit = { ok -> onRingingControlResult(ok, generation) }
        if (answer) callControl.answer(onResult) else callControl.decline(onResult)
        return true
    }

    /**
     * Outcome of an answer/decline sent while ringing (plan CLL-10): on failure, while the same
     * call still rings, the driver hears a brief failure and a fresh answer window opens so the
     * call can be answered again. A switch-off or a link/microphone that can no longer control
     * the call leaves the retry path silent.
     */
    private fun onRingingControlResult(ok: Boolean, generation: Long) {
        if (ok) return
        if (!callsAllowed() || !settings.callsVoiceAnswer()) return
        val stillRinging = synchronized(lock) { ringing && ringingGeneration == generation && !isCallActiveNow() }
        if (!stillRinging || !callControl.canControl() || !bridge.canOpenMicrophone()) return
        val language = settings.voiceLanguage()
        val phrase = phrases.writeFailed(language) + " " + phrases.answerPrompt(language)
        val queued = speakRingingAnnouncement(generation, phrase) {
            onRingingAnnouncementDrained(generation, openWindow = true)
        }
        if (!queued) openAnswerWindowFor(generation)
    }

    private fun hangUpActiveCall(): Boolean {
        if (!callControl.isCallActive() || !callControl.canControl()) return false
        callControl.hangup()
        return true
    }

    private fun muteForDrive(): Boolean {
        beQuiet.muteForDrive()
        // Answers the driver now, also while the phone rings, so it is not a waiting phrase.
        stage.announceAppPhrase(phrases.beQuietAck(settings.voiceLanguage()), null) {}
        return true
    }

    private fun onMissedCall(missed: PhoneMissedCall) {
        if (!callsAllowed()) return
        if (!settings.callsMissedStrip() || !powered()) return
        val rawNumber = missedNumber(missed.number, missed.e164)
        val caller = callerOf(missed.name, missed.number?.trim()?.takeIf { it.isNotEmpty() } ?: missed.e164)
        // With no live conversation the contact gets a placeholder ref: the sink gives it a
        // ref of the conversation that receives it.
        val contact = registerMissedCaller(entities() ?: EntityStore(), missed, caller, rawNumber)
        // The event and its caller contact are delivered together (plan CLL-13).
        events.recordMissedCall(
            ConversationEvents.missedCall(caller?.modelName ?: UNKNOWN_CALLER, contact.ref),
            contact,
            ContentOrigin.PHONE,
        )
        val dialable = rawNumber?.takeIf { dialString(it) != null }
        val unknownCaller = context.appLocalizedContext().getString(R.string.assistant_calls_unknown_caller)
        val sender = caller?.spoken ?: unknownCaller
        val announceName = caller?.spoken ?: unknownCaller
        val strip = StripSpec.missedCall(
            settings = settings,
            sender = sender,
            // The live conversation may have expired, and the one that receives the event numbers
            // its contacts anew: a ref here could name somebody else.
            ref = null,
            time = formatClockTime(missed.tsMs),
            hasNumber = dialable != null,
            onCallBack = dialable?.let { number -> { callBackFromStrip(announceName, number) } },
        )
        // No strip into an active call (plan CLL-03, MSG-05): hold it back until the call ends.
        val defer = synchronized(lock) {
            if (isCallActiveNow()) {
                deferredMissedStrips += strip
                true
            } else {
                false
            }
        }
        if (!defer) notifier.show(strip)
    }

    /** Shows the missed-call strips held back during an active call once that call ended. */
    private fun showDeferredMissedStrips() {
        val pending = synchronized(lock) {
            if (deferredMissedStrips.isEmpty() || isCallActiveNow()) return
            deferredMissedStrips.toList().also { deferredMissedStrips.clear() }
        }
        pending.forEach { strip ->
            if (callsAllowed()) notifier.show(strip)
        }
    }

    private fun registerMissedCaller(
        store: EntityStore,
        missed: PhoneMissedCall,
        caller: Caller?,
        rawNumber: String?,
    ): Entity.Contact {
        val lookupKey = callContactLookupKey(
            missed.contactId,
            rawNumber,
            missed.name?.trim()?.takeIf { it.isNotEmpty() },
        ) ?: callHiddenLookupKey(missed.tsMs)
        val name = caller?.modelName ?: UNKNOWN_CALLER
        val numbers = rawNumber?.takeIf { dialString(it) != null }
            ?.let { listOf(Entity.ContactNumber(label = null, number = it)) }
            .orEmpty()
        val existing = store.contactByLookupKey(lookupKey)
        if (existing != null) return mergeCallerContact(existing, name, numbers, store, missed.tsMs)
        val contact = Entity.Contact(
            ref = store.allocate(EntityKind.CONTACT),
            level = EntityLevel.DETAIL,
            provenance = Provenance(TOOL_NAME, BACKEND_LINK, NO_TURN_ID),
            name = name,
            lookupKey = lookupKey,
            numbers = numbers,
        )
        store.put(contact)
        stampCallerNumbers(store, lookupKey, missed.tsMs)
        return contact
    }

    private fun callBackFromStrip(name: String, number: String) {
        scope.launch {
            val preflight = runCatching { dialer.preflight(number) }.getOrElse { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "missed-call preflight failed: ${error.javaClass.simpleName}")
                null
            }
            val mode = dialModeFor(preflight)
            if (mode == null) {
                reportDialFailure(name, number, preflight)
                return@launch
            }
            bridge.interruptForTap()
            stage.announceCall(
                CallAnnouncement(name = name, numberLabel = null),
                DialRequest(number = number, name = name, label = null, mode = mode),
            )
        }
    }

    /** Direct-call or dial-screen mode for a successful preflight; null when the call cannot be placed. */
    private fun dialModeFor(preflight: DialPreflight?): DialMode? = when (preflight) {
        DialPreflight.DirectCall -> DialMode.CALL
        DialPreflight.DialScreenOnly -> DialMode.DIAL_SCREEN
        else -> null
    }

    private fun reportDialFailure(name: String, number: String, preflight: DialPreflight?) {
        val outcome = when (preflight) {
            DialPreflight.PermissionDenied -> DialOutcome.PermissionDenied
            else -> DialOutcome.Failed
        }
        val request = DialRequest(number = number, name = name, label = null, mode = DialMode.CALL)
        stage.onDialOutcome(request, outcome)
    }

    /**
     * Resolves the caller of a ringing or missed call: a contact name (sanitized and masked),
     * else the number. The spoken text keeps the full cleaned number (MSG-10: the strip and
     * speech may use the raw number), while [Caller.modelName] masks it to
     * `number ending <last4>` for the model-facing event and contact.
     */
    private fun callerOf(name: String?, number: String?): Caller? {
        val contactName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ContextSanitizer.name(it) }?.takeIf { it.isNotEmpty() }
        if (contactName != null) return Caller(spoken = contactName, modelName = contactName, known = true)
        val rawNumber = number?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val spokenNumber = ContextSanitizer.clean(rawNumber, ContextSanitizer.MAX_NAME_CHARS)
            .takeIf { it.isNotEmpty() } ?: return null
        return Caller(spoken = spokenNumber, modelName = maskedNumber(rawNumber), known = false)
    }

    /** Contact name, else `number ending <last4>` or `unknown caller` for model-facing events. */
    private fun maskedNumber(number: String): String =
        ModelViews.last4(number).takeIf { it.isNotEmpty() }
            ?.let { "$NUMBER_ENDING_PREFIX$it" }
            ?: UNKNOWN_CALLER

    private data class Caller(val spoken: String, val modelName: String, val known: Boolean)

    companion object {
        private const val TAG = "CallAnnouncer"
        private const val TOOL_NAME = "call_history"
        private const val BACKEND_LINK = "link"
        private const val NO_TURN_ID = 0L
        private const val NUMBER_ENDING_PREFIX = "number ending "
    }
}

/** The stored number of a missed call, preferring the phone's display form; null when hidden. */
private fun missedNumber(number: String?, e164: String?): String? =
    number?.trim()?.takeIf { it.isNotEmpty() } ?: e164?.trim()?.takeIf { it.isNotEmpty() }
