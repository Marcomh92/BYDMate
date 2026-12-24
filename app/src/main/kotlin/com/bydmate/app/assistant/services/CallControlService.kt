package com.bydmate.app.assistant.services

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.bydmate.app.assistant.core.ActiveCall
import com.bydmate.app.assistant.core.ActiveCallSource
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ConversationEvents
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

/** Harness event sink for call events (Appendix B); `AssistantEngine.recordEvent` in production. */
fun interface CallEventSink {
    fun record(text: String)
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
 * fallbacks; otherwise [AndroidCallStatePort.clearLinkState] leaves an active call to
 * `TelecomManager.isInCall` inside the port. The AudioManager-mode ringing source is wired
 * through [AndroidCallStatePort.onCallAudioMode] only when [audioModeRingingEnabled] is set:
 * it stays off by default until the P8-S2 spike confirms that the mode reflects Bluetooth calls
 * (Section 4.7.4), so ringing comes from the link push unless that gate turns it on.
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
 * recorded; a rejection is logged without content.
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
     * Enables the AudioManager-mode ringing/in-call source. Off by default: the mode is wired
     * only where P8-S2 confirms that it reflects Bluetooth calls (Section 4.7.4, G5).
     */
    private val audioModeRingingEnabled: Boolean = false,
) : ActiveCallSource {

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

    /**
     * The active call for `<context call>`, or null while no call is active. [nowMs] is unused:
     * the elapsed time is rendered from [ActiveCall.startedAtMs] by the caller.
     */
    override fun active(nowMs: Long): ActiveCall? = activeCall

    /** True when voice control is possible: calls enabled, link connected, `call_control` ready. */
    fun canControl(): Boolean =
        settings.linkUseCalls() &&
            linkStates.value.isConnected &&
            capabilities.value.isReady(LinkCallsSource.CONTROL_CAPABILITY)

    /** True while the phone reports or the fallback detects an active (off-hook) call. */
    fun isCallActive(): Boolean = callState.current().active

    /** Sends `call_control.answer` for the ringing call; no-op without the control capability. */
    fun answer() = submit(OP_ANSWER) { control.answer() }

    /** Sends `call_control.decline` for the ringing call; no-op without the control capability. */
    fun decline() = submit(OP_DECLINE) { control.decline() }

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
     * ringing caller; idle and other states clear it.
     */
    private fun rememberCaller(event: PhoneCallStateEvent) {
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
            PhoneCallState.RINGING -> port.onLinkState(active = false, ringing = true)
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
        val name = callerName.orEmpty()
        activeCall = ActiveCall(name = name, startedAtMs = clock())
        events.record(ConversationEvents.callStarted(name.ifBlank { UNKNOWN_CALLER }))
    }

    private fun onActiveEnded() {
        val finished = activeCall
        activeCall = null
        val durationSeconds = if (finished != null) {
            ((clock() - finished.startedAtMs) / 1_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val name = finished?.name?.takeIf { it.isNotBlank() } ?: UNKNOWN_CALLER
        events.record(ConversationEvents.callEnded(name, durationSeconds))
    }

    private fun submit(op: String, call: suspend () -> LinkResult<Unit>) {
        if (!canControl()) return
        val caller = callerName
        scope.launch {
            val result = runCatching { call() }.getOrElse { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "call_control.$op failed: ${error.javaClass.simpleName}")
                return@launch
            }
            when (result) {
                is LinkResult.Ok -> onControlSuccess(op, caller)
                is LinkResult.Err -> Log.w(TAG, "call_control.$op rejected: ${result.failure.status.wire}")
            }
        }
    }

    /** Records the answered/declined event with the caller captured when the control was sent. */
    private fun onControlSuccess(op: String, caller: String?) {
        val name = caller ?: UNKNOWN_CALLER
        when (op) {
            OP_ANSWER -> events.record(ConversationEvents.incomingCallAnswered(name))
            OP_DECLINE -> events.record(ConversationEvents.incomingCallDeclinedByVoice(name))
        }
    }

    private suspend fun pollAudioMode() {
        val port = androidPort ?: return
        val audioManager = appContext.getSystemService(AudioManager::class.java) ?: return
        while (currentCoroutineContext().isActive) {
            port.onCallAudioMode(audioManager.mode)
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
