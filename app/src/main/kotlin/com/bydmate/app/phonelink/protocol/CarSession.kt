package com.bydmate.app.phonelink.protocol

/** Why [CarSession] closed the connection. */
enum class SessionCloseReason {
    /** A secure frame's GCM tag did not verify, or its sequence number was skipped or repeated. */
    DECRYPT_FAILED,

    /** A secure-frame plaintext began with a reserved type byte (not `0x01`). */
    RESERVED_TYPE,

    /** A secure-frame payload was not one strict JSON object (LP.3). */
    INVALID_JSON,

    /**
     * A message broke an LP.6 envelope or ordering rule, or the `session.hello` response body
     * failed its LP.9 schema.
     */
    ENVELOPE_VIOLATION,

    /** `session.hello` was answered with an error instead of its response (LP.9). */
    HELLO_FAILED,

    /**
     * `session.hello` was not answered within its deadline plus 2 s (LP.9 Deadlines). The hello
     * request cannot be retried on this connection, so the session closes instead of waiting
     * without a timer.
     */
    HELLO_TIMEOUT,

    /** Nothing arrived within 10 s after a `session.ping` (LP.11), or a ping was due while 8 requests were outstanding (LP.6 Load). */
    LIVENESS_TIMEOUT,

    /** The caller closed the session locally (for example app shutdown or `session.unpair`). */
    CLOSED_LOCALLY,
}

/** Something [CarSession] reports to the caller after a step. */
sealed interface SessionEvent {
    /** The `session.hello` response arrived; decode it with [SessionCodecs.decodeStatusResponse]. */
    data class HelloAccepted(val body: JsonValue.Obj) : SessionEvent

    /** `session.hello` was answered with [error]; the session closed and LP.11 retries apply. */
    data class HelloFailed(val error: ContractError) : SessionEvent

    /** The response to request [id] (`op` [op]) arrived while the car was still waiting. */
    data class ResponseReceived(val id: Long, val op: String, val body: JsonValue.Obj) : SessionEvent

    /** The error reply to request [id] (`op` [op]) arrived while the car was still waiting. */
    data class ErrorReceived(val id: Long, val op: String, val error: ContractError) : SessionEvent

    /** A push arrived; `body` is decoded by [PushCodec] under the same `op`. */
    data class PushReceived(val op: String, val body: JsonValue.Obj) : SessionEvent

    /**
     * The car waited the operation deadline plus 2 s for request [id] (`op` [op]) and gave up.
     * The request stays outstanding until its response arrives or the connection closes; a late
     * response is discarded (LP.9 Deadlines). When the request is `session.hello`, this is
     * followed by [Closed] with [SessionCloseReason.HELLO_TIMEOUT].
     */
    data class RequestTimedOut(val id: Long, val op: String) : SessionEvent

    /** The session closed the connection for [reason]; send nothing more on it. */
    data class Closed(val reason: SessionCloseReason) : SessionEvent
}

/**
 * The car role of the LP.6 secure message layer over one handshaken connection.
 *
 * Call [start] once right after the handshake, then feed every received secure-frame body to
 * [onSecureFrame] and periodic timer ticks to [onTick]; pull secure-frame bodies to write with
 * [pollOutbound] (the frame body is already encrypted; write it with
 * [FrameWriter.writeSecureFrame]). The session owns the send and receive sequence counters,
 * request ids, the outstanding set and all LP.9/LP.11 timers.
 *
 * Guarantees:
 * - the first secure message is `session.hello` (request id 1) and nothing else is sent until
 *   its response arrives; a second `session.hello` is refused;
 * - at most [Limits.MAX_OUTSTANDING_REQUESTS] requests are outstanding at once; [sendRequest]
 *   returns null when the session is not started, closed or established, the hello response is
 *   still awaited, or the limit is reached;
 * - `id`s start at 1 and increase by 1 per request;
 * - a response or error whose `id` matches no outstanding request, an unknown envelope shape,
 *   a push received before the hello response, or a phone request breaks the session and closes
 *   it without replying; a request received from the phone after the hello response is answered
 *   `unknown_op` (LP.6 Direction);
 * - the first secure frame after `auth_ok` must be `session.hello`; if the hello is unanswered by
 *   its deadline plus 2 s, the session closes with [SessionCloseReason.HELLO_TIMEOUT]. A hello
 *   response body that fails its LP.9 schema closes it with
 *   [SessionCloseReason.ENVELOPE_VIOLATION];
 * - late responses to given-up non-hello requests are discarded without closing, and the request
 *   stays outstanding until they arrive;
 * - liveness: `session.ping` when nothing has been received for 30 s, and the connection closes
 *   10 s after an unanswered ping; any received frame clears the pending ping deadline. When a
 *   ping is due while 8 requests are outstanding, the session closes with
 *   [SessionCloseReason.LIVENESS_TIMEOUT] (LP.6 Load, LP.11);
 * - [nextDeadlineMs] is non-null while a started session is open, so the caller always has a
 *   timer to arm; it is null before [start] and after the session closed;
 * - [close] and every protocol close drop queued outbound frames, clear the outstanding set and
 *   wipe the session key copies; they also call [SessionKeys.clear] on the keys instance this
 *   session was constructed with; [pollOutbound] yields nothing after a close;
 * - no keys, nonces, MACs or message content are stored in events, exceptions or `toString`.
 */
