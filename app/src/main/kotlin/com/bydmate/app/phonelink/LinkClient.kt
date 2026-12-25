package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CarSession
import com.bydmate.app.phonelink.protocol.ClosingReason
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractFieldException
import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.LinkFrameException
import com.bydmate.app.phonelink.protocol.LinkPush
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.PushCodec
import com.bydmate.app.phonelink.protocol.PushOp
import com.bydmate.app.phonelink.protocol.SessionCloseReason
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionEvent
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionKeys
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.StrictJson
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/** How a link session ended; the connection manager decides what to do next from it. */
sealed interface LinkSessionEnd {
    /** `session.hello` was answered with an error, or its deadline passed (LP.9 / LP.11 retry). */
    data object HelloFailed : LinkSessionEnd

    /** The phone sent `session.closing` with [reason] (LP.9). */
    data class Closing(val reason: ClosingReason) : LinkSessionEnd

    /** Liveness: nothing arrived within 10 s after a `session.ping` (LP.11). */
    data object LivenessTimeout : LinkSessionEnd

    /** The connection dropped before the session closed for another reason. */
    data object TransportClosed : LinkSessionEnd

    /** The phone broke a framing, crypto or envelope rule (LP.3, LP.6). */
    data object ProtocolViolation : LinkSessionEnd

    /** The car closed the session itself. */
    data object ClosedLocally : LinkSessionEnd

    /** The phone app is too old: a required capability or minor version is missing (section 4.3.4). */
    data object PhoneTooOld : LinkSessionEnd
}

/** Reply to one request on the active session. */
internal sealed interface SessionReply {
    data class Response(val body: JsonValue.Obj) : SessionReply
    data class Error(val error: ContractError) : SessionReply
    data object TimedOut : SessionReply
    data object NoSession : SessionReply
    data object Closed : SessionReply
}

