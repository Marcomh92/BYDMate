package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.Base64Url
import com.bydmate.app.phonelink.protocol.CapabilityInfo
import com.bydmate.app.phonelink.protocol.CapabilityStatus
import com.bydmate.app.phonelink.protocol.ConfirmRole
import com.bydmate.app.phonelink.protocol.ContractError
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.JsonValue
import com.bydmate.app.phonelink.protocol.LinkCrypto
import com.bydmate.app.phonelink.protocol.LinkEnvelope
import com.bydmate.app.phonelink.protocol.LinkMessage
import com.bydmate.app.phonelink.protocol.Lp14Vectors
import com.bydmate.app.phonelink.protocol.P256
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionPingResponse
import com.bydmate.app.phonelink.protocol.SessionSettingsResponse
import com.bydmate.app.phonelink.protocol.SessionStatus
import com.bydmate.app.phonelink.protocol.SetupFlags
import com.bydmate.app.phonelink.protocol.StrictJson
import com.bydmate.app.phonelink.protocol.jsonObject
import com.bydmate.app.phonelink.protocol.requireString

/**
 * In-memory phone role written from Appendix C (LP.4/LP.5/LP.6) for the car-role tests.
 *
 * It is a synchronous shuttle, not a socket: tests feed it the plain-frame bodies the car
 * state machines poll and feed the returned bodies back, and likewise for secure frames
 * after the handshake. Misbehavior flags script the negative cases (bad commitment, bad
 * confirmation MACs, bad phone proof, auth_fail reasons, dropped operations, scripted
 * errors) without touching production code.
 */