@Suppress("TooManyFunctions") // one state machine: send, receive, route, timers and liveness together
class CarSession(
    keys: SessionKeys,
    private val helloRequest: SessionHelloRequest,
) {
    private class PendingRequest(
        val id: Long,
        val op: String,
        val giveUpAtMs: Long,
        val trackDeadline: Boolean,
    ) {
        var givenUp: Boolean = false
    }

    private val sessionKeys: SessionKeys = keys
    private val kCp: ByteArray = keys.carToPhoneKeyCopy()
    private val kPc: ByteArray = keys.phoneToCarKeyCopy()
    private val outbound = ArrayDeque<ByteArray>()
    private val pending = LinkedHashMap<Long, PendingRequest>()

    private var nextRequestId: Long = Limits.ENVELOPE_ID_MIN
    private var helloRequestId: Long = -1L
    private var sendSeq: Long = 0L
    private var receiveSeq: Long = 0L
    private var started = false
    private var established = false
    private var closed = false
    private var lastReceivedMs: Long = 0L
    private var awaitingPongSinceMs: Long? = null

    /** Whether the `session.hello` response has arrived. */
    val isEstablished: Boolean get() = established

    /** Whether the session closed the connection or failed. */
    val isClosed: Boolean get() = closed

    /** How many requests are outstanding, including requests the car already gave up on. */
    val outstandingCount: Int get() = pending.size

    /**
     * Closes the session locally (app shutdown, completed `session.unpair`, replaced connection):
     * queued outbound frames and the outstanding set are dropped and the key copies are wiped.
     * Returns the [SessionEvent.Closed] event, or an empty list when already closed.
     */
    fun close(): List<SessionEvent> = close(SessionCloseReason.CLOSED_LOCALLY)

    /**
     * Queues the `session.hello` request (id 1) and starts the hello deadline plus the liveness
     * idle timer at [nowMs]. Nothing is queued and no state changes if encoding the request fails.
     *
     * @throws IllegalStateException when called twice.
     * @throws ContractFieldException when the request fields break LP.9 (for example a name over
     * 40 characters).
     */
    fun start(nowMs: Long) {
        check(!started) { "session already started" }
        val helloBody = SessionCodecs.encodeHelloRequest(helloRequest)
        val id = enqueueRequest(Operation.SESSION_HELLO, helloBody, nowMs, trackDeadline = true)
        started = true
        helloRequestId = id
        lastReceivedMs = nowMs
    }

    /**
     * Queues a request [op] with [body] at [nowMs] and returns its id, or null when the session
     * cannot send it now: not started, closed, `session.hello` not yet answered, a second
     * `session.hello`, or 8 requests already outstanding.
     *
     * The caller validates and encodes [body] for [op] with the operation's codec (for example
     * [MessagesCodecs.encodeReplyRequest]); this method checks only the envelope, the operation
     * name and the secure-frame size limit.
     *
     * @throws IllegalArgumentException when [op] is not an LP.9 operation, or when the encoded
     * secure frame would exceed the 262,144-byte plaintext limit. Nothing is queued or consumed then.
     */
    fun sendRequest(op: String, body: JsonValue.Obj, nowMs: Long): Long? {
        val operation = Operation.fromWire(op) ?: throw IllegalArgumentException("unknown operation")
        if (!started || closed || !established) return null
        if (operation == Operation.SESSION_HELLO) return null
        if (pending.size >= Limits.MAX_OUTSTANDING_REQUESTS) return null
        return enqueueRequest(operation, body, nowMs, trackDeadline = true)
    }

    /**
     * Processes one received secure-frame body at [nowMs] and returns the events it caused. A
     * violation closes the session and yields a single [SessionEvent.Closed]; a closed session
     * ignores further frames.
     */
    fun onSecureFrame(body: ByteArray, nowMs: Long): List<SessionEvent> {
        if (closed) return emptyList()
        val plaintext = LinkCrypto.decrypt(kPc, LinkCrypto.secureNonce(Limits.DIRECTION_PHONE_TO_CAR, receiveSeq), body)
            ?: return close(SessionCloseReason.DECRYPT_FAILED)
        receiveSeq += 1
        if (plaintext.isEmpty()) return close(SessionCloseReason.DECRYPT_FAILED)
        lastReceivedMs = nowMs
        awaitingPongSinceMs = null
        if ((plaintext[0].toInt() and 0xFF) != Limits.PAYLOAD_TYPE_MESSAGE) {
            return close(SessionCloseReason.RESERVED_TYPE)
        }
        val json = try {
            StrictJson.parseObject(plaintext.copyOfRange(1, plaintext.size))
        } catch (_: JsonParseException) {
            return close(SessionCloseReason.INVALID_JSON)
        }
        val message = try {
            LinkEnvelope.decode(json)
        } catch (_: EnvelopeViolationException) {
            return close(SessionCloseReason.ENVELOPE_VIOLATION)
        }
        return route(message)
    }

    /**
     * Advances the LP.9 request deadlines and LP.11 liveness timers to [nowMs] and returns the
     * events that fired. Call it at or before [nextDeadlineMs].
     */
    fun onTick(nowMs: Long): List<SessionEvent> {
        if (closed || !started) return emptyList()
        val events = ArrayList<SessionEvent>()
        for (request in pending.values.toList()) {
            if (request.trackDeadline && !request.givenUp && nowMs >= request.giveUpAtMs) {
                request.givenUp = true
                events.add(SessionEvent.RequestTimedOut(request.id, request.op))
                if (request.id == helloRequestId && !established) {
                    events.addAll(close(SessionCloseReason.HELLO_TIMEOUT))
                    return events
                }
            }
        }
        if (!established) return events
        val pongSince = awaitingPongSinceMs
        if (pongSince != null) {
            if (nowMs >= pongSince + Limits.LIVENESS_PING_CLOSE_MS) {
                events.addAll(close(SessionCloseReason.LIVENESS_TIMEOUT))
            }
            return events
        }
        if (nowMs - lastReceivedMs >= Limits.LIVENESS_IDLE_PING_MS) {
            if (pending.size < Limits.MAX_OUTSTANDING_REQUESTS) {
                enqueueRequest(Operation.SESSION_PING, JsonValue.Obj(emptyMap()), nowMs, trackDeadline = false)
                awaitingPongSinceMs = nowMs
            } else {
                events.addAll(close(SessionCloseReason.LIVENESS_TIMEOUT))
            }
        }
        return events
    }

    /**
     * The earliest timer among request deadlines, the liveness ping and its close deadline; null
     * before [start] and after the session closed. Non-null for every open session, including
     * one whose 8 outstanding slots are all given up (the liveness ping deadline then closes it).
     */
    fun nextDeadlineMs(): Long? {
        if (closed || !started) return null
        val deadlines = ArrayList<Long>()
        for (request in pending.values) {
            if (request.trackDeadline && !request.givenUp) deadlines.add(request.giveUpAtMs)
        }
        if (established) {
            val pongSince = awaitingPongSinceMs
            if (pongSince != null) {
                deadlines.add(pongSince + Limits.LIVENESS_PING_CLOSE_MS)
            } else {
                deadlines.add(lastReceivedMs + Limits.LIVENESS_IDLE_PING_MS)
            }
        }
        return deadlines.minOrNull()
    }

    /** The next secure-frame body to write (`ciphertext ‖ tag`), or null when none is pending. */
    fun pollOutbound(): ByteArray? {
        if (closed) return null
        return outbound.removeFirstOrNull()
    }

    private fun route(message: LinkMessage): List<SessionEvent> = when (message) {
        is LinkMessage.Response -> routeResponse(message)
        is LinkMessage.Error -> routeError(message)
        is LinkMessage.Push -> routePush(message)
        is LinkMessage.Request -> routePhoneRequest(message)
    }

    private fun routeResponse(response: LinkMessage.Response): List<SessionEvent> {
        val request = pending[response.id] ?: return close(SessionCloseReason.ENVELOPE_VIOLATION)
        pending.remove(response.id)
        if (request.givenUp) {
            if (response.id == helloRequestId && !established) {
                return close(SessionCloseReason.HELLO_TIMEOUT)
            }
            return emptyList()
        }
        if (response.id == helloRequestId && !established) {
            return acceptHello(response.body)
        }
        return listOf(SessionEvent.ResponseReceived(response.id, request.op, response.body))
    }

    private fun routeError(error: LinkMessage.Error): List<SessionEvent> {
        val request = pending[error.id] ?: return close(SessionCloseReason.ENVELOPE_VIOLATION)
        pending.remove(error.id)
        if (request.givenUp) {
            if (error.id == helloRequestId && !established) {
                return close(SessionCloseReason.HELLO_TIMEOUT)
            }
            return emptyList()
        }
        if (error.id == helloRequestId && !established) {
            return listOf(SessionEvent.HelloFailed(error.error)) + close(SessionCloseReason.HELLO_FAILED)
        }
        return listOf(SessionEvent.ErrorReceived(error.id, request.op, error.error))
    }

    /** Validates the `session.hello` response body (LP.9) before marking the session established. */
    private fun acceptHello(body: JsonValue.Obj): List<SessionEvent> {
        try {
            SessionCodecs.decodeStatusResponse(body)
        } catch (_: ContractFieldException) {
            return close(SessionCloseReason.ENVELOPE_VIOLATION)
        }
        established = true
        return listOf(SessionEvent.HelloAccepted(body))
    }

    private fun routePush(push: LinkMessage.Push): List<SessionEvent> {
        // The phone sends no push before the session.hello response (LP.6 Order).
        if (!established) return close(SessionCloseReason.ENVELOPE_VIOLATION)
        return listOf(SessionEvent.PushReceived(push.op, push.body))
    }

    private fun routePhoneRequest(request: LinkMessage.Request): List<SessionEvent> {
        if (!established) return close(SessionCloseReason.ENVELOPE_VIOLATION)
        // Version 1 has only phone pushes, so an unknown operation is the only answer (LP.6).
        enqueueEnvelope(
            LinkMessage.Error(request.id, ContractError(ContractNames.ERROR_UNKNOWN_OP)),
        )
        return emptyList()
    }

    /** Queues request [operation] atomically: nothing changes when sealing the frame throws. */
    private fun enqueueRequest(
        operation: Operation,
        body: JsonValue.Obj,
        nowMs: Long,
        trackDeadline: Boolean,
    ): Long {
        check(pending.size < Limits.MAX_OUTSTANDING_REQUESTS) { "too many outstanding requests" }
        val id = nextRequestId
        check(id <= Limits.ENVELOPE_ID_MAX) { "request ids exhausted" }
        val sealed = sealEnvelope(LinkMessage.Request(id, operation.wire, body))
        nextRequestId += 1
        pending[id] = PendingRequest(
            id = id,
            op = operation.wire,
            giveUpAtMs = nowMs + operation.deadlineMs + Limits.REQUEST_GIVE_UP_GRACE_MS,
            trackDeadline = trackDeadline,
        )
        outbound.addLast(sealed)
        return id
    }

    private fun enqueueEnvelope(message: LinkMessage) {
        outbound.addLast(sealEnvelope(message))
    }

    /**
     * Encodes, size-checks and encrypts [message] with the current send sequence number, which
     * advances only after a successful encrypt.
     */
    private fun sealEnvelope(message: LinkMessage): ByteArray {
        val payload = StrictJson.writeBytes(LinkEnvelope.encode(message))
        require(payload.size + 1 <= Limits.MAX_SECURE_PLAINTEXT_BYTES) {
            "message exceeds the secure frame limit"
        }
        val plaintext = ByteArray(payload.size + 1)
        plaintext[0] = Limits.PAYLOAD_TYPE_MESSAGE.toByte()
        System.arraycopy(payload, 0, plaintext, 1, payload.size)
        val nonce = LinkCrypto.secureNonce(Limits.DIRECTION_CAR_TO_PHONE, sendSeq)
        val sealed = LinkCrypto.encrypt(kCp, nonce, plaintext)
        sendSeq += 1
        return sealed
    }

    /** Closes the session: drops queued frames and outstanding requests, wipes the key copies. */
    private fun close(reason: SessionCloseReason): List<SessionEvent> {
        if (closed) return emptyList()
        closed = true
        outbound.clear()
        pending.clear()
        awaitingPongSinceMs = null
        LinkCrypto.wipe(kCp, kPc)
        sessionKeys.clear()
        return listOf(SessionEvent.Closed(reason))
    }
}
