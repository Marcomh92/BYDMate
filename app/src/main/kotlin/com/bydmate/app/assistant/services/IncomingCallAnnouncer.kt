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
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.formatClockTime
import com.bydmate.app.assistant.stage.ListeningMode
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AnswerIntent
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.PhoneMissedCall
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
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
 * - the first push of a call stops assistant speech and cancels a running turn like a barge-in
 *   ([AssistantVoiceBridge.interruptForCall]);
 * - with a caller (contact name or number) and `calls_announce_incoming` on, the Stage speaks
 *   `PhraseCatalog.incomingCallAnnouncement` (`<caller> is calling.`); a number without a
 *   contact name is an unknown caller and additionally needs `calls_announce_unknown`, and a
 *   hidden caller is not announced;
 * - with `calls_voice_answer` on and the link ready for `call_control`
 *   ([CallControlService.canControl]), `PhraseCatalog.answerPrompt` (`Answer?`) is appended and
 *   a QUESTION listening window of [AssistantBudgets.RING_ANSWER_LISTEN_MS] is opened through
 *   [AssistantVoiceBridge.openDirectWindow]. The window ends when a ringing state leaves
 *   ringing, when the voice answer is consumed, or when its timer elapses. The bridge revokes
 *   it — telling this announcer to cancel the timer and stop accepting answers — as soon as a
 *   listening output applied by the Stage, a turn start or interruption or the session end
 *   takes the microphone window over, and the session is closed only for a window that is
 *   still current ([AssistantVoiceBridge.closeDirectWindow]). `Stage.announceAppPhrase` only
 *   plans a [AssistantBudgets.QUESTION_LISTEN_MS] window, so the 20 s window is applied as a
 *   direct `ListeningOutput.Listen` (the microphone opens with the announcement, as with a
 *   barge-in answer).
 * - [handle] consumes [AnswerIntent.ANSWER]/[YES] as `call_control.answer` and
 *   [AnswerIntent.DECLINE]/[NO] as `call_control.decline` only while that window is open and
 *   the link is ready; otherwise the utterance becomes a normal turn. [AnswerIntent.HANG_UP]
 *   sends `call_control.hangup` during an active call; [AnswerIntent.BE_QUIET] mutes P2 through
 *   [BeQuietSink] and speaks `PhraseCatalog.beQuietAck`.
 *
 * **Missed calls.** On `calls.missed` with the car on and `calls_missed_strip` on, the strip
 * ([Notifier.show]) gets a [StripSpec.missedCall] with the caller, the call time and Call back
 * only when the stored number is dialable (a hidden caller has none). When a live conversation
 * exists, the caller is registered as a `c<n>` contact in its entity store and the
 * `missed call from <name> (c<n>)` event is recorded; before the first turn there is no store
 * to register in, so the strip and Call back still work but the model event is skipped. Call
 * back mirrors the card's Call button: `DialerPort.preflight`, then the app announces and dials
 * through [Stage.announceCall] (AV-04 (c)). A hidden caller is labelled with
 * `R.string.assistant_calls_unknown_caller`.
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

    init {
        start()
    }

    /** Starts the collectors and installs [this] as the bridge's answer handler; idempotent. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        bridge.setCallAnswerHandler(this)
        scope.launch { phoneCallState.collect(::onPhoneCallState) }
        scope.launch { missedCalls.collect(::onMissedCall) }
    }

    /** Local handling of a matched [AnswerIntent] (Section 4.7.3, Section 4.8.4). */
    override fun handle(intent: AnswerIntent): Boolean = when (intent) {
        AnswerIntent.BE_QUIET -> muteForDrive()
        AnswerIntent.ANSWER, AnswerIntent.YES -> takeRingingCall(answer = true)
        AnswerIntent.DECLINE, AnswerIntent.NO -> takeRingingCall(answer = false)
        AnswerIntent.HANG_UP -> hangUpActiveCall()
    }

    private fun onPhoneCallState(event: PhoneCallStateEvent) {
        if (event.state != PhoneCallState.RINGING) {
            endRinging()
            return
        }
        val caller = callerOf(event.name, event.number?.trim()?.takeIf { it.isNotEmpty() } ?: event.e164)
        val previousWindow = synchronized(lock) {
            if (ringing && ringingCaller == caller) return
            val previous = if (answerWindowOpen) answerWindowToken else null
            ringing = true
            ringingCaller = caller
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
            val token = if (answerWindowOpen) answerWindowToken else null
            ringing = false
            ringingCaller = null
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            token
        }
        if (windowToken != null) bridge.closeDirectWindow(windowToken)
    }

    private fun announceRinging(caller: Caller?) {
        if (caller == null) return
        if (!caller.known && !settings.callsAnnounceUnknown()) return
        if (!settings.callsAnnounceIncoming()) return
        val language = settings.voiceLanguage()
        val offerAnswer = settings.callsVoiceAnswer() && callControl.canControl()
        val phrase = if (offerAnswer) {
            phrases.incomingCallAnnouncement(language, caller.spoken) + " " + phrases.answerPrompt(language)
        } else {
            phrases.incomingCallAnnouncement(language, caller.spoken)
        }
        stage.announceAppPhrase(phrase)
        if (offerAnswer) openAnswerWindow()
    }

    private fun openAnswerWindow() {
        val token = Any()
        synchronized(lock) {
            if (!ringing) return
            answerWindowOpen = true
            answerWindowToken = token
            cancelAnswerTimerLocked()
            answerTimeoutJob = scope.launch {
                delay(AssistantBudgets.RING_ANSWER_LISTEN_MS)
                onAnswerWindowTimeout(token)
            }
        }
        bridge.openDirectWindow(
            owner = token,
            output = ListeningOutput.Listen(
                mode = ListeningMode.QUESTION,
                windowMs = AssistantBudgets.RING_ANSWER_LISTEN_MS,
                canOpenSession = true,
            ),
            onRevoked = { onAnswerWindowRevoked(token) },
        )
        // A voice answer handled between the lock above and the registration above cleared this
        // token without finding a direct window to close; close the window just registered so an
        // already-answered call does not leave the microphone open for the 20 s window.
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

    private fun takeRingingCall(answer: Boolean): Boolean {
        val token = synchronized(lock) {
            if (!ringing || !answerWindowOpen || !callControl.canControl()) return false
            val window = answerWindowToken ?: return false
            ringing = false
            ringingCaller = null
            answerWindowOpen = false
            answerWindowToken = null
            cancelAnswerTimerLocked()
            window
        }
        bridge.closeDirectWindow(token)
        if (answer) callControl.answer() else callControl.decline()
        return true
    }

    private fun hangUpActiveCall(): Boolean {
        if (!callControl.isCallActive() || !callControl.canControl()) return false
        callControl.hangup()
        return true
    }

    private fun muteForDrive(): Boolean {
        beQuiet.muteForDrive()
        stage.announceAppPhrase(phrases.beQuietAck(settings.voiceLanguage()))
        return true
    }

    private fun onMissedCall(missed: PhoneMissedCall) {
        if (!settings.callsMissedStrip() || !powered()) return
        val rawNumber = missedNumber(missed.number, missed.e164)
        val caller = callerOf(missed.name, missed.number?.trim()?.takeIf { it.isNotEmpty() } ?: missed.e164)
        val store = entities()
        val ref = store?.let { registerMissedCaller(it, missed, caller, rawNumber) }
        if (ref != null) {
            events.record(ConversationEvents.missedCall(caller?.modelName ?: UNKNOWN_CALLER, ref))
        }
        val dialable = rawNumber?.takeIf { dialString(it) != null }
        val sender = caller?.spoken ?: context.getString(R.string.assistant_calls_unknown_caller)
        val announceName = caller?.spoken ?: UNKNOWN_CALLER
        notifier.show(
            StripSpec.missedCall(
                settings = settings,
                sender = sender,
                ref = ref?.value,
                time = formatClockTime(missed.tsMs),
                hasNumber = dialable != null,
                onCallBack = dialable?.let { number -> { callBackFromStrip(announceName, number) } },
            ),
        )
    }

    private fun registerMissedCaller(
        store: EntityStore,
        missed: PhoneMissedCall,
        caller: Caller?,
        rawNumber: String?,
    ): EntityRef {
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
        if (existing != null) return mergeCallerContact(existing, name, numbers, store).ref
        val contact = Entity.Contact(
            ref = store.allocate(EntityKind.CONTACT),
            level = EntityLevel.DETAIL,
            provenance = Provenance(TOOL_NAME, BACKEND_LINK, NO_TURN_ID),
            name = name,
            lookupKey = lookupKey,
            numbers = numbers,
        )
        store.put(contact)
        return contact.ref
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

    private fun callerOf(name: String?, number: String?): Caller? {
        val contactName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ContextSanitizer.name(it) }?.takeIf { it.isNotEmpty() }
        if (contactName != null) return Caller(spoken = contactName, modelName = contactName, known = true)
        val numberText = number?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { ContextSanitizer.name(it) }?.takeIf { it.isNotEmpty() }
            ?: return null
        return Caller(spoken = numberText, modelName = maskedNumber(numberText), known = false)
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
