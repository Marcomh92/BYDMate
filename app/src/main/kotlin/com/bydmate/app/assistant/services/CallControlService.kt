package com.bydmate.app.assistant.services

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.bydmate.app.assistant.core.ActiveCall
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.ports.AssistantContract
import com.bydmate.app.assistant.signals.AndroidCallStatePort
import com.bydmate.app.assistant.signals.CallState
import com.bydmate.app.assistant.signals.CallStatePort
import com.bydmate.app.assistant.stage.StripCallSignals
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneCallStateEvent
import com.bydmate.app.phonelink.isConnected
import com.bydmate.app.voice.CommunicationSpeechMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Named

/** Fallback caller label for call events when the phone gave no contact name or number. */
internal const val UNKNOWN_CALLER = "unknown caller"

/** Harness event sink for call events (Appendix B); `AssistantEngine.recordSurfaceEvent` in production. */
fun interface CallEventSink {
    fun record(text: String)

    /**
     * Records a call event [text] with its content [origin] (D-9): an event naming only the
     * caller and the call state is [ContentOrigin.PHONE]. Sinks without content marks fall back
     * to [record].
     */
    fun record(text: String, origin: ContentOrigin) {
        record(text)
    }

    /**
     * Records a missed-call event together with its caller [contact] (plan CLL-13): the production
     * sink registers the contact in the conversation that receives the event, so the event and its
     * contact ref never land in different conversations. Defaults to a plain [record].
     */
    fun recordMissedCall(text: String, contact: Entity.Contact) {
        record(text)
    }

    /** Origin-aware missed-call event (D-9); delegates to the two-argument form by default. */
    fun recordMissedCall(text: String, contact: Entity.Contact, origin: ContentOrigin) {
        recordMissedCall(text, contact)
    }

    /** Drops missed calls queued but not yet part of a conversation (D-1 withdrawal). */
    fun dropPending() {}
}

/** The `call_control.*` operations (LP.9); `LinkCallsSource` adapts to this in production. */
interface LinkCallControlGateway {
    /** `call_control.answer`: pick up the ringing call. */
    suspend fun answer(): LinkResult<Unit>

    /** `call_control.decline`: reject the ringing call. */
    suspend fun decline(): LinkResult<Unit>

    /** `call_control.hangup`: end the active call. */
    suspend fun hangup(): LinkResult<Unit>
}

/**
 * Call state and call control for the harness (Section 4.7.4, AV-19).
 *
 * **State.** While the link is connected with the `calls` capability ready, the phone's
 * `calls.state` pushes drive [CallStatePort] through [AndroidCallStatePort.onLinkState]
 * (`ringing` → ringing, `offhook` → active, `idle` → neither) and take precedence over the
 * fallbacks; otherwise [AndroidCallStatePort.clearLinkState] leaves the state to the port's
 * `TelecomManager.isInCall` and AudioManager-mode readings. The AudioManager-mode
 * ringing/in-call source is fed through [AndroidCallStatePort.onCallAudioMode] when
 * [audioModeRingingEnabled] is set; Hilt turns it on (plan CLL-06) and gate G5 decides which of
 * the two fallbacks the car really supports (Section 4.7.4). A `ringing` push wins over those
 * fallbacks ([applyRingingPush]). One that arrives during a call the link reports as active (call
 * waiting) is ignored: that call stays active and is not recorded as ended (plan CLL-03).
 *
 * **Effects.** Every call-state change publishes [StripCallSignals.publishCallActive] (the strip
 * and Stage call hold), and active-call transitions record the Appendix B events
 * `call with <name> started` and `call with <name> ended after <m:ss>`; the slot between them is
 * the `<context call>` source ([ActiveCallSource]; blank name renders `active call <m:ss>`).
 * The port keeps `CallActivityProbe` current, which suspends the conversation idle timer during
 * a call through [com.bydmate.app.assistant.core.ScreenState].
 *
 * **Control.** [answer], [decline] and [hangup] send `call_control.answer|decline|hangup` only
 * while `link_use_calls` is on, the link is connected and the persisted `call_control`
 * capability is ready (Section 4.7.3). On success the answering events of Appendix B are
 * recorded; a rejection is logged without content. [answer] and [decline] report the outcome to
 * an optional callback so the announcer can tell the driver and allow another try (plan CLL-10).
 *
 * The service starts its collectors when constructed; it is a Hilt singleton, so the app entry
 * point must touch it at launch (see P12-U2 report) for push-driven state before the first
 * voice session.
 */
