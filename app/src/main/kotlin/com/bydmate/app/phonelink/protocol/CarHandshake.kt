package com.bydmate.app.phonelink.protocol

/** What the car's connection logic does after a failed LP.5 handshake. */
enum class HandshakeRecovery {
    /** `unknown_peer` or `bad_proof`: stop connecting and ask the user to pair again. */
    STOP_PAIR_AGAIN,

    /** `version`: stop connecting until one of the apps is updated. */
    STOP_VERSION,

    /** `protocol_error`, a closed connection or a missed deadline: retry as LP.11 describes. */
    RETRY,
}

/** Why an LP.5 handshake failed and what the car does about it. */
enum class HandshakeFailureReason(val wire: String?, val recovery: HandshakeRecovery) {
    UNKNOWN_PEER(ContractNames.REASON_UNKNOWN_PEER, HandshakeRecovery.STOP_PAIR_AGAIN),
    BAD_PROOF(ContractNames.REASON_BAD_PROOF, HandshakeRecovery.STOP_PAIR_AGAIN),
    VERSION(ContractNames.REASON_VERSION, HandshakeRecovery.STOP_VERSION),
    PROTOCOL_ERROR(ContractNames.REASON_PROTOCOL_ERROR, HandshakeRecovery.RETRY),

    /** A deadline passed and the car closed the connection itself. */
    TIMEOUT(null, HandshakeRecovery.RETRY),
    ;

    companion object {
        /** Maps a peer `auth_fail.reason`; unknown reasons count as `protocol_error`. */
        fun fromWire(raw: String): HandshakeFailureReason =
            entries.firstOrNull { it.wire == raw } ?: PROTOCOL_ERROR
    }
}

/** A failed handshake: [rawReason] keeps the peer's exact reason string when it sent one. */
data class HandshakeFailure(val reason: HandshakeFailureReason, val rawReason: String? = null)

/**
 * The derived session keys (LP.5): `k_cp` for car-to-phone frames, `k_pc` for phone-to-car.
 *
 * [CarSession] copies the keys and calls [clear] on the instance it was constructed with when it
 * closes; a caller that holds the instance can also call [clear] itself. [equals] compares the
 * key bytes in constant time; [hashCode] is not an authentication path. [toString] reveals nothing.
 */
class SessionKeys(
    kCp: ByteArray,
    kPc: ByteArray,
) {
    private val carToPhoneKey = kCp.copyOf()
    private val phoneToCarKey = kPc.copyOf()

    init {
        require(carToPhoneKey.size == Limits.PAIRING_KEY_BYTES) { "k_cp must be 32 bytes" }
        require(phoneToCarKey.size == Limits.PAIRING_KEY_BYTES) { "k_pc must be 32 bytes" }
    }

    /** A copy of `k_cp`, the key of car-to-phone secure frames. */
    fun carToPhoneKeyCopy(): ByteArray = carToPhoneKey.copyOf()

    /** A copy of `k_pc`, the key of phone-to-car secure frames. */
    fun phoneToCarKeyCopy(): ByteArray = phoneToCarKey.copyOf()

    /** Overwrites both keys best-effort once a [CarSession] has copied them (the JVM may hold copies). */
    fun clear() {
        LinkCrypto.wipe(carToPhoneKey, phoneToCarKey)
    }

    override fun equals(other: Any?): Boolean =
        other is SessionKeys &&
            LinkCrypto.constantTimeEquals(carToPhoneKey, other.carToPhoneKey) &&
            LinkCrypto.constantTimeEquals(phoneToCarKey, other.phoneToCarKey)

    override fun hashCode(): Int = 31 * carToPhoneKey.contentHashCode() + phoneToCarKey.contentHashCode()

    override fun toString(): String = "SessionKeys(redacted)"
}

/** The outcome of an LP.5 handshake step. */
sealed interface HandshakeResult {
    /** `auth_ok` received: switch to secure frames with [keys]. */
    data class Ready(val keys: SessionKeys) : HandshakeResult

    /** The handshake failed; apply [HandshakeFailure.reason]'s recovery. */
    data class Failed(val failure: HandshakeFailure) : HandshakeResult
}

/**
 * The car role of the LP.5 session handshake over plain frames, as a single-threaded state
 * machine.
 *
 * Lifecycle: [start] generates `auth_hello` (or sends the injected `a`) and begins the 5 s
 * handshake deadline; [onPlainFrame] takes each received body. The car checks `phone_id` and `P`
 * first and sends `Q` only when both match; it never sends `Q` to a phone whose proof failed.
 * Invalid JSON closes silently (LP.3); a missing or malformed field, unknown `t`, or a message
 * out of order answers `auth_fail` `protocol_error`; a wrong-length or wrong `mac` in
 * `auth_challenge` answers `auth_fail` `bad_proof`. A missed deadline closes silently with
 * [HandshakeFailureReason.TIMEOUT]. Outbound bodies are pulled with [pollOutbound].
 *
 * The car never logs or exposes keys, nonces or MACs; the derived session keys are handed out
 * only through [HandshakeResult.Ready].
 */
