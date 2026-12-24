package com.bydmate.app.phonelink.protocol

/** Why an LP.4 pairing attempt ended unsuccessfully; [PEER_REFUSED] carries an unknown peer reason. */
enum class PairingFailureReason(val wire: String?) {
    NOT_IN_PAIRING_MODE(ContractNames.REASON_NOT_IN_PAIRING_MODE),
    VERSION(ContractNames.REASON_VERSION),
    COMMIT_MISMATCH(ContractNames.REASON_COMMIT_MISMATCH),
    INVALID_KEY(ContractNames.REASON_INVALID_KEY),
    USER_REJECTED(ContractNames.REASON_USER_REJECTED),
    TIMEOUT(ContractNames.REASON_TIMEOUT),
    BAD_CONFIRM(ContractNames.REASON_BAD_CONFIRM),
    PROTOCOL_ERROR(ContractNames.REASON_PROTOCOL_ERROR),

    /** The peer sent `pair_refused` or `pair_abort` with a reason this version does not know. */
    PEER_REFUSED(null),
}

/** A failed pairing attempt: [peerInitiated] is true when the peer sent the refusal or abort. */
data class PairingFailure(
    val reason: PairingFailureReason,
    val rawReason: String? = null,
    val peerInitiated: Boolean = false,
)

/**
 * The pairing that both users confirmed (LP.4). Store [pairingKeyCopy] only encrypted (LP.12);
 * [toString] reveals nothing.
 */
class PairingRecord(
    pairingKey: ByteArray,
    peerId: ByteArray,
    /** The phone's display name as received, already truncated to 40 code points. */
    val peerName: String,
    /** The 6-digit code both screens showed, 0–999999. */
    val sas: Int,
) {
    // Copies on construction, so the pairing state machine can wipe its own arrays right away.
    private val pairingKey: ByteArray = pairingKey.copyOf()
    private val peerId: ByteArray = peerId.copyOf()

    /** A copy of the 32-byte pairing key `K`. */
    fun pairingKeyCopy(): ByteArray = pairingKey.copyOf()

    /** A copy of the phone's 16-byte `phone_id`. */
    fun peerIdCopy(): ByteArray = peerId.copyOf()

    /** Overwrites the copied key and peer id best-effort once the caller has stored the record. */
    fun clear() {
        LinkCrypto.wipe(pairingKey, peerId)
    }

    /** Compares the key and id bytes in constant time (not an authentication path); hashCode is not. */
    override fun equals(other: Any?): Boolean =
        other is PairingRecord &&
            LinkCrypto.constantTimeEquals(pairingKey, other.pairingKey) &&
            LinkCrypto.constantTimeEquals(peerId, other.peerId) &&
            peerName == other.peerName &&
            sas == other.sas

    override fun hashCode(): Int {
        var result = pairingKey.contentHashCode()
        result = 31 * result + peerId.contentHashCode()
        result = 31 * result + peerName.hashCode()
        result = 31 * result + sas
        return result
    }

    override fun toString(): String = "PairingRecord(sas=$sas)"
}

/** What the car's pairing screen and connection logic must react to (LP.4). */
sealed interface PairingResult {
    /**
     * Message 4 was processed: show [sasDisplayed] (for example `793 548`) and the sanitized
     * [peerName], and wait for the user's explicit confirmation, the peer's, or a timer.
     */
    data class CodeReady(val sas: Int, val sasDisplayed: String, val peerName: String) : PairingResult

    /** Both confirmations are in and the peer's MAC verified: store [record], then start LP.5. */
    data class Completed(val record: PairingRecord) : PairingResult

    /** The attempt ended with [failure]; the connection closes once the outbox has drained. */
    data class Failed(val failure: PairingFailure) : PairingResult
}

/**
 * The car role of LP.4 pairing over plain frames, as a single-threaded state machine.
 *
 * Lifecycle: [start] sends `pair_start`; each received plain-frame body goes to [onPlainFrame];
 * the user's decision comes through [confirmByUser] or [rejectByUser]; timers are driven by the
 * caller with [nextDeadlineMs] and [onDeadline]. Outbound plain-frame bodies wait in [pollOutbound]
 * for the transport to write (framed by [FrameWriter]); when [onDeadline] or an inbound message
 * closes the attempt, an abort body (if any) is still in the outbox for the caller to write and
 * flush before closing the connection.
 *
 * The state machine never generates randomness itself beyond [keyPair] and `carNonce` defaults,
 * never stores anything before [PairingResult.Completed], and nothing confirms automatically:
 * only [confirmByUser] counts as the user's confirmation.
 *
 * Message-sequence violations answer `pair_abort` with `protocol_error`; invalid JSON closes
 * silently (LP.3 Violations); an invalid public key (including wrong length) answers
 * `invalid_key`; a wrong-length or wrong confirmation MAC answers `bad_confirm`; a reveal that
 * does not match `pair_commit` answers `commit_mismatch`; every wait that runs out answers
 * `timeout`.
 */