@Suppress("LongParameterList", "TooManyFunctions") // ports, scope, clock and feature gate; one small collector per signal
class CallControlService(
    private val callState: CallStatePort,
    private val linkStates: StateFlow<LinkState>,
    private val phoneCallState: StateFlow<PhoneCallStateEvent>,
    private val capabilities: StateFlow<LinkCapabilities>,
    private val control: LinkCallControlGateway,
    private val events: CallEventSink,
    private val settings: AssistantSettings,
    @Named(CALLS_SCOPE_NAME) private val scope: CoroutineScope,
    @ApplicationContext private val appContext: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Enables the AudioManager-mode ringing/in-call source. Hilt passes `true` (plan CLL-06); it
     * defaults to off only for direct test construction. Gate G5 decides whether the car's mode
     * reflects Bluetooth calls (Section 4.7.4).
     */
    private val audioModeRingingEnabled: Boolean = false,
    /**
     * Off-switch policy (D-1, CLL-14): when calls are off, caller details, call events and
     * control are gated while knowing that a call is active stays allowed (blank name).
     * Null treats calls as allowed for direct test calls; Hilt injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
) : ActiveCallSource {

    /** True while the driver allows phone calls (D-1); direct test calls fall back to the stored switch. */
    fun allowsCalls(): Boolean = phoneContent?.allows(PhoneContentKind.CALLS) ?: settings.linkUseCalls()

    private val started = AtomicBoolean(false)
    private val androidPort: AndroidCallStatePort? get() = callState as? AndroidCallStatePort

    /** Sanitized display caller of the latest ringing/off-hook push (name, else number). */
    @Volatile
    private var callerName: String? = null

    @Volatile
    private var activeCall: ActiveCall? = null

    @Volatile
    private var lastState: CallState = CallState()

    init {
        start()
    }

    /** Starts the link, call-state and active-call collectors; idempotent. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch { collectLinkState() }
        scope.launch { collectPhoneCallState() }
        scope.launch { callState.state.collect(::onCallState) }
        if (audioModeRingingEnabled) scope.launch { pollAudioMode() }
    }

    /** Drops remembered caller details when calls are off (D-1); the active flag stays known. */
    private fun dropCallerDetails() {
        callerName = null
        activeCall = activeCall?.let { call -> if (call.name.isEmpty()) call else call.copy(name = "") }
    }

    /**
     * The active call for `<context call>`, or null while no call is active. [nowMs] is unused:
     * the elapsed time is rendered from [ActiveCall.startedAtMs] by the caller. With calls off
     * the call is still reported active (so the assistant keeps quiet) but without a name.
     */
    override fun active(nowMs: Long): ActiveCall? {
        val call = activeCall ?: return null
        // Knowing that a call is active stays allowed with calls off, without caller details.
        return if (allowsCalls()) call else ActiveCall(name = "", startedAtMs = call.startedAtMs)
    }

    /** True when voice control is possible: calls enabled, link connected, `call_control` ready. */
    fun canControl(): Boolean =
        allowsCalls() &&
            linkStates.value.isConnected &&
            capabilities.value.isReady(LinkCallsSource.CONTROL_CAPABILITY)

    /** True while the phone reports or the fallback detects an active (off-hook) call. */
    fun isCallActive(): Boolean = callState.current().active

    /**
     * Puts a `ringing` push on the call state, so that it wins over telecom and audio mode before
     * anyone asks [isCallActive] about it. Every consumer of ringing pushes calls this first,
     * because their collectors run in no fixed order. No-op while the link does not drive the
     * call state.
     */
    fun applyRingingPush() {
        if (linkDrivesNow()) androidPort?.onLinkRinging()
    }

    /**
     * Sends `call_control.answer` for the ringing call. No-op without the control capability;
     * [onResult] receives `true` only when the phone accepted the answer, `false` when the
     * control was not possible, failed or was rejected (invoked on the calls scope).
     */
    fun answer(onResult: (Boolean) -> Unit = {}) = submit(OP_ANSWER, onResult) { control.answer() }

    /**
     * Sends `call_control.decline` for the ringing call; [onResult] reports the outcome like
     * [answer].
     */
    fun decline(onResult: (Boolean) -> Unit = {}) = submit(OP_DECLINE, onResult) { control.decline() }

    /** Sends `call_control.hangup` for the active call; no-op without the control capability. */
    fun hangup() = submit(OP_HANGUP) { control.hangup() }

    private suspend fun collectLinkState() {
        combine(linkStates, capabilities) { state, caps ->
            state.isConnected && caps.isReady(AssistantContract.CAP_CALLS)
        }.distinctUntilChanged().collect { driven ->
            val port = androidPort ?: return@collect
            if (driven) applyPhoneCallState(port, phoneCallState.value) else port.clearLinkState()
        }
    }

    private suspend fun collectPhoneCallState() {
        phoneCallState.collect { event ->
            // A second call ringing while a call is active stays invisible: the active call keeps
            // its caller and is not recorded as ended (plan CLL-03).
            if (event.state == PhoneCallState.RINGING) {
                applyRingingPush()
                if (isCallActive()) return@collect
            }
            rememberCaller(event)
            if (linkDrivesNow()) androidPort?.let { applyPhoneCallState(it, event) }
        }
    }

    /** True when the link currently carries the persisted `calls` capability; read synchronously. */
    private fun linkDrivesNow(): Boolean =
        linkStates.value.isConnected && capabilities.value.isReady(AssistantContract.CAP_CALLS)

    /**
     * Remembers the caller for the active-call events and `<context call>`. A ringing push
     * replaces it (the phone omits caller fields it cannot see, LP.9); an off-hook push only
     * updates it when it carries caller fields, so a following push without them keeps the
     * ringing caller; idle and other states clear it. With calls off it drops remembered caller
     * details instead, including on the blank state emitted when calls switch off (D-1).
     */
    private fun rememberCaller(event: PhoneCallStateEvent) {
        if (!allowsCalls()) {
            dropCallerDetails()
            return
        }
        when (event.state) {
            PhoneCallState.RINGING -> callerName = callerOf(event)
            PhoneCallState.OFFHOOK -> callerOf(event)?.let { callerName = it }
            PhoneCallState.IDLE, PhoneCallState.OTHER -> callerName = null
        }
    }

    private fun callerOf(event: PhoneCallStateEvent): String? {
        event.name?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
            ContextSanitizer.name(name).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val number = event.number?.trim()?.takeIf { it.isNotEmpty() }
            ?: event.e164?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val last4 = ModelViews.last4(number).takeIf { it.isNotEmpty() } ?: return null
        return "$NUMBER_ENDING_PREFIX$last4"
    }

    private fun applyPhoneCallState(port: AndroidCallStatePort, event: PhoneCallStateEvent) {
        when (event.state) {
            PhoneCallState.RINGING -> port.onLinkRinging()
            PhoneCallState.OFFHOOK -> port.onLinkState(active = true, ringing = false)
            PhoneCallState.IDLE -> port.onLinkState(active = false, ringing = false)
            PhoneCallState.OTHER -> port.clearLinkState()
        }
    }

    private fun onCallState(state: CallState) {
        StripCallSignals.publishCallActive(state.busy)
        val previous = lastState
        lastState = state
        if (state.active && !previous.active) onActiveStarted()
        if (!state.active && previous.active) onActiveEnded()
    }

    private fun onActiveStarted() {
        val allowed = allowsCalls()
        val name = if (allowed) callerName.orEmpty() else ""
        activeCall = ActiveCall(name = name, startedAtMs = clock())
        if (allowed) events.record(ConversationEvents.callStarted(name.ifBlank { UNKNOWN_CALLER }), ContentOrigin.PHONE)
    }

    private fun onActiveEnded() {
        val finished = activeCall
        activeCall = null
        val durationSeconds = if (finished != null) {
            ((clock() - finished.startedAtMs) / 1_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        if (!allowsCalls()) return
        val name = finished?.name?.takeIf { it.isNotBlank() } ?: UNKNOWN_CALLER
        events.record(ConversationEvents.callEnded(name, durationSeconds), ContentOrigin.PHONE)
    }

    private fun submit(op: String, onResult: (Boolean) -> Unit = {}, call: suspend () -> LinkResult<Unit>) {
        if (!canControl()) {
            onResult(false)
            return
        }
        val caller = callerName
        scope.launch {
            val result = runCatching { call() }.getOrElse { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "call_control.$op failed: ${error.javaClass.simpleName}")
                onResult(false)
                return@launch
            }
            when (result) {
                is LinkResult.Ok -> {
                    onControlSuccess(op, caller)
                    onResult(true)
                }
                is LinkResult.Err -> {
                    Log.w(TAG, "call_control.$op rejected: ${result.failure.status.wire}")
                    onResult(false)
                }
            }
        }
    }

    /** Records the answered/declined event with the caller captured when the control was sent. */
    private fun onControlSuccess(op: String, caller: String?) {
        if (!allowsCalls()) return
        val name = caller ?: UNKNOWN_CALLER
        when (op) {
            OP_ANSWER -> events.record(ConversationEvents.incomingCallAnswered(name), ContentOrigin.PHONE)
            OP_DECLINE -> events.record(ConversationEvents.incomingCallDeclinedByVoice(name), ContentOrigin.PHONE)
        }
    }

    private suspend fun pollAudioMode() {
        val port = androidPort ?: return
        val audioManager = appContext.getSystemService(AudioManager::class.java) ?: return
        while (currentCoroutineContext().isActive) {
            // Assistant speech in communication mode is not a call.
            port.onCallAudioMode(audioManager.mode.takeUnless { CommunicationSpeechMode.isOwnMode(it) })
            delay(AUDIO_MODE_POLL_MS)
        }
    }

    companion object {
        /** Name of the Hilt-provided scope the call services run on. */
        const val CALLS_SCOPE_NAME = "assistantV3CallsScope"

        private const val TAG = "CallControl"
        private const val OP_ANSWER = "answer"
        private const val OP_DECLINE = "decline"
        private const val OP_HANGUP = "hangup"
        private const val NUMBER_ENDING_PREFIX = "number ending "
        private const val AUDIO_MODE_POLL_MS = 500L
    }
}