@Suppress("TooManyFunctions") // LP.5 state machine: challenge check, proof, auth_ok, timers and refusals
class CarHandshake(
    pairingKey: ByteArray,
    carId: ByteArray,
    phoneId: ByteArray,
    handshakeNonce: ByteArray = LinkCrypto.randomBytes(Limits.NONCE_BYTES_RAW),
) {
    private enum class Phase { IDLE, AWAITING_CHALLENGE, AWAITING_OK, COMPLETED, CLOSED }

    private val pairingKey: ByteArray = pairingKey.copyOf()
    private val carId: ByteArray = carId.copyOf()
    private val phoneId: ByteArray = phoneId.copyOf()
    private val carNonce: ByteArray = handshakeNonce.copyOf()
    private val outbound = ArrayDeque<ByteArray>()

    private var phase = Phase.IDLE
    private var deadlineMs: Long? = null
    private var phoneNonce: ByteArray? = null

    init {
        require(this.pairingKey.size == Limits.PAIRING_KEY_BYTES) { "pairing key must be 32 bytes" }
        require(this.carId.size == Limits.ID_BYTES) { "car_id must be 16 bytes" }
        require(this.phoneId.size == Limits.ID_BYTES) { "phone_id must be 16 bytes" }
        require(this.carNonce.size == Limits.NONCE_BYTES_RAW) { "nonce must be 32 bytes" }
    }

    /** Whether the handshake completed and derived the session keys. */
    val isCompleted: Boolean get() = phase == Phase.COMPLETED

    /** Whether the handshake failed and the car closed the connection. */
    val isClosed: Boolean get() = phase == Phase.CLOSED

    /**
     * Sends message 1 (`auth_hello`) and starts the 5 s handshake deadline.
     *
     * @throws IllegalStateException when called twice.
     */
    fun start(nowMs: Long) {
        check(phase == Phase.IDLE) { "handshake already started" }
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_HELLO)
                put(ContractNames.F_PROTO, ContractNames.PROTO_MAJOR)
                put(ContractNames.F_CAR_ID, Base64Url.encode(carId))
                put(ContractNames.F_NONCE, Base64Url.encode(carNonce))
            },
        )
        phase = Phase.AWAITING_CHALLENGE
        deadlineMs = nowMs + Limits.HANDSHAKE_TIMEOUT_MS
    }

    /**
     * Processes one plain-frame body received at [nowMs]: returns [HandshakeResult.Ready] or
     * [HandshakeResult.Failed] when the handshake ends, or null while it continues.
     *
     * [nowMs] is part of the state-machine signature shared with [CarPairing.onPlainFrame]; the
     * LP.5 deadline is fixed at [start], so nothing here depends on the receive time.
     */
    @Suppress("UnusedParameter")
    fun onPlainFrame(body: ByteArray, nowMs: Long): HandshakeResult? {
        if (phase != Phase.AWAITING_CHALLENGE && phase != Phase.AWAITING_OK) return null
        val json = try {
            StrictJson.parseObject(body)
        } catch (_: JsonParseException) {
            return closeSilently(HandshakeFailureReason.PROTOCOL_ERROR)
        }
        val type = try {
            json.stringOrNull(ContractNames.F_T)
        } catch (_: ContractFieldException) {
            return failWithAuthFail(HandshakeFailureReason.PROTOCOL_ERROR)
        } ?: return failWithAuthFail(HandshakeFailureReason.PROTOCOL_ERROR)
        return when {
            type == ContractNames.T_AUTH_FAIL -> guarded { handleAuthFail(json) }
            phase == Phase.AWAITING_CHALLENGE && type == ContractNames.T_AUTH_CHALLENGE ->
                guarded { handleChallenge(json) }
            phase == Phase.AWAITING_OK && type == ContractNames.T_AUTH_OK ->
                guarded { handleAuthOk() }
            else -> failWithAuthFail(HandshakeFailureReason.PROTOCOL_ERROR)
        }
    }

    /**
     * Checks the handshake deadline at [nowMs]: closes silently with
     * [HandshakeFailureReason.TIMEOUT] when it passed, otherwise null.
     */
    fun onDeadline(nowMs: Long): HandshakeResult? {
        if (phase != Phase.AWAITING_CHALLENGE && phase != Phase.AWAITING_OK) return null
        val deadline = deadlineMs ?: return null
        if (nowMs < deadline) return null
        phase = Phase.CLOSED
        deadlineMs = null
        scrubSecrets()
        return HandshakeResult.Failed(HandshakeFailure(HandshakeFailureReason.TIMEOUT))
    }

    /** The handshake deadline, or null when the handshake already ended. */
    fun nextDeadlineMs(): Long? = deadlineMs.takeIf { phase == Phase.AWAITING_CHALLENGE || phase == Phase.AWAITING_OK }

    /** The next plain-frame body to write, or null when none is pending. */
    fun pollOutbound(): ByteArray? = outbound.removeFirstOrNull()

    private fun handleAuthFail(json: JsonValue.Obj): HandshakeResult {
        val rawReason = json.requireString(ContractNames.F_REASON)
        phase = Phase.CLOSED
        deadlineMs = null
        scrubSecrets()
        return HandshakeResult.Failed(
            HandshakeFailure(HandshakeFailureReason.fromWire(rawReason), rawReason),
        )
    }

    private fun handleChallenge(json: JsonValue.Obj): HandshakeResult? {
        val phoneIdValue = b64uExact(json, ContractNames.F_PHONE_ID, Limits.ID_BYTES)
        val nonceB = b64uExact(json, ContractNames.F_NONCE, Limits.NONCE_BYTES_RAW)
        val mac = b64uRaw(json, ContractNames.F_MAC)
        if (mac.size != Limits.MAC_BYTES) return failWithAuthFail(HandshakeFailureReason.BAD_PROOF)
        val idsMatch = LinkCrypto.constantTimeEquals(phoneIdValue, phoneId)
        val expectedP = LinkCrypto.authPhoneProof(pairingKey, carId, phoneIdValue, carNonce, nonceB)
        val proofMatches = LinkCrypto.constantTimeEquals(mac, expectedP)
        if (!idsMatch || !proofMatches) return failWithAuthFail(HandshakeFailureReason.BAD_PROOF)
        val proofQ = LinkCrypto.authCarProof(pairingKey, carId, phoneId, carNonce, nonceB)
        phoneNonce = nonceB
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_PROOF)
                put(ContractNames.F_MAC, Base64Url.encode(proofQ))
            },
        )
        phase = Phase.AWAITING_OK
        return null
    }

    private fun handleAuthOk(): HandshakeResult {
        val nonceB = phoneNonce ?: return failWithAuthFail(HandshakeFailureReason.PROTOCOL_ERROR)
        val kCp = LinkCrypto.sessionKeyCarToPhone(pairingKey, carNonce, nonceB)
        val kPc = LinkCrypto.sessionKeyPhoneToCar(pairingKey, carNonce, nonceB)
        val keys = try {
            SessionKeys(kCp = kCp, kPc = kPc)
        } finally {
            // SessionKeys keeps its own copies; the derivation temporaries are wiped right away.
            LinkCrypto.wipe(kCp, kPc)
        }
        phase = Phase.COMPLETED
        deadlineMs = null
        scrubSecrets()
        return HandshakeResult.Ready(keys)
    }

    private fun failWithAuthFail(reason: HandshakeFailureReason): HandshakeResult.Failed {
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_FAIL)
                put(ContractNames.F_REASON, requireWire(reason.wire, ContractNames.F_REASON))
            },
        )
        phase = Phase.CLOSED
        deadlineMs = null
        scrubSecrets()
        return HandshakeResult.Failed(HandshakeFailure(reason, reason.wire))
    }

    private fun closeSilently(reason: HandshakeFailureReason): HandshakeResult.Failed {
        phase = Phase.CLOSED
        deadlineMs = null
        scrubSecrets()
        return HandshakeResult.Failed(HandshakeFailure(reason, reason.wire))
    }

    /** Wipes the handshake's secrets best-effort once it ended (JVM copies cannot be controlled). */
    private fun scrubSecrets() {
        LinkCrypto.wipe(pairingKey, carNonce)
        phoneNonce?.let { LinkCrypto.wipe(it) }
        phoneNonce = null
    }

    private fun guarded(block: () -> HandshakeResult?): HandshakeResult? = try {
        block()
    } catch (_: ContractFieldException) {
        failWithAuthFail(HandshakeFailureReason.PROTOCOL_ERROR)
    }

    private fun b64uRaw(json: JsonValue.Obj, key: String): ByteArray {
        val text = json.requireString(key)
        return Base64Url.decode(text) ?: throw ContractFieldException(key, "invalid base64url")
    }

    private fun b64uExact(json: JsonValue.Obj, key: String, expectedLength: Int): ByteArray {
        val bytes = b64uRaw(json, key)
        if (bytes.size != expectedLength) throw ContractFieldException(key, "wrong decoded length")
        return bytes
    }

    private fun enqueue(message: JsonValue.Obj) {
        outbound.addLast(StrictJson.writeBytes(message))
    }
}