@Suppress("TooManyFunctions") // LP.4 state machine: one transition per message, timer and user decision
class CarPairing(
    carId: ByteArray,
    carName: String,
    /** The fresh P-256 key pair of this attempt; tests pass the vector key pair. */
    private val keyPair: P256KeyPair = P256KeyPair.generate(),
    carNonce: ByteArray = LinkCrypto.randomBytes(Limits.NONCE_BYTES_RAW),
) {
    private enum class Phase { IDLE, AWAITING_COMMIT, AWAITING_REVEAL, AWAITING_DECISION, FINISHED, CLOSED }

    private val carId: ByteArray = carId.copyOf()
    private val carName: String = LinkText.truncateCodePoints(carName, Limits.TEXT_DISPLAY_NAME_MAX)
    private val carNonce: ByteArray = carNonce.copyOf()
    private val outbound = ArrayDeque<ByteArray>()

    private var phase = Phase.IDLE
    private var stepDeadlineMs: Long? = null
    private var ownDecisionDeadlineMs: Long? = null
    private var peerDecisionDeadlineMs: Long? = null
    private var peerId: ByteArray? = null
    private var peerName: String = ""
    private var commit: ByteArray? = null
    private var pairingKey: ByteArray? = null
    private var expectedPeerMac: ByteArray? = null
    private var ownMac: ByteArray? = null
    private var sasValue: Int = 0
    private var ownConfirmed = false
    private var peerConfirmed = false

    init {
        require(this.carId.size == Limits.ID_BYTES) { "car_id must be 16 bytes" }
        require(this.carNonce.size == Limits.NONCE_BYTES_RAW) { "nonce must be 32 bytes" }
    }

    /** Whether the pairing finished with [PairingResult.Completed]. */
    val isFinished: Boolean get() = phase == Phase.FINISHED

    /** Whether the attempt ended without a pairing. */
    val isClosed: Boolean get() = phase == Phase.CLOSED

    /**
     * Sends message 1 (`pair_start`) and starts the 10 s wait for `pair_commit`.
     *
     * @throws IllegalStateException when called twice.
     */
    fun start(nowMs: Long) {
        check(phase == Phase.IDLE) { "pairing already started" }
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_START)
                put(ContractNames.F_PROTO, ContractNames.PROTO_MAJOR)
                put(ContractNames.F_CAR_ID, Base64Url.encode(carId))
                put(ContractNames.F_CAR_NAME, carName)
            },
        )
        phase = Phase.AWAITING_COMMIT
        stepDeadlineMs = nowMs + Limits.PAIR_STEP_TIMEOUT_MS
    }

    /**
     * Processes one plain-frame body received at [nowMs] and returns the state change it caused,
     * or null while the attempt simply continues.
     */
    fun onPlainFrame(body: ByteArray, nowMs: Long): PairingResult? {
        if (phase == Phase.IDLE || phase == Phase.FINISHED || phase == Phase.CLOSED) return null
        val json = try {
            StrictJson.parseObject(body)
        } catch (_: JsonParseException) {
            return closeSilently(PairingFailureReason.PROTOCOL_ERROR)
        }
        val type = try {
            json.stringOrNull(ContractNames.F_T)
        } catch (_: ContractFieldException) {
            return abortProtocolError()
        } ?: return abortProtocolError()
        return dispatch(json, type, nowMs)
    }

    /** Routes one typed pairing message; a known type in the wrong phase is `protocol_error`. */
    private fun dispatch(json: JsonValue.Obj, type: String, nowMs: Long): PairingResult? = when (type) {
        ContractNames.T_PAIR_COMMIT ->
            if (phase == Phase.AWAITING_COMMIT) guarded { handleCommit(json, nowMs) } else abortProtocolError()
        ContractNames.T_PAIR_REVEAL ->
            if (phase == Phase.AWAITING_REVEAL) guarded { handleReveal(json, nowMs) } else abortProtocolError()
        ContractNames.T_PAIR_CONFIRM ->
            if (phase == Phase.AWAITING_DECISION) guarded { handleConfirm(json) } else abortProtocolError()
        ContractNames.T_PAIR_ABORT -> guarded { handleAbort(json) }
        ContractNames.T_PAIR_REFUSED ->
            if (phase == Phase.AWAITING_COMMIT) guarded { handleRefused(json) } else abortProtocolError()
        else -> abortProtocolError()
    }

    /**
     * The driver confirmed on the car's screen: sends `pair_confirm` and completes when the peer's
     * confirmation is already in.
     *
     * @throws IllegalStateException when no code is waiting for confirmation.
     */
    fun confirmByUser(): PairingResult? {
        check(phase == Phase.AWAITING_DECISION) { "no pairing code is waiting for confirmation" }
        if (ownConfirmed) return null
        ownConfirmed = true
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_CONFIRM)
                put(ContractNames.F_MAC, Base64Url.encode(ownMac ?: error("confirmation MAC not derived")))
            },
        )
        return if (peerConfirmed) complete() else null
    }

    /**
     * The driver rejected on the car's screen: sends `pair_abort` with `user_rejected` and closes.
     *
     * @throws IllegalStateException when no code is waiting for confirmation.
     */
    fun rejectByUser(): PairingResult {
        check(phase == Phase.AWAITING_DECISION) { "no pairing code is waiting for confirmation" }
        return abortPairing(PairingFailureReason.USER_REJECTED)
    }

    /**
     * Advances the pairing timers at [nowMs]: returns the failure when a wait has run out,
     * otherwise null. The abort frame is already in the outbox.
     */
    fun onDeadline(nowMs: Long): PairingResult? {
        val deadline = nextDeadlineMs() ?: return null
        if (nowMs < deadline) return null
        return abortPairing(PairingFailureReason.TIMEOUT)
    }

    /** The earliest active timer, or null when nothing is waiting. */
    fun nextDeadlineMs(): Long? = when (phase) {
        Phase.AWAITING_COMMIT, Phase.AWAITING_REVEAL -> stepDeadlineMs
        Phase.AWAITING_DECISION -> listOfNotNull(
            ownDecisionDeadlineMs?.takeIf { !ownConfirmed },
            peerDecisionDeadlineMs?.takeIf { !peerConfirmed },
        ).minOrNull()
        else -> null
    }

    /** The next plain-frame body to write, or null when none is pending. */
    fun pollOutbound(): ByteArray? = outbound.removeFirstOrNull()

    private fun handleCommit(json: JsonValue.Obj, nowMs: Long): PairingResult? {
        val phoneIdValue = b64uExact(json, ContractNames.F_PHONE_ID, Limits.ID_BYTES)
        val phoneNameStored = LinkText.truncateCodePoints(
            json.requireString(ContractNames.F_PHONE_NAME),
            Limits.TEXT_DISPLAY_NAME_MAX,
        )
        val commitValue = b64uExact(json, ContractNames.F_COMMIT, Limits.COMMIT_BYTES)
        peerId = phoneIdValue
        peerName = phoneNameStored
        commit = commitValue
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_KEY)
                put(ContractNames.F_PK, Base64Url.encode(keyPair.publicKeyCopy()))
                put(ContractNames.F_NONCE, Base64Url.encode(carNonce))
            },
        )
        phase = Phase.AWAITING_REVEAL
        stepDeadlineMs = nowMs + Limits.PAIR_STEP_TIMEOUT_MS
        return null
    }

    private fun handleReveal(json: JsonValue.Obj, nowMs: Long): PairingResult? {
        val phonePublicKey = b64uRaw(json, ContractNames.F_PK)
        if (!P256.isValidPublicKey(phonePublicKey)) return abortPairing(PairingFailureReason.INVALID_KEY)
        val phoneNonce = b64uExact(json, ContractNames.F_NONCE, Limits.NONCE_BYTES_RAW)
        val storedCommit = commit ?: return abortProtocolError()
        val recomputed = LinkCrypto.pairingCommitment(phonePublicKey, phoneNonce)
        if (!LinkCrypto.constantTimeEquals(recomputed, storedCommit)) {
            return abortPairing(PairingFailureReason.COMMIT_MISMATCH)
        }
        val phoneIdValue = peerId ?: return abortProtocolError()
        val transcript = LinkCrypto.pairingTranscript(
            carId = carId,
            phoneId = phoneIdValue,
            carPublicKey = keyPair.publicKeyCopy(),
            phonePublicKey = phonePublicKey,
            carNonce = carNonce,
            phoneNonce = phoneNonce,
        )
        val sharedSecret = keyPair.ecdh(phonePublicKey)
        val prk = LinkCrypto.pairingPrk(carNonce, phoneNonce, sharedSecret)
        val key = LinkCrypto.pairingKey(prk, transcript)
        LinkCrypto.wipe(sharedSecret, prk)
        val sas = LinkCrypto.sas(transcript)
        pairingKey = key
        expectedPeerMac = LinkCrypto.confirmMac(key, ConfirmRole.PHONE, transcript)
        ownMac = LinkCrypto.confirmMac(key, ConfirmRole.CAR, transcript)
        sasValue = sas
        stepDeadlineMs = null
        ownDecisionDeadlineMs = nowMs + Limits.PAIR_USER_DECISION_TIMEOUT_MS
        peerDecisionDeadlineMs = nowMs + Limits.PAIR_PEER_CONFIRM_TIMEOUT_MS
        phase = Phase.AWAITING_DECISION
        return PairingResult.CodeReady(sas, LinkCrypto.formatSas(sas), LinkText.displayName(peerName))
    }

    private fun handleConfirm(json: JsonValue.Obj): PairingResult? {
        if (peerConfirmed) return abortProtocolError()
        val mac = b64uRaw(json, ContractNames.F_MAC)
        if (mac.size != Limits.MAC_BYTES) return abortPairing(PairingFailureReason.BAD_CONFIRM)
        val expected = expectedPeerMac ?: return abortProtocolError()
        if (!LinkCrypto.constantTimeEquals(mac, expected)) return abortPairing(PairingFailureReason.BAD_CONFIRM)
        peerConfirmed = true
        return if (ownConfirmed) complete() else null
    }

    private fun handleAbort(json: JsonValue.Obj): PairingResult {
        val reason = json.requireString(ContractNames.F_REASON)
        closeState()
        return PairingResult.Failed(peerFailure(reason))
    }

    private fun handleRefused(json: JsonValue.Obj): PairingResult {
        val reason = json.requireString(ContractNames.F_REASON)
        closeState()
        return PairingResult.Failed(peerFailure(reason))
    }

    private fun peerFailure(reason: String): PairingFailure {
        val known = when (reason) {
            ContractNames.REASON_NOT_IN_PAIRING_MODE -> PairingFailureReason.NOT_IN_PAIRING_MODE
            ContractNames.REASON_VERSION -> PairingFailureReason.VERSION
            ContractNames.REASON_COMMIT_MISMATCH -> PairingFailureReason.COMMIT_MISMATCH
            ContractNames.REASON_INVALID_KEY -> PairingFailureReason.INVALID_KEY
            ContractNames.REASON_USER_REJECTED -> PairingFailureReason.USER_REJECTED
            ContractNames.REASON_TIMEOUT -> PairingFailureReason.TIMEOUT
            ContractNames.REASON_BAD_CONFIRM -> PairingFailureReason.BAD_CONFIRM
            ContractNames.REASON_PROTOCOL_ERROR -> PairingFailureReason.PROTOCOL_ERROR
            else -> PairingFailureReason.PEER_REFUSED
        }
        return PairingFailure(known, reason, peerInitiated = true)
    }

    private fun complete(): PairingResult {
        val key = pairingKey ?: error("pairing key not derived")
        val id = peerId ?: error("phone id not received")
        val record = PairingRecord(key, id, peerName, sasValue)
        closeTimers()
        wipeSecrets()
        phase = Phase.FINISHED
        return PairingResult.Completed(record)
    }

    private fun abortProtocolError(): PairingResult.Failed = abortPairing(PairingFailureReason.PROTOCOL_ERROR)

    private fun abortPairing(reason: PairingFailureReason): PairingResult.Failed {
        enqueue(
            jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_ABORT)
                put(ContractNames.F_REASON, requireWire(reason.wire, ContractNames.F_REASON))
            },
        )
        closeState()
        return PairingResult.Failed(PairingFailure(reason, reason.wire, peerInitiated = false))
    }

    private fun closeSilently(reason: PairingFailureReason): PairingResult.Failed {
        closeState()
        return PairingResult.Failed(PairingFailure(reason, reason.wire, peerInitiated = false))
    }

    private fun closeState() {
        closeTimers()
        wipeSecrets()
        phase = Phase.CLOSED
    }

    /** Wipes the attempt's secrets best-effort (JVM copies cannot be controlled). */
    private fun wipeSecrets() {
        val key = pairingKey
        val expected = expectedPeerMac
        val own = ownMac
        val peerCommit = commit
        if (key != null) LinkCrypto.wipe(key)
        if (expected != null) LinkCrypto.wipe(expected)
        if (own != null) LinkCrypto.wipe(own)
        if (peerCommit != null) LinkCrypto.wipe(peerCommit)
        LinkCrypto.wipe(carNonce)
        keyPair.clear()
        pairingKey = null
        expectedPeerMac = null
        ownMac = null
    }

    private fun closeTimers() {
        stepDeadlineMs = null
        ownDecisionDeadlineMs = null
        peerDecisionDeadlineMs = null
    }

    private fun guarded(block: () -> PairingResult?): PairingResult? = try {
        block()
    } catch (_: ContractFieldException) {
        abortProtocolError()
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
