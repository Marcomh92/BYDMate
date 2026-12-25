package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The phone's call state from the `calls.state` and `calls.missed` pushes (LP.9; plan section
 * 4.3.5).
 *
 * [state] starts at [IDLE] and follows every `calls.state` push. Caller details are phone
 * content kept in memory only: the state resets to [IDLE] and is pruned when older than two
 * hours per AV-16. Losing the link session resets it to [IDLE] at once (plan LNK-6, CLL-05), so
 * a reconnect without a push never brings a stale call state back. [state] is guarded by
 * [LinkContentGate] so its age is judged on elapsed real time before it is read (plan LNK-10).
 *
 * All state changes are serialized by one lock, and a push re-checks the calls permission under
 * that lock. [LinkContentGate.linkConnected] starts true before any session exists, so a leading
 * true alone is not a live session: a push accepted while it reports connected, or a reconnect
 * after a disconnect (`false` → `true`), marks one. Once a live session was observed, losing it
 * resets the state and holds the source awaiting reconnect, so pushes arriving after a session
 * loss are ignored until the link reports connected again; a push before any connection (app
 * startup, bench) is accepted.
 *
 * With calls switched off (D-1) only the knowledge that a call is active stays allowed, so the
 * assistant keeps quiet during a live call: a `calls.state` [PhoneCallState.OFFHOOK] push keeps
 * the stored state active with no caller fields, every other push stores [IDLE] without caller
 * fields or ringing, and clearing on the switch-off drops the caller details while keeping that
 * activity flag. A full clear (`resetLinkContent`, link loss, pruning) also clears the activity
 * flag.
 */
class LinkCallStateSource internal constructor(
    private val pushBus: LinkPushBus,
    private val contentGate: LinkContentGate,
    private val scope: CoroutineScope,
    private val phoneContent: PhoneContentAccess? = null,
    // Read directly from the client: the gate's linkConnected lags it, and the phone's first push
    // of a new session can arrive before the gate reports connected.
    private val sessionUp: () -> Boolean = { false },
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkContentHolder {

    private val _state = MutableStateFlow(IDLE)

    /** The phone's latest call state; [IDLE] before the first push and after an AV-16 clear. */
    val state: StateFlow<PhoneCallStateEvent> = contentGate.guarded(_state.asStateFlow())

    /** `calls.missed` pushes: an incoming call stopped ringing unanswered. */
    val missed: SharedFlow<PhoneMissedCall> = pushBus.callMissed

    private val lock = Any()

    @Volatile
    private var lastEventAtMs: Long = 0L

    /** Whether the phone reported an active (off-hook) call, kept without caller details (D-1). */
    @Volatile
    private var active: Boolean = false

    /** True once a disconnect was seen; makes a later `true` a real reconnect, not the placeholder. */
    private var sawDisconnected = false

    /** True once a live session was observed (after a disconnect, or by a push while connected). */
    private var everConnected = false

    /** True after losing a live session until the link reports connected again; pushes are ignored. */
    private var awaitingReconnect = false

    private val startLock = Any()
    private var started = false

    init {
        start()
    }

    /**
     * Registers with [LinkContentGate], starts collecting `calls.state` pushes, clears caller
     * details whenever calls are switched off (D-1), and resets the state the moment the link
     * session is lost (plan LNK-6); idempotent.
     *
     * Hilt providers are lazy: the app entry point calls this so call-state pushes work from
     * app start, without waiting for Settings to be opened.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this, PhoneContentKind.CALLS)
        scope.launch {
            pushBus.callState.collect { event -> onCallStatePush(event) }
        }
        scope.launch {
            contentGate.linkConnected.collect(::onLinkConnectedChanged)
        }
        phoneContent?.let { access ->
            scope.launch {
                access.permissions.collect { permissions ->
                    synchronized(lock) {
                        if (!permissions.allows(PhoneContentKind.CALLS)) clearLocked()
                    }
                }
            }
        }
    }

    private fun allowsCalls(): Boolean = phoneContent?.allows(PhoneContentKind.CALLS) ?: true

    /**
     * Handles the gate's link state: a leading true is the gate's placeholder and does not mark a
     * live session, so the initial false at app startup leaves pushes accepted. A disconnect
     * resets the state; after a real session loss pushes wait for the next connected report.
     */
    private fun onLinkConnectedChanged(connected: Boolean) {
        synchronized(lock) {
            if (connected) {
                if (sawDisconnected) everConnected = true
                awaitingReconnect = false
            } else {
                awaitingReconnect = everConnected
                sawDisconnected = true
                resetLocked()
            }
        }
    }

    private fun onCallStatePush(event: PhoneCallStateEvent) {
        synchronized(lock) {
            val connectedNow = contentGate.linkConnected.value
            if (awaitingReconnect && !connectedNow && !sessionUp()) return
            if (connectedNow) everConnected = true
            awaitingReconnect = false
            when (event.state) {
                PhoneCallState.OFFHOOK -> active = true
                PhoneCallState.IDLE -> active = false
                PhoneCallState.RINGING, PhoneCallState.OTHER -> Unit
            }
            lastEventAtMs = wallClock()
            _state.value = if (allowsCalls()) event else knownActivity(event)
        }
    }

    /** While calls are off only whether a call is active is kept: no name, number or ringing (D-1). */
    private fun knownActivity(event: PhoneCallStateEvent): PhoneCallStateEvent =
        PhoneCallStateEvent(
            state = if (active) PhoneCallState.OFFHOOK else PhoneCallState.IDLE,
            tsMs = event.tsMs,
        )

    /**
     * Clears on the calls switch-off (D-1): caller details and ringing are dropped while the
     * activity flag is kept, so a live call stays known without content. Serialized with pushes
     * and the permission collector under [lock], so a push that raced the eviction cannot leave
     * caller details behind.
     */
    override fun clearLinkContent() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        _state.value = PhoneCallStateEvent(
            state = if (active) PhoneCallState.OFFHOOK else PhoneCallState.IDLE,
            tsMs = 0L,
        )
    }

    /** Ignition off, 10 minutes down, unpairing or pruning resets the activity flag too. */
    override fun resetLinkContent() {
        synchronized(lock) { resetLocked() }
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        synchronized(lock) {
            if (_state.value.state == PhoneCallState.IDLE) return
            if (nowWallMs - lastEventAtMs > maxAgeMs) resetLocked()
        }
    }

    private fun resetLocked() {
        active = false
        lastEventAtMs = 0L
        _state.value = IDLE
    }

    companion object {
        /** The idle state used before the first push. */
        val IDLE = PhoneCallStateEvent(PhoneCallState.IDLE, 0L)
    }
}