class FakePhoneServer(
    /** Scalar of the scripted phone key pair; defaults to the LP.14 vector phone key. */
    phoneScalar: ByteArray = Lp14Vectors.dPhone,
    val phoneId: ByteArray = Lp14Vectors.phoneId,
    val phoneName: String = Lp14Vectors.PHONE_NAME,
    /** The pairing nonce the phone commits to and reveals (LP.14 n_phone by default). */
    var pairingNonce: ByteArray = Lp14Vectors.nPhone,
    /** The handshake nonce b sent in auth_challenge (LP.14 b by default). */
    var handshakeNonce: ByteArray = Lp14Vectors.b,
    /** The session.hello/status body the phone reports. */
    var status: SessionStatus = Lp14Vectors.vectorStatus(),
) {
    private val phonePublicKey: ByteArray = P256.publicKeyFromPrivateScalar(phoneScalar)
    private val phoneScalarCopy: ByteArray = phoneScalar.copyOf()

    // --- scripting flags (each names the LP.14 negative case it scripts) ---
    /** Refuse pairing with not_in_pairing_mode. */
    var refusePairingMode: Boolean = false

    /** Reveal a different nonce than the one committed to -> commit_mismatch. */
    var badCommit: Boolean = false

    /** Send pair_confirm with M_phone_bad (first byte flipped) -> bad_confirm. */
    var badPhoneConfirmMac: Boolean = false

    /** Reveal this (invalid) public key instead of pk_phone -> invalid_key. */
    var revealPublicKeyOverride: ByteArray? = null

    /** Send auth_challenge with P_bad (first byte flipped) -> bad_proof. */
    var badProofP: Boolean = false

    /** Answer auth_hello with auth_fail carrying this reason instead of a challenge. */
    var authFailReason: String? = null

    /** Operations the phone never answers (the car must time them out). */
    val droppedOps: MutableSet<String> = mutableSetOf()

    /** Scripted error replies by operation wire name. */
    val scriptedErrors: MutableMap<String, ContractError> = mutableMapOf()

    /** Scripted response bodies by operation wire name (overrides the defaults). */
    val scriptedResponses: MutableMap<String, JsonValue.Obj> = mutableMapOf()

    /** now_ms/tz the phone reports in session.ping responses. */
    var pingNowMs: Long = 1797638430000L

    // --- observations for assertions ---
    val receivedPlainTypes: MutableList<String> = mutableListOf()
    val receivedPlainBodies: MutableList<JsonValue.Obj> = mutableListOf()
    val receivedRequests: MutableList<LinkMessage.Request> = mutableListOf()

    var pairingKey: ByteArray? = null
        private set

    var pairedCarId: ByteArray? = null
        private set

    /** Whether the phone accepted the car's pair_confirm MAC. */
    var acceptedCarConfirm: Boolean = false
        private set

    /** Whether the phone accepted the car's auth_proof Q and sent auth_ok. */
    var handshakeComplete: Boolean = false
        private set

    private var expectedCarMac: ByteArray? = null
    private var phoneMac: ByteArray? = null
    private var carId: ByteArray? = null
    private var carPublicKey: ByteArray? = null
    private var carPairingNonce: ByteArray? = null
    private var carHandshakeNonce: ByteArray? = null

    private var kCp: ByteArray? = null
    private var kPc: ByteArray? = null
    private var receiveSeq: Long = 0
    private var sendSeq: Long = 0

    fun publicKeyCopy(): ByteArray = phonePublicKey.copyOf()

    // --- plain-frame side (LP.4 pairing, LP.5 handshake) ---

    /** Processes one plain-frame body from the car; returns the reply body, or null. */
    fun onPlainBody(body: ByteArray): ByteArray? {
        val json = StrictJson.parseObject(body)
        receivedPlainBodies += json
        val type = json.requireString(ContractNames.F_T)
        receivedPlainTypes += type
        return when (type) {
            ContractNames.T_PAIR_START -> onPairStart(json)
            ContractNames.T_PAIR_KEY -> onPairKey(json)
            ContractNames.T_PAIR_CONFIRM -> onPairConfirm(json)
            ContractNames.T_PAIR_ABORT -> null
            ContractNames.T_AUTH_HELLO -> onAuthHello(json)
            ContractNames.T_AUTH_PROOF -> onAuthProof(json)
            else -> null
        }
    }

    private fun onPairStart(json: JsonValue.Obj): ByteArray {
        carId = Base64Url.decodeExact(json.requireString(ContractNames.F_CAR_ID), 16)
        if (refusePairingMode) {
            return plain(jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_REFUSED)
                put(ContractNames.F_REASON, ContractNames.REASON_NOT_IN_PAIRING_MODE)
            })
        }
        val commit = LinkCrypto.pairingCommitment(phonePublicKey, pairingNonce)
        return plain(jsonObject {
            put(ContractNames.F_T, ContractNames.T_PAIR_COMMIT)
            put(ContractNames.F_PHONE_ID, Base64Url.encode(phoneId))
            put(ContractNames.F_PHONE_NAME, phoneName)
            put(ContractNames.F_COMMIT, Base64Url.encode(commit))
        })
    }

    private fun onPairKey(json: JsonValue.Obj): ByteArray {
        val pkCar = Base64Url.decode(json.requireString(ContractNames.F_PK)) ?: ByteArray(0)
        val nCar = Base64Url.decodeExact(json.requireString(ContractNames.F_NONCE), 32) ?: ByteArray(0)
        carPublicKey = pkCar
        carPairingNonce = nCar
        val revealNonce = if (badCommit) ByteArray(32) { 0x5A } else pairingNonce
        val revealPk = revealPublicKeyOverride ?: phonePublicKey
        if (revealPublicKeyOverride == null && !badCommit) {
            derivePairingMaterial(pkCar, nCar, pairingNonce, revealNonce)
        }
        return plain(jsonObject {
            put(ContractNames.F_T, ContractNames.T_PAIR_REVEAL)
            put(ContractNames.F_PK, Base64Url.encode(revealPk))
            put(ContractNames.F_NONCE, Base64Url.encode(revealNonce))
        })
    }

    private fun derivePairingMaterial(pkCar: ByteArray, nCar: ByteArray, committedNonce: ByteArray, revealNonce: ByteArray) {
        val car = carId ?: return
        val z = P256.ecdhX(phoneScalarCopy, pkCar)
        val transcript = LinkCrypto.pairingTranscript(car, phoneId, pkCar, phonePublicKey, nCar, revealNonce)
        val prk = LinkCrypto.pairingPrk(nCar, revealNonce, z)
        val key = LinkCrypto.pairingKey(prk, transcript)
        LinkCrypto.wipe(z, prk)
        pairingKey = key
        expectedCarMac = LinkCrypto.confirmMac(key, ConfirmRole.CAR, transcript)
        phoneMac = LinkCrypto.confirmMac(key, ConfirmRole.PHONE, transcript)
        // The commitment was over the committed nonce; with badCommit the car must reject the
        // reveal before it ever derives these values, so derive only on the honest path.
        check(committedNonce.contentEquals(revealNonce))
    }

    private fun onPairConfirm(json: JsonValue.Obj): ByteArray? {
        val mac = Base64Url.decode(json.requireString(ContractNames.F_MAC)) ?: ByteArray(0)
        val expected = expectedCarMac
        acceptedCarConfirm = expected != null && LinkCrypto.constantTimeEquals(mac, expected)
        if (!acceptedCarConfirm) {
            return plain(jsonObject {
                put(ContractNames.F_T, ContractNames.T_PAIR_ABORT)
                put(ContractNames.F_REASON, ContractNames.REASON_BAD_CONFIRM)
            })
        }
        pairedCarId = carId
        val macToSend = phoneMac!!.copyOf().also {
            if (badPhoneConfirmMac) it[0] = (it[0].toInt() xor 0x01).toByte()
        }
        return plain(jsonObject {
            put(ContractNames.F_T, ContractNames.T_PAIR_CONFIRM)
            put(ContractNames.F_MAC, Base64Url.encode(macToSend))
        })
    }

    private fun onAuthHello(json: JsonValue.Obj): ByteArray {
        val reason = authFailReason
        if (reason != null) {
            return plain(jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_FAIL)
                put(ContractNames.F_REASON, reason)
            })
        }
        val car = Base64Url.decodeExact(json.requireString(ContractNames.F_CAR_ID), 16) ?: ByteArray(16)
        carId = car
        val aNonce = Base64Url.decodeExact(json.requireString(ContractNames.F_NONCE), 32) ?: ByteArray(32)
        carHandshakeNonce = aNonce
        val proof = LinkCrypto.authPhoneProof(
            pairingKey ?: Lp14Vectors.pairingKeyK, car, phoneId, aNonce, handshakeNonce,
        ).copyOf().also {
            if (badProofP) it[0] = (it[0].toInt() xor 0x01).toByte()
        }
        return plain(jsonObject {
            put(ContractNames.F_T, ContractNames.T_AUTH_CHALLENGE)
            put(ContractNames.F_PHONE_ID, Base64Url.encode(phoneId))
            put(ContractNames.F_NONCE, Base64Url.encode(handshakeNonce))
            put(ContractNames.F_MAC, Base64Url.encode(proof))
        })
    }

    private fun onAuthProof(json: JsonValue.Obj): ByteArray {
        val mac = Base64Url.decode(json.requireString(ContractNames.F_MAC)) ?: ByteArray(0)
        val aNonce = carHandshakeNonce
        val car = carId
        val key = pairingKey ?: Lp14Vectors.pairingKeyK
        val expected = if (aNonce != null && car != null) {
            LinkCrypto.authCarProof(key, car, phoneId, aNonce, handshakeNonce)
        } else {
            null
        }
        if (expected == null || !LinkCrypto.constantTimeEquals(mac, expected)) {
            return plain(jsonObject {
                put(ContractNames.F_T, ContractNames.T_AUTH_FAIL)
                put(ContractNames.F_REASON, ContractNames.REASON_BAD_PROOF)
            })
        }
        kCp = LinkCrypto.sessionKeyCarToPhone(key, aNonce!!, handshakeNonce)
        kPc = LinkCrypto.sessionKeyPhoneToCar(key, aNonce, handshakeNonce)
        handshakeComplete = true
        return plain(jsonObject { put(ContractNames.F_T, ContractNames.T_AUTH_OK) })
    }

    // --- secure-frame side (LP.6) ---

    /** Processes one secure-frame body from the car; returns reply bodies to feed back. */
    fun onSecureBody(body: ByteArray): List<ByteArray> {
        val key = kCp ?: error("secure frame before handshake")
        val plainBytes = LinkCrypto.decrypt(key, LinkCrypto.secureNonce(1, receiveSeq), body)
            ?: error("car secure frame did not decrypt at seq $receiveSeq")
        receiveSeq += 1
        val replyBodies = mutableListOf<ByteArray>()
        when (val message = LinkEnvelope.decode(StrictJson.parseObject(plainBytes.copyOfRange(1, plainBytes.size)))) {
            is LinkMessage.Request -> {
                receivedRequests += message
                if (message.op !in droppedOps) {
                    scriptedErrors[message.op]?.let { error ->
                        replyBodies += seal(LinkMessage.Error(message.id, error))
                        return replyBodies
                    }
                    scriptedResponses[message.op]?.let { responseBody ->
                        replyBodies += seal(LinkMessage.Response(message.id, responseBody))
                        return replyBodies
                    }
                    replyBodies += seal(defaultResponse(message))
                }
            }
            else -> Unit
        }
        return replyBodies
    }

    private fun defaultResponse(request: LinkMessage.Request): LinkMessage = when (request.op) {
        ContractNames.OP_SESSION_HELLO, ContractNames.OP_SESSION_STATUS ->
            LinkMessage.Response(request.id, SessionCodecs.encodeStatusResponse(status))

        ContractNames.OP_SESSION_PING ->
            LinkMessage.Response(request.id, SessionCodecs.encodePingResponse(SessionPingResponse(pingNowMs, status.tz)))

        ContractNames.OP_SESSION_SETTINGS ->
            LinkMessage.Response(
                request.id,
                SessionCodecs.encodeSettingsResponse(
                    SessionSettingsResponse(
                        applied = SessionCodecs.decodeSettingsRequest(request.body).values.keys.toList(),
                        ignored = emptyList(),
                    ),
                ),
            )

        else -> LinkMessage.Response(request.id, JsonValue.Obj(emptyMap()))
    }

    /** Seals one phone-to-car secure message with the next phone sequence number. */
    fun seal(message: LinkMessage): ByteArray {
        val key = kPc ?: error("seal before handshake")
        val payload = StrictJson.writeBytes(LinkEnvelope.encode(message))
        val plainBytes = byteArrayOf(0x01) + payload
        val sealed = LinkCrypto.encrypt(key, LinkCrypto.secureNonce(2, sendSeq), plainBytes)
        sendSeq += 1
        return sealed
    }

    /** Seals a raw phone-to-car plaintext (for reserved-type and envelope-violation cases). */
    fun sealPlaintext(plainBytes: ByteArray): ByteArray {
        val key = kPc ?: error("seal before handshake")
        val sealed = LinkCrypto.encrypt(key, LinkCrypto.secureNonce(2, sendSeq), plainBytes)
        sendSeq += 1
        return sealed
    }

    /** Seals a raw JSON text as a phone-to-car message payload (type byte 0x01). */
    fun sealJsonText(jsonText: String): ByteArray =
        sealPlaintext(byteArrayOf(0x01) + jsonText.toByteArray(Charsets.UTF_8))

    /** Queues one push for the car. */
    fun push(op: String, body: JsonValue.Obj): ByteArray = seal(LinkMessage.Push(op, body))

    private fun plain(obj: JsonValue.Obj): ByteArray = StrictJson.writeBytes(obj)

    companion object {
        /** A status whose capabilities are all ready (for sessions that need every operation). */
        fun allReadyStatus(): SessionStatus = Lp14Vectors.vectorStatus().copy(
            capabilities = Lp14Vectors.vectorStatus().capabilities.mapValues {
                CapabilityInfo(it.value.version, CapabilityStatus.READY, it.value.missing)
            },
            setup = SetupFlags(autoStart = true, notificationAccess = true),
        )
    }
}
