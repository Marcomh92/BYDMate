package com.bydmate.app.phonelink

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
 * hours per AV-16.
 */
class LinkCallStateSource internal constructor(
    private val pushBus: LinkPushBus,
    private val contentGate: LinkContentGate,
    private val scope: CoroutineScope,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkContentHolder {

    private val _state = MutableStateFlow(IDLE)

    /** The phone's latest call state; [IDLE] before the first push and after an AV-16 clear. */
    val state: StateFlow<PhoneCallStateEvent> = _state.asStateFlow()

    /** `calls.missed` pushes: an incoming call stopped ringing unanswered. */
    val missed: SharedFlow<PhoneMissedCall> = pushBus.callMissed

    @Volatile
    private var lastEventAtMs: Long = 0L

    private val startLock = Any()
    private var started = false

    init {
        start()
    }

    /**
     * Registers with [LinkContentGate] and starts collecting `calls.state` pushes; idempotent.
     *
     * Hilt providers are lazy: the app entry point calls this so call-state pushes work from
     * app start, without waiting for Settings to be opened.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this)
        scope.launch {
            pushBus.callState.collect { event ->
                lastEventAtMs = wallClock()
                _state.value = event
            }
        }
    }

    override fun clearLinkContent() {
        lastEventAtMs = 0L
        _state.value = IDLE
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        if (_state.value.state == PhoneCallState.IDLE) return
        if (nowWallMs - lastEventAtMs > maxAgeMs) clearLinkContent()
    }

    companion object {
        /** The idle state used before the first push. */
        val IDLE = PhoneCallStateEvent(PhoneCallState.IDLE, 0L)
    }
}