/**
 * Runs one authenticated session over [CarSession] (LP.6, LP.9, LP.11) and exposes the link's
 * observable state: [state], the persisted [capabilities], the clock ([clockSync]), pushes
 * (through [pushBus]) and [trace].
 *
 * All protocol state-machine calls happen on one actor coroutine per session. Incoming frames
 * arrive from a reader coroutine on [ioDispatcher]; timers tick every [TICK_MS]. Pushes route
 * to the push bus; `session.changed` triggers a `session.status` refresh that updates the
 * persisted capabilities; `session.closing` ends the session with [LinkSessionEnd.Closing].
 * A late response to a request the car gave up on is discarded by the protocol client without an
 * event; the freed slot is picked up by the flush at the end of every frame or timer-tick cycle,
 * so queued requests go out without closing the session (LP.9). An outbound write that makes no
 * progress within [writeTimeoutMs] closes the connection from a watchdog coroutine, so a stalled
 * Bluetooth write cannot freeze the ping timeout.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LongMethod", "CyclomaticComplexMethod", "SwallowedException") // protocol failures map to fixed trace codes (LP.12)
class LinkClient internal constructor(
    private val capabilitiesStore: LinkCapabilitiesStore,
    internal val clockSync: LinkClockSync,
    val trace: LinkTrace,
    private val pushBus: LinkPushBus,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val monotonic: LinkClock,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) {
    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)

    /** Current link state; written by the connection manager and by this client on hello/status. */
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(capabilitiesStore.load())

    /** The phone's last reported capabilities (also persisted in the `voice` preferences). */
    val capabilities: StateFlow<LinkCapabilities> = _capabilities.asStateFlow()

    /** Clock offset and phone time zone from the last hello/status/ping. */
    val clock: StateFlow<LinkClockState> get() = clockSync.state

    private val _connectedStatus = MutableSharedFlow<SessionStatus>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits the `session.hello` status of every accepted hello; drives [LinkFirstExchange]. */
    internal val connectedStatus: SharedFlow<SessionStatus> = _connectedStatus.asSharedFlow()

    @Volatile
    private var activeRun: SessionRun? = null

    @Volatile
    private var liveStatus: SessionStatus? = null

    /** True when the link clock differs from the phone's by more than five minutes; writes are refused. */
    fun isClockMismatch(): Boolean = clockSync.isClockMismatch()

    /** The phone's time zone from the last sync, or null before the first sync. */
    fun phoneTz(): String? = clockSync.phoneTz()

    /** The phone's current clock time in epoch milliseconds, estimated from the last offset. */
    fun phoneNowMs(): Long = clockSync.phoneNowMs()

    internal fun setState(state: LinkState) {
        _state.value = state
    }

    /** Drops the in-memory capability snapshot (on unpairing); the persisted copy is cleared separately. */
    internal fun clearCapabilities() {
        _capabilities.value = LinkCapabilities.empty()
    }

    /** The live `session.hello` / `session.status` status of the current session, or null when no session is established. */
    internal fun currentStatus(): SessionStatus? = liveStatus

    /**
     * Runs the session on [connection] with [keys] until it ends and returns how it ended.
     *
     * Suspends for the whole session; the caller closes the transport afterwards if needed.
     */
    internal suspend fun openAndRun(
        connection: LinkTransportConnection,
        keys: SessionKeys,
        helloRequest: SessionHelloRequest,
        phoneName: String?,
    ): LinkSessionEnd {
        val session = CarSession(keys, helloRequest)
        val run = SessionRun(connection, session, phoneName)
        activeRun = run
        val actor = scope.launch { runActor(run) }
        val reader = scope.launch(ioDispatcher) { readLoop(run) }
        val ticker = scope.launch { tickLoop(run) }
        val end = try {
            run.result.await()
        } finally {
            ticker.cancel()
            connection.close()
            reader.cancel()
            if (activeRun === run) activeRun = null
            liveStatus = null
        }
        actor.join()
        return end
    }

    /**
     * Sends [op] on the active session and waits for its response, error or give-up.
     *
     * Returns [SessionReply.NoSession] when no session is established.
     */
    internal suspend fun request(op: Operation, body: JsonValue.Obj): SessionReply {
        val run = activeRun ?: return SessionReply.NoSession
        val reply = CompletableDeferred<SessionReply>()
        run.commands.trySend(Command.Request(op, body) { reply.complete(it) })
        return select {
            reply.onAwait { it }
            run.completion.onAwait { SessionReply.Closed }
        }
    }

    // --- session internals ---

    private class Pending(
        val op: Operation,
        val startedAtMs: Long,
        val onReply: (SessionReply) -> Unit,
    )

    private sealed interface Command {
        data class Frame(val body: ByteArray) : Command
        data object Tick : Command
        data class Request(
            val op: Operation,
            val body: JsonValue.Obj,
            val onReply: (SessionReply) -> Unit,
        ) : Command
        data object TransportClosed : Command
    }

    private inner class SessionRun(
        val connection: LinkTransportConnection,
        val session: CarSession,
        val phoneName: String?,
    ) {
        val commands = Channel<Command>(Channel.UNLIMITED)
        val result = CompletableDeferred<LinkSessionEnd>()
        val completion = CompletableDeferred<Unit>()
        val waiting = ArrayDeque<Command.Request>()
        val inFlight = HashMap<Long, Pending>()
        val writer = FrameWriter(connection.output)
        var helloStartedMs = 0L
        var closeReason: SessionCloseReason? = null
        var pendingClosing: ClosingReason? = null
        var phoneTooOld = false
    }

    private suspend fun readLoop(run: SessionRun) {
        val reader = FrameReader(run.connection.input)
        try {
            while (true) {
                val body = reader.readSecureFrame() ?: break
                run.commands.trySend(Command.Frame(body))
            }
        } catch (e: LinkFrameException) {
            trace.record(OP_FRAME, LinkTraceDirection.LOCAL, errorCode = "frame_error")
        } catch (e: IOException) {
            trace.record(OP_FRAME, LinkTraceDirection.LOCAL, errorCode = "io_error")
        } catch (e: CancellationException) {
            // Reader cancelled when the session ended; nothing to report.
        } finally {
            run.commands.trySend(Command.TransportClosed)
        }
    }

    private suspend fun tickLoop(run: SessionRun) {
        while (true) {
            delay(TICK_MS)
            run.commands.trySend(Command.Tick)
        }
    }

    private suspend fun runActor(run: SessionRun) {
        try {
            val now = monotonic.nowMs()
            run.helloStartedMs = now
            trace.record(Operation.SESSION_HELLO.wire, LinkTraceDirection.OUT)
            run.session.start(now)
            flushOutbound(run)
            if (run.session.isClosed) return
            processCommands(run)
        } finally {
            val end = resolveEnd(run)
            if (!run.session.isClosed) run.session.close()
            run.inFlight.values.forEach { it.onReply(SessionReply.Closed) }
            run.inFlight.clear()
            while (run.waiting.isNotEmpty()) run.waiting.removeFirst().onReply(SessionReply.Closed)
            run.connection.close()
            liveStatus = null
            run.completion.complete(Unit)
            run.result.complete(end)
            val currentRun = activeRun
            if ((currentRun == null || currentRun === run) && _state.value is LinkState.Connected) {
                // The manager decides the next state (Disconnected, Error, Unpaired); until then
                // the session is gone, so expose Disconnected rather than a stale Connected.
                // A newer session owns the state once it set activeRun.
                _state.value = LinkState.Disconnected
            }
        }
    }

    private suspend fun processCommands(run: SessionRun): LinkSessionEnd {
        while (true) {
            if (!handleCommand(run, run.commands.receive())) break
        }
        return resolveEnd(run)
    }

    /** Handles one actor command; returns false when the command loop must end. */
    private fun handleCommand(run: SessionRun, command: Command): Boolean {
        when (command) {
            is Command.Frame -> runCycle(run) {
                val now = monotonic.nowMs()
                handleEvents(run, run.session.onSecureFrame(command.body, now), now)
            }
            Command.Tick -> runCycle(run) {
                val now = monotonic.nowMs()
                handleEvents(run, run.session.onTick(now), now)
            }
            is Command.Request -> {
                sendOrQueue(run, command)
                return true
            }
            Command.TransportClosed -> {
                trace.record(OP_TRANSPORT, LinkTraceDirection.LOCAL, errorCode = "closed")
                return false
            }
        }
        return !run.session.isClosed
    }

    /** Runs one frame or tick step, then flushes outbound and queued requests while the session stays open. */
    private fun runCycle(run: SessionRun, step: () -> Unit) {
        if (run.session.isClosed) return
        step()
        flushOutbound(run)
        if (run.session.isClosed) return
        flushWaiting(run)
    }

    private fun resolveEnd(run: SessionRun): LinkSessionEnd {
        run.pendingClosing?.let { return LinkSessionEnd.Closing(it) }
        if (run.phoneTooOld) return LinkSessionEnd.PhoneTooOld
        return when (run.closeReason) {
            SessionCloseReason.HELLO_FAILED, SessionCloseReason.HELLO_TIMEOUT -> LinkSessionEnd.HelloFailed
            SessionCloseReason.LIVENESS_TIMEOUT -> LinkSessionEnd.LivenessTimeout
            SessionCloseReason.CLOSED_LOCALLY -> LinkSessionEnd.ClosedLocally
            SessionCloseReason.DECRYPT_FAILED, SessionCloseReason.RESERVED_TYPE,
            SessionCloseReason.INVALID_JSON, SessionCloseReason.ENVELOPE_VIOLATION -> LinkSessionEnd.ProtocolViolation
            null -> LinkSessionEnd.TransportClosed
        }
    }

    private fun flushOutbound(run: SessionRun) {
        while (!run.session.isClosed) {
            val body = run.session.pollOutbound() ?: break
            if (!writeSecureFrame(run, body)) return
        }
    }

    /**
     * Writes one secure frame under the write watchdog.
     *
     * A Bluetooth write can block without returning, which would stall the session actor and the
     * ping timeout with it. When the write makes no progress for [writeTimeoutMs], the watchdog
     * closes the connection from a second coroutine (the only way to unblock the write); the
     * session then ends as [LinkSessionEnd.TransportClosed]. The close happens before the trace
     * entry, and a throwing trace observer is ignored, so diagnostics cannot pre-empt it. Returns
     * false when the session closed because the write failed.
     */
    private fun writeSecureFrame(run: SessionRun, body: ByteArray): Boolean {
        val guard = WriteGuard()
        val watchdog = scope.launch(ioDispatcher) {
            delay(writeTimeoutMs.coerceAtLeast(1L))
            if (guard.timedOut()) {
                run.connection.close()
                runCatching {
                    trace.record(OP_TRANSPORT, LinkTraceDirection.LOCAL, errorCode = ERROR_WRITE_TIMEOUT)
                }
            }
        }
        return try {
            run.writer.writeSecureFrame(body)
            true
        } catch (e: LinkFrameException) {
            trace.record(OP_TRANSPORT, LinkTraceDirection.LOCAL, errorCode = "write_failed")
            run.session.close()
            false
        } finally {
            guard.completed()
            watchdog.cancel()
        }
    }

    /** One-shot flag between a write and its watchdog; only one of them wins. */
    private class WriteGuard {
        private val done = AtomicBoolean(false)

        fun completed() {
            done.set(true)
        }

        fun timedOut(): Boolean = done.compareAndSet(false, true)
    }

    private fun handleEvents(run: SessionRun, events: List<SessionEvent>, now: Long) {
        for (event in events) {
            when (event) {
                is SessionEvent.HelloAccepted -> handleHelloAccepted(run, event.body, now)
                is SessionEvent.HelloFailed -> trace.record(
                    Operation.SESSION_HELLO.wire,
                    LinkTraceDirection.IN,
                    errorCode = event.error.kind.wire,
                )
                is SessionEvent.ResponseReceived -> handleResponse(run, event.id, event.op, event.body, now)
                is SessionEvent.ErrorReceived -> handleError(run, event.id, event.error, now)
                is SessionEvent.PushReceived -> handlePush(run, event.op, event.body)
                is SessionEvent.RequestTimedOut -> handleTimedOut(run, event.id, event.op, now)
                is SessionEvent.Closed -> handleClosed(run, event.reason)
            }
        }
    }

    private fun handleHelloAccepted(run: SessionRun, body: JsonValue.Obj, now: Long) {
        val status = try {
            SessionCodecs.decodeStatusResponse(body)
        } catch (e: ContractFieldException) {
            run.session.close()
            return
        }
        trace.record(
            Operation.SESSION_HELLO.wire,
            LinkTraceDirection.IN,
            bytes = StrictJson.writeBytes(body).size,
            latencyMs = now - run.helloStartedMs,
        )
        applyStatus(run, status, isHello = true)
    }

    private fun handleResponse(run: SessionRun, id: Long, op: String, body: JsonValue.Obj, now: Long) {
        val pending = run.inFlight.remove(id)
        if (pending == null) {
            // Not in flight: the liveness ping response, or a late response to a request the car
            // gave up on (the protocol client discards it without an event; the cycle-end flush
            // in processCommands covers that path). In both cases the slot is free (LP.9).
            if (op == Operation.SESSION_PING.wire) handlePingResponse(body)
            flushWaiting(run)
            return
        }
        trace.record(
            pending.op.wire,
            LinkTraceDirection.IN,
            bytes = StrictJson.writeBytes(body).size,
            latencyMs = now - pending.startedAtMs,
        )
        pending.onReply(SessionReply.Response(body))
        flushWaiting(run)
    }

    /** `session.ping` is sent by [CarSession] itself; its response only refreshes the clock offset (LP.11). */
    private fun handlePingResponse(body: JsonValue.Obj) {
        val pong = try {
            SessionCodecs.decodePingResponse(body)
        } catch (e: ContractFieldException) {
            trace.record(Operation.SESSION_PING.wire, LinkTraceDirection.IN, errorCode = "bad_response")
            return
        }
        trace.record(Operation.SESSION_PING.wire, LinkTraceDirection.IN, bytes = StrictJson.writeBytes(body).size)
        clockSync.onPhoneTime(pong.nowMs, pong.tz)
    }

    private fun handleError(run: SessionRun, id: Long, error: ContractError, now: Long) {
        val pending = run.inFlight.remove(id)
        if (pending == null) {
            // Late error for a request the car gave up on: the protocol client discards it without
            // an event, so the cycle-end flush in processCommands releases queued requests (LP.9).
            flushWaiting(run)
            return
        }
        trace.record(
            pending.op.wire,
            LinkTraceDirection.IN,
            latencyMs = now - pending.startedAtMs,
            errorCode = error.kind.wire,
        )
        pending.onReply(SessionReply.Error(error))
        flushWaiting(run)
    }

    private fun handleTimedOut(run: SessionRun, id: Long, op: String, now: Long) {
        val pending = run.inFlight.remove(id) ?: return
        trace.record(op, LinkTraceDirection.IN, latencyMs = now - pending.startedAtMs, errorCode = ERROR_TIMEOUT)
        pending.onReply(SessionReply.TimedOut)
    }

    private fun handleClosed(run: SessionRun, reason: SessionCloseReason) {
        run.closeReason = reason
        trace.record(OP_CLOSED, LinkTraceDirection.LOCAL, errorCode = reason.name.lowercase(Locale.ROOT))
    }

    private fun handlePush(run: SessionRun, op: String, body: JsonValue.Obj) {
        val bytes = StrictJson.writeBytes(body).size
        // Trace only a known push name from [PushOp]; an unknown peer op stays out of diagnostics (LP.12).
        val traceOp = if (PushOp.fromWire(op) != null) op else OP_UNKNOWN_PUSH
        val push = try {
            PushCodec.decode(op, body)
        } catch (e: ContractFieldException) {
            trace.record(traceOp, LinkTraceDirection.IN, bytes = bytes, errorCode = "malformed_push")
            return
        }
        trace.record(traceOp, LinkTraceDirection.IN, bytes = bytes)
        when (push) {
            null -> Unit
            is LinkPush.MessagesPosted -> pushBus.publishMessagesPosted(push.push.thread.toPhone())
            is LinkPush.MessagesRemoved -> pushBus.publishMessagesRemoved(
                PhoneMessagesRemoved(push.push.threadId, push.push.reason.toPhone()),
            )
            LinkPush.CalendarChanged -> pushBus.publishCalendarChanged()
            is LinkPush.CallsState -> pushBus.publishCallState(push.push.toPhone())
            is LinkPush.CallsMissed -> pushBus.publishCallMissed(push.push.toPhone())
            LinkPush.SessionChanged -> requestStatusRefresh(run)
            is LinkPush.SessionClosing -> handleSessionClosing(run, push.reason)
        }
    }

    private fun handleSessionClosing(run: SessionRun, reason: ClosingReason) {
        run.pendingClosing = reason
        trace.record(OP_SESSION_CLOSING, LinkTraceDirection.IN, errorCode = reason.wire.orEmpty())
        run.session.close()
    }

    private fun requestStatusRefresh(run: SessionRun) {
        val command = Command.Request(Operation.SESSION_STATUS, SessionCodecs.encodeEmptyBody()) { reply ->
            if (reply is SessionReply.Response) handleStatusBody(run, reply.body)
        }
        sendOrQueue(run, command)
    }

    private fun handleStatusBody(run: SessionRun, body: JsonValue.Obj) {
        val status = try {
            SessionCodecs.decodeStatusResponse(body)
        } catch (e: ContractFieldException) {
            trace.record(Operation.SESSION_STATUS.wire, LinkTraceDirection.IN, errorCode = "bad_response")
            return
        }
        applyStatus(run, status, isHello = false)
    }

    private fun applyStatus(run: SessionRun, status: SessionStatus, isHello: Boolean) {
        liveStatus = status
        val snapshot = capabilitiesStore.apply(status, run.phoneName, wallClock())
        _capabilities.value = snapshot
        clockSync.onPhoneTime(status.nowMs, status.tz)
        if (snapshot.oldPhone) {
            // The phone app is too old to use: close the session and stop reconnecting until the
            // driver asks to retry after updating it (plan section 4.3.4).
            run.phoneTooOld = true
            _state.value = LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP)
            val op = if (isHello) Operation.SESSION_HELLO.wire else Operation.SESSION_STATUS.wire
            trace.record(op, LinkTraceDirection.LOCAL, errorCode = ERROR_OLD_PHONE)
            run.session.close()
            return
        }
        _state.value = LinkState.Connected(run.phoneName ?: snapshot.phoneName, snapshot)
        if (isHello) _connectedStatus.tryEmit(status)
    }

    private fun sendOrQueue(run: SessionRun, command: Command.Request) {
        if (run.session.isClosed || !run.session.isEstablished) {
            command.onReply(SessionReply.NoSession)
            return
        }
        if (run.session.outstandingCount >= Limits.MAX_OUTSTANDING_REQUESTS) {
            run.waiting.addLast(command)
            return
        }
        sendNow(run, command)
    }

    private fun sendNow(run: SessionRun, command: Command.Request) {
        val now = monotonic.nowMs()
        val id = run.session.sendRequest(command.op.wire, command.body, now)
        if (id == null) {
            command.onReply(SessionReply.NoSession)
            return
        }
        run.inFlight[id] = Pending(command.op, now, command.onReply)
        trace.record(command.op.wire, LinkTraceDirection.OUT, bytes = StrictJson.writeBytes(command.body).size)
        flushOutbound(run)
    }

    /** Sends queued requests while the session is established and has free slots (LP.6 limit of 8). */
    private fun flushWaiting(run: SessionRun) {
        if (run.session.isClosed || !run.session.isEstablished) return
        while (run.waiting.isNotEmpty() && run.session.outstandingCount < Limits.MAX_OUTSTANDING_REQUESTS) {
            sendNow(run, run.waiting.removeFirst())
        }
    }

    companion object {
        /** Timer tick period while a session runs. */
        const val TICK_MS = 200L

        /** Time an outbound frame write may block before the watchdog closes the connection. */
        const val WRITE_TIMEOUT_MS = 10_000L

        private const val OP_FRAME = "frame"
        private const val OP_TRANSPORT = "transport"
        private const val OP_CLOSED = "closed"
        private const val OP_SESSION_CLOSING = "session.closing"
        private const val OP_UNKNOWN_PUSH = "unknown_push"
        private const val ERROR_TIMEOUT = "timeout"
        private const val ERROR_OLD_PHONE = "old_phone"
        private const val ERROR_WRITE_TIMEOUT = "write_timeout"
    }
}
