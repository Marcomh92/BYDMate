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
import com.bydmate.app.phonelink.protocol.longValueOrNull
import com.bydmate.app.phonelink.protocol.requireString
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * In-memory phone role written independently from the contract (LP.4/LP.5/LP.6/LP.9, W-02/IOP-03)
 * for the car-role tests. It is a synchronous shuttle, not a socket: tests feed it the plain-frame
 * bodies the car state machines poll and feed the returned bodies back, and likewise for secure
 * frames after the handshake. Misbehavior flags script the negative cases (bad commitment, bad
 * confirmation MACs, bad phone proof, auth_fail reasons, dropped operations, scripted errors)
 * without touching production code.
 *
 * Strictness (LP.6/LP.9, W-02): the first secure request must be `session.hello` (any other first
 * request, or a second hello, closes without a reply); unknown operations answer `unknown_op`;
 * more than 8 outstanding requests answer `busy`; writes require a valid `op_key`, replay a
 * recorded success with `"replayed": true`, refuse key reuse across operations with `bad_request`,
 * and enforce the `messages.reply`/`sms.send` rate limits with `not_allowed`/`rate_limited`.
 * Calendar writes enforce the LP.9 rules the real phone enforces: `tz`/`all_day` only on
 * non-repeating events, no `rrule` on a single occurrence, a series (`scope=all`) may not move to
 * another local day, `instance_begin_ms` must name a real occurrence (`not_found`), unsupported
 * repeat rules are `bad_request` on `rrule`, and update/delete answer `not_allowed` in the order
 * `read_only_calendar`, `not_organizer`, `has_attendees`. Data answers come from the synthetic
 * seed in `phonelink/transcripts.json` (see that directory's README), never `{}` by default.
 */
@Suppress("LargeClass") // one scripted phone role: handshake, strict dispatch, validators and seeded responses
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

    /** The phone clock the strict fake uses for rate-limit windows and occurrence picking. */
    var fakeNowMs: Long = 1797638430000L

    /** Phone call state for `call_control.*`: "idle", "ringing" or "offhook". */
    var callState: String = "idle"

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

    // --- strict session/write state (LP.6/LP.9) ---
    private var helloSeen: Boolean = false
    private var helloDone: Boolean = false
    private var secureClosed: Boolean = false
    private val outstandingIds: MutableSet<Long> = linkedSetOf()

    private data class OpKeyRecord(val op: String, val body: JsonValue.Obj?)

    private val opKeyJournal: MutableMap<String, OpKeyRecord> = mutableMapOf()
    private val writeTimesByOp: MutableMap<String, MutableList<Long>> = mutableMapOf(
        ContractNames.OP_MESSAGES_REPLY to mutableListOf(),
        ContractNames.OP_SMS_SEND to mutableListOf(),
    )
    private var createdCounter: Int = 0

    /** Synthetic seed data loaded from `phonelink/transcripts.json` (empty when absent). */
    private val seedCalendars: List<JsonValue.Obj>
    private val seedThreads: List<JsonValue.Obj>
    private val seedContacts: List<JsonValue.Obj>
    private val seedCalls: List<JsonValue.Obj>
    private val seedApps: List<JsonValue.Obj>

    /** Mutable event seed: creates/updates/deletes change what later reads return. */
    private val seedEvents: MutableList<JsonValue.Obj>

    init {
        val loaded = loadSeedObjects()
        seedCalendars = loaded["calendars"].orEmpty()
        seedThreads = loaded["threads"].orEmpty()
        seedContacts = loaded["contacts"].orEmpty()
        seedCalls = loaded["calls"].orEmpty()
        seedApps = loaded["apps"].orEmpty()
        seedEvents = loaded["events"].orEmpty().toMutableList()
    }

    private fun loadSeedObjects(): Map<String, List<JsonValue.Obj>> {
        val text = javaClass.classLoader?.getResourceAsStream("phonelink/transcripts.json")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return emptyMap()
        val seed = StrictJson.parseObject(text.toByteArray(Charsets.UTF_8)).fields["seed"] as? JsonValue.Obj ?: return emptyMap()
        val out = mutableMapOf<String, List<JsonValue.Obj>>()
        for ((key, value) in seed.fields) {
            out[key] = (value as? JsonValue.Arr)?.items?.mapNotNull { it as? JsonValue.Obj } ?: emptyList()
        }
        return out
    }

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
    @Suppress("LongMethod", "CyclomaticComplexMethod") // LP.6 secure-frame gate: hello order, unknown op, busy and dispatch in one pass
    fun onSecureBody(body: ByteArray): List<ByteArray> {
        if (secureClosed) return emptyList()
        val key = kCp ?: error("secure frame before handshake")
        val plainBytes = LinkCrypto.decrypt(key, LinkCrypto.secureNonce(1, receiveSeq), body)
            ?: error("car secure frame did not decrypt at seq $receiveSeq")
        receiveSeq += 1
        val message = LinkEnvelope.decode(StrictJson.parseObject(plainBytes.copyOfRange(1, plainBytes.size)))
        if (message !is LinkMessage.Request) return emptyList()
        receivedRequests += message
        // LP.6 Order: session.hello first, nothing else before its response, no second hello.
        // A violation closes the connection without a reply.
        if (!helloDone) {
            if (message.op != ContractNames.OP_SESSION_HELLO || helloSeen) {
                secureClosed = true
                outstandingIds.clear()
                return emptyList()
            }
            helloSeen = true
        } else if (message.op == ContractNames.OP_SESSION_HELLO) {
            secureClosed = true
            outstandingIds.clear()
            return emptyList()
        }
        if (message.op !in KNOWN_OPS) {
            return listOf(seal(LinkMessage.Error(message.id, ContractError(ContractNames.ERROR_UNKNOWN_OP))))
        }
        if (message.id in outstandingIds) {
            secureClosed = true
            outstandingIds.clear()
            return emptyList()
        }
        if (message.op in droppedOps) {
            outstandingIds += message.id
            recordStartedWrite(message)
            return emptyList()
        }
        // LP.6 Load: at most 8 outstanding; beyond that the phone answers busy.
        if (outstandingIds.size >= MAX_OUTSTANDING) {
            val retryAfter = outstandingIds.firstOrNull()?.let { 1_000L } ?: 1_000L
            return listOf(
                seal(
                    LinkMessage.Error(
                        message.id,
                        ContractError(ContractNames.ERROR_BUSY, retryAfterMs = retryAfter),
                    ),
                ),
            )
        }
        outstandingIds += message.id
        try {
            val reply = handleStrict(message)
            if (message.op == ContractNames.OP_SESSION_HELLO) {
                if (reply is LinkMessage.Response) {
                    helloDone = true
                } else {
                    secureClosed = true
                }
            }
            if (message.op == ContractNames.OP_SESSION_UNPAIR) secureClosed = true
            return listOf(seal(reply))
        } finally {
            outstandingIds -= message.id
        }
    }

    private fun recordStartedWrite(request: LinkMessage.Request) {
        if (request.op !in WRITE_OPS) return
        val key = request.body.str(ContractNames.F_OP_KEY) ?: return
        if (!OP_KEY_VALID.matches(key)) return
        if (key !in opKeyJournal) opKeyJournal[key] = OpKeyRecord(request.op, null)
        writeTimesByOp[request.op]?.add(fakeNowMs)
    }

    /** One strict dispatch: journal, validation, scripting hooks, then the seeded default. */
    private fun handleStrict(request: LinkMessage.Request): LinkMessage {
        val isWrite = request.op in WRITE_OPS
        var opKey: String? = null
        if (isWrite) {
            opKey = request.body.str(ContractNames.F_OP_KEY)
            if (opKey == null || !OP_KEY_VALID.matches(opKey)) {
                return badRequest(request.id, ContractNames.F_OP_KEY)
            }
            val prior = opKeyJournal[opKey]
            if (prior != null) {
                if (prior.op != request.op) return badRequest(request.id, ContractNames.F_OP_KEY)
                val recorded = prior.body
                if (recorded != null) {
                    return LinkMessage.Response(
                        request.id,
                        JsonValue.Obj(recorded.fields + (ContractNames.F_REPLAYED to JsonValue.Bool(true))),
                    )
                }
                return LinkMessage.Error(request.id, ContractError(ContractNames.ERROR_OUTCOME_UNKNOWN))
            }
        }
        validateStrict(request)?.let { return it }
        scriptedErrors[request.op]?.let { return LinkMessage.Error(request.id, it) }
        val reply: LinkMessage = scriptedResponses[request.op]?.let { LinkMessage.Response(request.id, it) }
            ?: strictDefault(request)
        if (reply is LinkMessage.Response && isWrite && opKey != null) {
            opKeyJournal[opKey] = OpKeyRecord(request.op, reply.body)
            writeTimesByOp[request.op]?.add(fakeNowMs)
        }
        return reply
    }

    private fun badRequest(id: Long, field: String): LinkMessage.Error = LinkMessage.Error(
        id,
        ContractError(
            ContractNames.ERROR_BAD_REQUEST,
            detail = jsonObject { put(ContractNames.F_FIELD, field) },
        ),
    )

    private fun notAllowed(id: Long, reason: String): LinkMessage.Error = LinkMessage.Error(
        id,
        ContractError(
            ContractNames.ERROR_NOT_ALLOWED,
            detail = jsonObject { put(ContractNames.F_REASON, reason) },
        ),
    )

    private fun notFound(id: Long): LinkMessage.Error =
        LinkMessage.Error(id, ContractError(ContractNames.ERROR_NOT_FOUND))

    /** Validation refusals determined before acting (LP.6 step 2); null when the request may proceed. */
    @Suppress("CyclomaticComplexMethod") // one branch per contracted operation
    private fun validateStrict(request: LinkMessage.Request): LinkMessage.Error? {
        val body = request.body
        return when (request.op) {
            ContractNames.OP_SESSION_HELLO -> when {
                body.str(ContractNames.F_CAR_APP) == null -> badRequest(request.id, ContractNames.F_CAR_APP)
                body.str(ContractNames.F_CAR_VERSION) == null -> badRequest(request.id, ContractNames.F_CAR_VERSION)
                body.lng(ContractNames.F_PROTO_MINOR) == null -> badRequest(request.id, ContractNames.F_PROTO_MINOR)
                else -> null
            }
            ContractNames.OP_SESSION_SETTINGS -> {
                if (body.obj(ContractNames.F_VALUES) == null) badRequest(request.id, ContractNames.F_VALUES) else null
            }
            ContractNames.OP_MESSAGES_ACTIVE -> {
                val maxAge = body.lng(ContractNames.F_MAX_AGE_MIN)
                if (maxAge != null && maxAge !in 1..1440) badRequest(request.id, ContractNames.F_MAX_AGE_MIN) else null
            }
            ContractNames.OP_MESSAGES_REPLY -> validateReply(request)
            ContractNames.OP_MESSAGES_MARK_READ -> validateMarkRead(request)
            ContractNames.OP_MESSAGES_ROUTES -> validateRoutes(request)
            ContractNames.OP_SMS_SEND -> validateSms(request)
            ContractNames.OP_CONTACTS_LOOKUP -> validateContacts(request)
            ContractNames.OP_CALENDAR_EVENTS -> validateEvents(request)
            ContractNames.OP_CALENDAR_EVENT -> validateEventRead(request)
            ContractNames.OP_CALENDAR_CREATE -> validateCreate(request)
            ContractNames.OP_CALENDAR_UPDATE -> validateUpdate(request)
            ContractNames.OP_CALENDAR_DELETE -> validateDelete(request)
            ContractNames.OP_CALL_LOG_QUERY -> validateCallLog(request)
            else -> null
        }
    }

    private fun validateReply(request: LinkMessage.Request): LinkMessage.Error? {
        val threadId = request.body.str(ContractNames.F_THREAD_ID)
            ?: return badRequest(request.id, ContractNames.F_THREAD_ID)
        val text = request.body.str(ContractNames.F_TEXT)
        if (text == null || text.codePointCount(0, text.length) !in 1..2000) {
            return badRequest(request.id, ContractNames.F_TEXT)
        }
        val thread = seedThreads.firstOrNull { it.str(ContractNames.F_THREAD_ID) == threadId }
            ?: return notFound(request.id)
        if (thread.bl(ContractNames.F_CAN_REPLY) != true) {
            return notAllowed(request.id, ContractNames.REASON_NO_REPLY_ACTION)
        }
        return rateLimitError(request)
    }

    private fun validateMarkRead(request: LinkMessage.Request): LinkMessage.Error? {
        val threadId = request.body.str(ContractNames.F_THREAD_ID)
            ?: return badRequest(request.id, ContractNames.F_THREAD_ID)
        val thread = seedThreads.firstOrNull { it.str(ContractNames.F_THREAD_ID) == threadId }
            ?: return notFound(request.id)
        if (thread.bl(ContractNames.F_CAN_MARK_READ) != true) {
            return notAllowed(request.id, ContractNames.REASON_NO_MARK_READ_ACTION)
        }
        return null
    }

    private fun validateRoutes(request: LinkMessage.Request): LinkMessage.Error? {
        val numbers = request.body.strList(ContractNames.F_NUMBERS)
        val name = request.body.str(ContractNames.F_NAME)
        if (name == null && numbers.isNullOrEmpty()) return badRequest(request.id, ContractNames.F_NAME)
        if (numbers != null && numbers.size > 5) return badRequest(request.id, ContractNames.F_NUMBERS)
        if (numbers?.any { cleanNumber(it) == null } == true) return badRequest(request.id, ContractNames.F_NUMBERS)
        return null
    }

    private fun validateSms(request: LinkMessage.Request): LinkMessage.Error? {
        val number = request.body.str(ContractNames.F_NUMBER)
            ?: return badRequest(request.id, ContractNames.F_NUMBER)
        if (cleanNumber(number) == null) return badRequest(request.id, ContractNames.F_NUMBER)
        val text = request.body.str(ContractNames.F_TEXT)
        if (text == null || text.codePointCount(0, text.length) !in 1..2000) {
            return badRequest(request.id, ContractNames.F_TEXT)
        }
        return rateLimitError(request)
    }

    private fun rateLimitError(request: LinkMessage.Request): LinkMessage.Error? {
        val limit = when (request.op) {
            ContractNames.OP_MESSAGES_REPLY -> 20
            ContractNames.OP_SMS_SEND -> 10
            else -> return null
        }
        val windowStart = fakeNowMs - RATE_WINDOW_MS
        val times = writeTimesByOp[request.op].orEmpty().filter { it > windowStart }
        if (times.size < limit) return null
        val retryAfter = (times.min() + RATE_WINDOW_MS - fakeNowMs).coerceAtLeast(1L)
        return LinkMessage.Error(
            request.id,
            ContractError(
                ContractNames.ERROR_NOT_ALLOWED,
                detail = jsonObject { put(ContractNames.F_REASON, ContractNames.REASON_RATE_LIMITED) },
                retryAfterMs = retryAfter,
            ),
        )
    }

    private fun validateContacts(request: LinkMessage.Request): LinkMessage.Error? {
        val name = request.body.str(ContractNames.F_NAME)
        val number = request.body.str(ContractNames.F_NUMBER)
        if ((name == null) == (number == null)) return badRequest(request.id, ContractNames.F_NAME)
        if (number != null && cleanNumber(number) == null) return badRequest(request.id, ContractNames.F_NUMBER)
        val limit = request.body.lng(ContractNames.F_LIMIT)
        if (limit != null && limit !in 1..10) return badRequest(request.id, ContractNames.F_LIMIT)
        return null
    }

    private fun validateEvents(request: LinkMessage.Request): LinkMessage.Error? {
        val from = request.body.lng(ContractNames.F_FROM_MS)
            ?: return badRequest(request.id, ContractNames.F_FROM_MS)
        val to = request.body.lng(ContractNames.F_TO_MS)
            ?: return badRequest(request.id, ContractNames.F_TO_MS)
        if (to < from || to - from > WINDOW_MAX_MS) return badRequest(request.id, ContractNames.F_TO_MS)
        val limit = request.body.lng(ContractNames.F_LIMIT)
        if (limit != null && limit !in 1..200) return badRequest(request.id, ContractNames.F_LIMIT)
        val ids = request.body.strList(ContractNames.F_CALENDAR_IDS)
        if (ids != null && ids.size > 50) return badRequest(request.id, ContractNames.F_CALENDAR_IDS)
        return null
    }

    private fun validateEventRead(request: LinkMessage.Request): LinkMessage.Error? {
        val event = findEvent(request.body.str(ContractNames.F_EVENT_ID))
            ?: return if (request.body.str(ContractNames.F_EVENT_ID) == null) {
                badRequest(request.id, ContractNames.F_EVENT_ID)
            } else {
                notFound(request.id)
            }
        val instance = request.body.lng(ContractNames.F_INSTANCE_BEGIN_MS)
        if (instance != null && instance !in occurrencesOf(event)) return notFound(request.id)
        return null
    }

    private fun validateCreate(request: LinkMessage.Request): LinkMessage.Error? {
        val body = request.body
        val calendarId = body.str(ContractNames.F_CALENDAR_ID)
            ?: return badRequest(request.id, ContractNames.F_CALENDAR_ID)
        val calendar = seedCalendars.firstOrNull { it.str(ContractNames.F_CALENDAR_ID) == calendarId }
            ?: return notFound(request.id)
        val begin = body.lng(ContractNames.F_BEGIN_MS)
            ?: return badRequest(request.id, ContractNames.F_BEGIN_MS)
        val end = body.lng(ContractNames.F_END_MS)
            ?: return badRequest(request.id, ContractNames.F_END_MS)
        if (end < begin) return badRequest(request.id, ContractNames.F_END_MS)
        val allDay = body.bl(ContractNames.F_ALL_DAY) ?: false
        if (allDay) {
            if (begin % DAY_MS != 0L) return badRequest(request.id, ContractNames.F_BEGIN_MS)
            if (end % DAY_MS != 0L || end <= begin) return badRequest(request.id, ContractNames.F_END_MS)
        }
        body.str(ContractNames.F_RRULE)?.let { rule ->
            if (!rruleSupported(rule, allDay)) return badRequest(request.id, ContractNames.F_RRULE)
        }
        if (calendar.bl(ContractNames.F_WRITABLE) != true) {
            return notAllowed(request.id, ContractNames.REASON_READ_ONLY_CALENDAR)
        }
        return null
    }

    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth") // LP.9 update rules: scope, tz/all-day move and rrule checks
    private fun validateUpdate(request: LinkMessage.Request): LinkMessage.Error? {
        val body = request.body
        val eventId = body.str(ContractNames.F_EVENT_ID)
            ?: return badRequest(request.id, ContractNames.F_EVENT_ID)
        val event = findEvent(eventId) ?: return notFound(request.id)
        val instance = body.lng(ContractNames.F_INSTANCE_BEGIN_MS)
            ?: return badRequest(request.id, ContractNames.F_INSTANCE_BEGIN_MS)
        if (instance !in occurrencesOf(event)) return notFound(request.id)
        writeRuleError(request.id, event)?.let { return it }
        val set = body.obj(ContractNames.F_SET)
        val clear = body.strList(ContractNames.F_CLEAR)
        if (set == null && clear == null) return badRequest(request.id, ContractNames.F_SET)
        if (set != null && clear != null) {
            for (field in clear) {
                if (set.fields.containsKey(field)) return badRequest(request.id, ContractNames.F_CLEAR)
            }
        }
        if (event.bl(ContractNames.F_RECURRING) == true) {
            val scope = body.str(ContractNames.F_SCOPE)
            if (set != null && set.fields.containsKey(ContractNames.F_TZ)) {
                return badRequest(request.id, ContractNames.F_TZ)
            }
            if (set != null && set.fields.containsKey(ContractNames.F_ALL_DAY)) {
                return badRequest(request.id, ContractNames.F_ALL_DAY)
            }
            if (scope == ContractNames.SCOPE_THIS && set?.fields?.containsKey(ContractNames.F_RRULE) == true) {
                return badRequest(request.id, ContractNames.F_RRULE)
            }
            val newBegin = set?.lng(ContractNames.F_BEGIN_MS)
            if (scope == ContractNames.SCOPE_ALL && newBegin != null) {
                if (event.bl(ContractNames.F_ALL_DAY) == true) {
                    if (newBegin != instance) return badRequest(request.id, ContractNames.F_BEGIN_MS)
                } else {
                    val zone = eventZone(event)
                    if (localDate(instance, zone) != localDate(newBegin, zone)) {
                        return badRequest(request.id, ContractNames.F_BEGIN_MS)
                    }
                }
            }
        }
        set?.str(ContractNames.F_RRULE)?.let { rule ->
            val allDay = set.bl(ContractNames.F_ALL_DAY) ?: (event.bl(ContractNames.F_ALL_DAY) ?: false)
            if (!rruleSupported(rule, allDay)) return badRequest(request.id, ContractNames.F_RRULE)
        }
        return null
    }

    private fun validateDelete(request: LinkMessage.Request): LinkMessage.Error? {
        val body = request.body
        val event = findEvent(body.str(ContractNames.F_EVENT_ID))
            ?: return if (body.str(ContractNames.F_EVENT_ID) == null) {
                badRequest(request.id, ContractNames.F_EVENT_ID)
            } else {
                notFound(request.id)
            }
        val scope = body.str(ContractNames.F_SCOPE)
        val instance = body.lng(ContractNames.F_INSTANCE_BEGIN_MS)
        if (scope == ContractNames.SCOPE_THIS && instance == null) {
            return badRequest(request.id, ContractNames.F_INSTANCE_BEGIN_MS)
        }
        if (instance != null && instance !in occurrencesOf(event)) return notFound(request.id)
        return writeRuleError(request.id, event)
    }

    /** LP.9 update/delete write rules, first applicable reason in the contract's order. */
    private fun writeRuleError(id: Long, event: JsonValue.Obj): LinkMessage.Error? {
        val calendar = seedCalendars.firstOrNull {
            it.str(ContractNames.F_CALENDAR_ID) == event.str(ContractNames.F_CALENDAR_ID)
        }
        if (calendar != null && calendar.bl(ContractNames.F_WRITABLE) != true) {
            return notAllowed(id, ContractNames.REASON_READ_ONLY_CALENDAR)
        }
        val organizer = event.obj(ContractNames.F_ORGANIZER)
        if (organizer?.bl(ContractNames.F_SELF) != true) {
            return notAllowed(id, ContractNames.REASON_NOT_ORGANIZER)
        }
        if ((event.lng(ContractNames.F_ATTENDEE_COUNT) ?: 0L) > 0L) {
            return notAllowed(id, ContractNames.REASON_HAS_ATTENDEES)
        }
        return null
    }

    private fun validateCallLog(request: LinkMessage.Request): LinkMessage.Error? {
        val limit = request.body.lng(ContractNames.F_LIMIT)
        if (limit != null && limit !in 1..50) return badRequest(request.id, ContractNames.F_LIMIT)
        val types = request.body.strList(ContractNames.F_TYPES)
        if (types?.any { it !in CALL_TYPES } == true) return badRequest(request.id, ContractNames.F_TYPES)
        return null
    }

    /** Independent LP.9 `rrule` subset check (deliberately not the car's `LinkRrule`). */
    @Suppress("CyclomaticComplexMethod") // independent LP.9 rrule subset: one branch per clause
    private fun rruleSupported(rule: String, allDay: Boolean): Boolean {
        if (rule.isEmpty() || rule.length > 200) return false
        val parts = linkedMapOf<String, String>()
        for (part in rule.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0 || eq == part.length - 1) return false
            val name = part.substring(0, eq)
            if (name !in RRULE_PARTS || parts.put(name, part.substring(eq + 1)) != null) return false
        }
        val freq = parts["FREQ"] ?: return false
        if (freq !in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) return false
        parts["INTERVAL"]?.let { if (it.toIntOrNull() !in 1..99) return false }
        parts["BYDAY"]?.let { value ->
            if (freq != "WEEKLY") return false
            val days = value.split(',')
            if (days.any { it !in BYDAY_CODES } || days.size != days.toSet().size) return false
        }
        parts["BYMONTHDAY"]?.let { value ->
            if (freq != "MONTHLY" || value.toIntOrNull() !in 1..31) return false
        }
        if (parts.containsKey("COUNT") && parts.containsKey("UNTIL")) return false
        parts["COUNT"]?.let { if (it.toIntOrNull() !in 1..999) return false }
        parts["UNTIL"]?.let { until ->
            val ok = if (allDay) UNTIL_DATE.matches(until) else UNTIL_DATE_TIME.matches(until)
            if (!ok) return false
        }
        return true
    }

    @Suppress("CyclomaticComplexMethod") // one seeded default response per contracted operation
    private fun strictDefault(request: LinkMessage.Request): LinkMessage {
        val body = request.body
        return when (request.op) {
            ContractNames.OP_SESSION_HELLO, ContractNames.OP_SESSION_STATUS ->
                LinkMessage.Response(request.id, SessionCodecs.encodeStatusResponse(status))
            ContractNames.OP_SESSION_PING ->
                LinkMessage.Response(request.id, SessionCodecs.encodePingResponse(SessionPingResponse(pingNowMs, status.tz)))
            ContractNames.OP_SESSION_SETTINGS -> LinkMessage.Response(request.id, settingsResponse(body))
            ContractNames.OP_SESSION_UNPAIR -> LinkMessage.Response(request.id, JsonValue.Obj(emptyMap()))
            ContractNames.OP_MESSAGES_ACTIVE -> LinkMessage.Response(
                request.id,
                JsonValue.Obj(mapOf(ContractNames.F_THREADS to JsonValue.Arr(seedThreads))),
            )
            ContractNames.OP_MESSAGES_REPLY -> LinkMessage.Response(
                request.id,
                jsonObject { put(ContractNames.F_STATUS, ContractNames.SEND_STATUS_SENT) },
            )
            ContractNames.OP_MESSAGES_MARK_READ -> LinkMessage.Response(request.id, JsonValue.Obj(emptyMap()))
            ContractNames.OP_MESSAGES_ROUTES -> LinkMessage.Response(request.id, routesResponse(body))
            ContractNames.OP_MESSAGES_APPS -> LinkMessage.Response(
                request.id,
                JsonValue.Obj(mapOf(ContractNames.F_APPS to JsonValue.Arr(seedApps))),
            )
            ContractNames.OP_SMS_SEND -> {
                val text = body.str(ContractNames.F_TEXT).orEmpty()
                val points = text.codePointCount(0, text.length)
                val parts = if (points <= 160) 1 else (points + 152) / 153
                LinkMessage.Response(
                    request.id,
                    jsonObject {
                        put(ContractNames.F_STATUS, ContractNames.SEND_STATUS_SENT)
                        put(ContractNames.F_PARTS, parts)
                    },
                )
            }
            ContractNames.OP_CONTACTS_LOOKUP -> LinkMessage.Response(request.id, contactsResponse(body))
            ContractNames.OP_CALENDAR_CALENDARS -> LinkMessage.Response(
                request.id,
                JsonValue.Obj(mapOf(ContractNames.F_CALENDARS to JsonValue.Arr(seedCalendars))),
            )
            ContractNames.OP_CALENDAR_EVENTS -> LinkMessage.Response(request.id, eventsResponse(body))
            ContractNames.OP_CALENDAR_EVENT -> LinkMessage.Response(request.id, eventResponseBody(body))
            ContractNames.OP_CALENDAR_CREATE -> LinkMessage.Response(request.id, createResponse(body))
            ContractNames.OP_CALENDAR_UPDATE -> LinkMessage.Response(request.id, updateResponse(body))
            ContractNames.OP_CALENDAR_DELETE -> LinkMessage.Response(request.id, JsonValue.Obj(emptyMap()))
            ContractNames.OP_CALL_LOG_QUERY -> LinkMessage.Response(request.id, callLogResponse(body))
            ContractNames.OP_CALL_CONTROL_ANSWER, ContractNames.OP_CALL_CONTROL_DECLINE,
            ContractNames.OP_CALL_CONTROL_HANGUP -> controlResponse(request)
            else -> LinkMessage.Error(request.id, ContractError(ContractNames.ERROR_UNKNOWN_OP))
        }
    }

    private fun settingsResponse(body: JsonValue.Obj): JsonValue.Obj {
        val values = body.obj(ContractNames.F_VALUES) ?: return JsonValue.Obj(emptyMap())
        val applied = mutableListOf<String>()
        val ignored = mutableListOf<String>()
        for ((key, value) in values.fields) {
            val valid = when (key) {
                ContractNames.SETTING_MESSAGES_APPS ->
                    (value as? JsonValue.Arr)?.let { arr ->
                        arr.items.size <= 20 && arr.items.all { it is JsonValue.Str }
                    } == true
                ContractNames.SETTING_MESSAGES_SAVED_LINKS -> value is JsonValue.Bool
                ContractNames.SETTING_MESSAGES_SAVED_LINK_DAYS ->
                    (value as? JsonValue.Num)?.longValueOrNull()?.let { it in 1..30 } == true
                else -> false
            }
            if (valid) applied += key else ignored += key
        }
        return jsonObject {
            putStrings(ContractNames.F_APPLIED, applied)
            putStrings(ContractNames.F_IGNORED, ignored)
        }
    }

    private fun routesResponse(body: JsonValue.Obj): JsonValue.Obj {
        val name = body.str(ContractNames.F_NAME)?.let { normalizeName(it) }
        val numbers = body.strList(ContractNames.F_NUMBERS)
        val routes = seedThreads.mapNotNull { thread -> routeFor(thread, name, numbers) }
        return JsonValue.Obj(mapOf(ContractNames.F_ROUTES to JsonValue.Arr(routes)))
    }

    /** One active-thread route entry, or null when the thread is skipped or matches neither key. */
    private fun routeFor(thread: JsonValue.Obj, name: String?, numbers: List<String>?): JsonValue.Obj? {
        if (thread.bl(ContractNames.F_GROUP) == true) return null
        if (thread.bl(ContractNames.F_CAN_REPLY) != true) return null
        val sender = thread.obj(ContractNames.F_SENDER)
        val matchedKind = routeMatchKind(sender, thread, name, numbers) ?: return null
        return jsonObject {
            put(ContractNames.F_THREAD_ID, thread.str(ContractNames.F_THREAD_ID).orEmpty())
            put(ContractNames.F_APP, thread.str(ContractNames.F_APP).orEmpty())
            put(ContractNames.F_APP_LABEL, thread.str(ContractNames.F_APP_LABEL).orEmpty())
            put(ContractNames.F_KIND, ContractNames.ROUTE_KIND_ACTIVE)
            put(ContractNames.F_MATCH, matchedKind)
            put(ContractNames.F_AGE_MIN, 5)
        }
    }

    /** Match priority: a sender number match first, then a name match on the sender or thread title. */
    private fun routeMatchKind(
        sender: JsonValue.Obj?,
        thread: JsonValue.Obj,
        name: String?,
        numbers: List<String>?,
    ): String? {
        if (sender != null && numbers != null && routeNumberMatch(sender, numbers)) {
            return ContractNames.ROUTE_MATCH_NUMBER
        }
        return routeNameMatch(sender, thread, name)
    }

    private fun routeNumberMatch(sender: JsonValue.Obj, numbers: List<String>): Boolean {
        val own = listOfNotNull(sender.str(ContractNames.F_NUMBER), sender.str(ContractNames.F_E164))
        val e164 = sender.str(ContractNames.F_E164)
        return numbers.any { query -> own.any { numbersMatch(query, it, e164) } }
    }

    private fun routeNameMatch(sender: JsonValue.Obj?, thread: JsonValue.Obj, name: String?): String? {
        if (name == null || sender?.str(ContractNames.F_NUMBER) != null) return null
        val display = sender?.str(ContractNames.F_NAME) ?: thread.str(ContractNames.F_TITLE).orEmpty()
        return if (normalizeName(display) == name) ContractNames.ROUTE_MATCH_NAME else null
    }

    private fun contactsResponse(body: JsonValue.Obj): JsonValue.Obj {
        val limit = (body.lng(ContractNames.F_LIMIT) ?: 5L).toInt()
        val name = body.str(ContractNames.F_NAME)
        val number = body.str(ContractNames.F_NUMBER)
        val matched = seedContacts.filter { contact ->
            if (name != null) {
                contactNameMatches(name, contact.str(ContractNames.F_NAME).orEmpty())
            } else {
                val query = number.orEmpty()
                contact.arrObjs(ContractNames.F_NUMBERS).any { entry ->
                    val own = listOfNotNull(entry.str(ContractNames.F_NUMBER), entry.str(ContractNames.F_E164))
                    own.any { numbersMatch(query, it, entry.str(ContractNames.F_E164)) }
                }
            }
        }
        val ordered = if (name != null) {
            val queryWords = stripAccents(name).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            matched.sortedWith(
                compareBy<JsonValue.Obj> { contact ->
                    val contactName = stripAccents(contact.str(ContractNames.F_NAME).orEmpty()).lowercase()
                    val words = contactName.split(Regex("\\s+")).filter { it.isNotEmpty() }
                    when {
                        contactName == stripAccents(name).lowercase() -> 0
                        words.firstOrNull() == queryWords.firstOrNull() -> 1
                        else -> 2
                    }
                }.thenBy { it.str(ContractNames.F_NAME).orEmpty() },
            )
        } else {
            matched
        }
        return JsonValue.Obj(mapOf(ContractNames.F_CONTACTS to JsonValue.Arr(ordered.take(limit))))
    }

    private fun eventsResponse(body: JsonValue.Obj): JsonValue.Obj {
        val from = body.lng(ContractNames.F_FROM_MS) ?: 0L
        val to = body.lng(ContractNames.F_TO_MS) ?: Long.MAX_VALUE
        val zone = eventsZone(body)
        val calendarIds = body.strList(ContractNames.F_CALENDAR_IDS)?.toSet()
        val kind = body.str(ContractNames.F_KIND)
        val query = body.str(ContractNames.F_QUERY)?.lowercase()
        val limit = (body.lng(ContractNames.F_LIMIT) ?: 50L).toInt()
        val expanded = seedEvents
            .filter { event -> eventInQuery(event, calendarIds, kind, query) }
            .flatMap { event -> matchedOccurrences(event, from, to, zone) }
        val sorted = expanded.sortedWith(
            compareBy<JsonValue.Obj> { it.lng(ContractNames.F_BEGIN_MS) ?: 0L }
                .thenBy { it.str(ContractNames.F_TITLE).orEmpty() },
        )
        val truncated = sorted.size > limit
        return jsonObject {
            putObjects(ContractNames.F_EVENTS, sorted.take(limit))
            put(ContractNames.F_TRUNCATED, truncated)
        }
    }

    /** The zone a calendar query runs in: the request's `tz`, else the phone's, else UTC. */
    private fun eventsZone(body: JsonValue.Obj): ZoneId =
        body.str(ContractNames.F_TZ)?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: runCatching { ZoneId.of(status.tz) }.getOrDefault(ZoneId.of("UTC"))

    private fun eventInQuery(
        event: JsonValue.Obj,
        calendarIds: Set<String>?,
        kind: String?,
        query: String?,
    ): Boolean {
        if (calendarIds != null && event.str(ContractNames.F_CALENDAR_ID) !in calendarIds) return false
        if (kind != null && event.str(ContractNames.F_KIND) != kind) return false
        if (query != null && !eventMatchesQuery(event, query)) return false
        return true
    }

    private fun matchedOccurrences(event: JsonValue.Obj, from: Long, to: Long, zone: ZoneId): List<JsonValue.Obj> {
        val duration = (event.lng(ContractNames.F_END_MS) ?: 0L) - (event.lng(ContractNames.F_BEGIN_MS) ?: 0L)
        val emitted = mutableListOf<JsonValue.Obj>()
        for (occurrence in occurrencesOf(event)) {
            val occEnd = occurrence + duration
            if (windowMatches(event, occurrence, occEnd, from, to, zone)) {
                emitted += emitEvent(event, occurrence, occEnd, includeNotes = false)
            }
        }
        return emitted
    }

    private fun eventMatchesQuery(event: JsonValue.Obj, query: String): Boolean {
        if (event.str(ContractNames.F_TITLE).orEmpty().lowercase().contains(query)) return true
        if (event.str(ContractNames.F_LOCATION).orEmpty().lowercase().contains(query)) return true
        return event.arrObjs(ContractNames.F_ATTENDEES).any {
            it.str(ContractNames.F_NAME).orEmpty().lowercase().contains(query)
        }
    }

    @Suppress("LongParameterList") // six LP.8 window inputs, mirroring LinkTime.windowMatches
    private fun windowMatches(
        event: JsonValue.Obj,
        begin: Long,
        end: Long,
        from: Long,
        to: Long,
        zone: ZoneId,
    ): Boolean {
        if (event.bl(ContractNames.F_ALL_DAY) == true) {
            val date = Instant.ofEpochMilli(begin).atZone(ZoneId.of("UTC")).toLocalDate()
            val fromDate = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
            val toDate = Instant.ofEpochMilli(to - 1).atZone(zone).toLocalDate()
            return !date.isBefore(fromDate) && !date.isAfter(toDate)
        }
        return begin < to && (end > from || (end == begin && begin >= from))
    }

    private fun eventResponseBody(body: JsonValue.Obj): JsonValue.Obj {
        // Caller (validateEventRead) already established existence and instance validity; this
        // helper is only reached for a valid read, by the dispatch order in handleStrict.
        val event = findEvent(body.str(ContractNames.F_EVENT_ID))!!
        val occurrences = occurrencesOf(event)
        val instance = body.lng(ContractNames.F_INSTANCE_BEGIN_MS)
        val chosen = instance ?: occurrences.firstOrNull { it >= fakeNowMs } ?: occurrences.last()
        val duration = (event.lng(ContractNames.F_END_MS) ?: 0L) - (event.lng(ContractNames.F_BEGIN_MS) ?: 0L)
        val emitted = emitEvent(event, chosen, chosen + duration, includeNotes = body.bl(ContractNames.F_NOTES) == true)
        return jsonObject { put(ContractNames.F_EVENT, emitted) }
    }

    private fun createResponse(body: JsonValue.Obj): JsonValue.Obj {
        createdCounter += 1
        val eventId = "evt-created-$createdCounter"
        val begin = body.lng(ContractNames.F_BEGIN_MS) ?: 0L
        val end = body.lng(ContractNames.F_END_MS) ?: begin
        val allDay = body.bl(ContractNames.F_ALL_DAY) ?: false
        val rrule = body.str(ContractNames.F_RRULE)
        val fields = linkedMapOf<String, JsonValue>(
            ContractNames.F_EVENT_ID to JsonValue.Str(eventId),
            ContractNames.F_CALENDAR_ID to JsonValue.Str(body.str(ContractNames.F_CALENDAR_ID).orEmpty()),
            ContractNames.F_TITLE to JsonValue.Str(body.str(ContractNames.F_TITLE).orEmpty()),
            ContractNames.F_BEGIN_MS to JsonValue.Num(begin.toString()),
            ContractNames.F_END_MS to JsonValue.Num(end.toString()),
            ContractNames.F_ALL_DAY to JsonValue.Bool(allDay),
            ContractNames.F_ONLINE to JsonValue.Bool(false),
            ContractNames.F_STATUS to JsonValue.Str(ContractNames.EVENT_STATUS_CONFIRMED),
            ContractNames.F_SELF_STATUS to JsonValue.Str(ContractNames.SELF_STATUS_ORGANIZER),
            ContractNames.F_ORGANIZER to jsonObject { put(ContractNames.F_SELF, true) },
            ContractNames.F_ATTENDEES to JsonValue.Arr(emptyList()),
            ContractNames.F_ATTENDEE_COUNT to JsonValue.Num("0"),
            ContractNames.F_RECURRING to JsonValue.Bool(rrule != null),
            ContractNames.F_AVAILABILITY to JsonValue.Str(ContractNames.AVAILABILITY_BUSY),
            ContractNames.F_KIND to JsonValue.Str(body.str(ContractNames.F_KIND) ?: ContractNames.ITEM_KIND_EVENT),
            ContractNames.F_HAS_NOTES to JsonValue.Bool(body.str(ContractNames.F_DESCRIPTION) != null),
            "occurrences_ms" to JsonValue.Arr(listOf(JsonValue.Num(begin.toString()))),
        )
        body.str(ContractNames.F_TZ)?.let { fields[ContractNames.F_TZ] = JsonValue.Str(it) }
        body.str(ContractNames.F_LOCATION)?.let { fields[ContractNames.F_LOCATION] = JsonValue.Str(it) }
        rrule?.let { fields[ContractNames.F_RRULE] = JsonValue.Str(it) }
        body.lng(ContractNames.F_ALERT_MIN)?.let { fields[ContractNames.F_ALERT_MIN] = JsonValue.Num(it.toString()) }
        seedEvents += JsonValue.Obj(fields)
        return jsonObject { put(ContractNames.F_EVENT_ID, eventId) }
    }

    private fun updateResponse(body: JsonValue.Obj): JsonValue.Obj {
        val eventId = body.str(ContractNames.F_EVENT_ID).orEmpty()
        val set = body.obj(ContractNames.F_SET)
        if (set != null) {
            val index = seedEvents.indexOfFirst { it.str(ContractNames.F_EVENT_ID) == eventId }
            if (index >= 0) {
                val fields = LinkedHashMap(seedEvents[index].fields)
                for ((key, value) in set.fields) fields[key] = value
                if (set.fields.containsKey(ContractNames.F_RRULE)) {
                    fields[ContractNames.F_RECURRING] = JsonValue.Bool(true)
                }
                seedEvents[index] = JsonValue.Obj(fields)
            }
        }
        return jsonObject { put(ContractNames.F_EVENT_ID, eventId) }
    }

    private fun callLogResponse(body: JsonValue.Obj): JsonValue.Obj {
        val types = body.strList(ContractNames.F_TYPES)?.toSet() ?: setOf(ContractNames.CALL_TYPE_MISSED)
        val since = body.lng(ContractNames.F_SINCE_MS)
        val limit = (body.lng(ContractNames.F_LIMIT) ?: 20L).toInt()
        val calls = seedCalls
            .filter { it.str(ContractNames.F_TYPE) in types }
            .filter { since == null || (it.lng(ContractNames.F_TS_MS) ?: 0L) >= since }
            .sortedByDescending { it.lng(ContractNames.F_TS_MS) ?: 0L }
            .take(limit)
        return JsonValue.Obj(mapOf(ContractNames.F_CALLS to JsonValue.Arr(calls)))
    }

    private fun controlResponse(request: LinkMessage.Request): LinkMessage {
        val required = when (request.op) {
            ContractNames.OP_CALL_CONTROL_HANGUP -> "offhook"
            else -> "ringing"
        }
        if (callState != required) return notFound(request.id)
        callState = when (request.op) {
            ContractNames.OP_CALL_CONTROL_ANSWER -> "offhook"
            else -> "idle"
        }
        return LinkMessage.Response(request.id, JsonValue.Obj(emptyMap()))
    }

    private fun findEvent(eventId: String?): JsonValue.Obj? =
        seedEvents.firstOrNull { it.str(ContractNames.F_EVENT_ID) == eventId }

    private fun occurrencesOf(event: JsonValue.Obj): List<Long> {
        val listed = (event["occurrences_ms"] as? JsonValue.Arr)?.items
            ?.mapNotNull { (it as? JsonValue.Num)?.longValueOrNull() }
            .orEmpty()
        if (listed.isNotEmpty()) return listed
        return listOfNotNull(event.lng(ContractNames.F_BEGIN_MS))
    }

    private fun eventZone(event: JsonValue.Obj): ZoneId =
        event.str(ContractNames.F_TZ)?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: runCatching { ZoneId.of(status.tz) }.getOrDefault(ZoneId.of("UTC"))

    private fun localDate(epochMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    /** Emits one occurrence object: occurrence times substituted, seed-only fields and notes stripped. */
    private fun emitEvent(
        event: JsonValue.Obj,
        beginMs: Long,
        endMs: Long,
        includeNotes: Boolean,
    ): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>()
        for ((key, value) in event.fields) {
            val stripOccurrences = key == "occurrences_ms"
            val stripNotes = key == ContractNames.F_NOTES && !includeNotes
            if (stripOccurrences || stripNotes) continue
            fields[key] = value
        }
        fields[ContractNames.F_BEGIN_MS] = JsonValue.Num(beginMs.toString())
        fields[ContractNames.F_END_MS] = JsonValue.Num(endMs.toString())
        return JsonValue.Obj(fields)
    }

    private fun cleanNumber(raw: String): String? {
        val cleaned = raw.filterNot { it in " -.()/ " }
        val digits = cleaned.removePrefix("+")
        if (digits.length !in 3..20 || !digits.all { it.isDigit() }) return null
        if (cleaned.startsWith("+")) return cleaned
        return if (digits.isEmpty()) null else cleaned
    }

    private fun digitsOnly(raw: String): String = raw.filter { it.isDigit() }

    /** LP.8 number matching: E.164 equality, last-9 rule, or full digit equality. */
    private fun numbersMatch(query: String, own: String, ownE164: String?): Boolean {
        val queryE164 = query.takeIf { it.startsWith("+") }
        if (queryE164 != null && ownE164 != null && queryE164 == ownE164) return true
        val q = digitsOnly(query)
        val o = digitsOnly(own)
        if (q == o && q.isNotEmpty()) return true
        val oneSideLacksE164 = ownE164 == null || queryE164 == null
        if (oneSideLacksE164 && q.length >= 9 && o.length >= 9) {
            return q.takeLast(9) == o.takeLast(9)
        }
        return false
    }

    private fun contactNameMatches(query: String, displayName: String): Boolean {
        val queryWords = stripAccents(query).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (queryWords.isEmpty()) return false
        val nameWords = stripAccents(displayName).lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return queryWords.all { word -> nameWords.any { it.startsWith(word) } }
    }

    private fun stripAccents(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    private fun normalizeName(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase()
            .trim()
            .replace(Regex("\\s+"), " ")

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

    // --- raw JSON accessors (independent of the car's codec helpers) ---

    private fun JsonValue.Obj.str(key: String): String? = (this[key] as? JsonValue.Str)?.value

    private fun JsonValue.Obj.lng(key: String): Long? = (this[key] as? JsonValue.Num)?.longValueOrNull()

    private fun JsonValue.Obj.bl(key: String): Boolean? = (this[key] as? JsonValue.Bool)?.value

    private fun JsonValue.Obj.obj(key: String): JsonValue.Obj? = this[key] as? JsonValue.Obj

    private fun JsonValue.Obj.strList(key: String): List<String>? {
        val arr = this[key] as? JsonValue.Arr ?: return null
        return arr.items.mapNotNull { (it as? JsonValue.Str)?.value }
    }

    private fun JsonValue.Obj.arrObjs(key: String): List<JsonValue.Obj> =
        (this[key] as? JsonValue.Arr)?.items?.mapNotNull { it as? JsonValue.Obj } ?: emptyList()

    private fun plain(obj: JsonValue.Obj): ByteArray = StrictJson.writeBytes(obj)

    companion object {
        private const val MAX_OUTSTANDING: Int = 8
        private const val DAY_MS: Long = 86_400_000L
        private const val WINDOW_MAX_MS: Long = 31L * 86_400_000L
        private const val RATE_WINDOW_MS: Long = 600_000L

        private val OP_KEY_VALID = Regex("[A-Za-z0-9._:-]{1,64}")
        private val UNTIL_DATE = Regex("[0-9]{8}")
        private val UNTIL_DATE_TIME = Regex("[0-9]{8}T[0-9]{6}Z")
        private val RRULE_PARTS = setOf("FREQ", "INTERVAL", "BYDAY", "BYMONTHDAY", "COUNT", "UNTIL")
        private val BYDAY_CODES = setOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
        private val CALL_TYPES = setOf("missed", "incoming", "outgoing", "rejected")

        private val KNOWN_OPS: Set<String> = setOf(
            ContractNames.OP_SESSION_HELLO,
            ContractNames.OP_SESSION_STATUS,
            ContractNames.OP_SESSION_PING,
            ContractNames.OP_SESSION_SETTINGS,
            ContractNames.OP_SESSION_UNPAIR,
            ContractNames.OP_MESSAGES_ACTIVE,
            ContractNames.OP_MESSAGES_REPLY,
            ContractNames.OP_MESSAGES_MARK_READ,
            ContractNames.OP_MESSAGES_ROUTES,
            ContractNames.OP_MESSAGES_APPS,
            ContractNames.OP_SMS_SEND,
            ContractNames.OP_CONTACTS_LOOKUP,
            ContractNames.OP_CALENDAR_CALENDARS,
            ContractNames.OP_CALENDAR_EVENTS,
            ContractNames.OP_CALENDAR_EVENT,
            ContractNames.OP_CALENDAR_CREATE,
            ContractNames.OP_CALENDAR_UPDATE,
            ContractNames.OP_CALENDAR_DELETE,
            ContractNames.OP_CALL_LOG_QUERY,
            ContractNames.OP_CALL_CONTROL_ANSWER,
            ContractNames.OP_CALL_CONTROL_DECLINE,
            ContractNames.OP_CALL_CONTROL_HANGUP,
        )

        private val WRITE_OPS: Set<String> = setOf(
            ContractNames.OP_MESSAGES_REPLY,
            ContractNames.OP_SMS_SEND,
            ContractNames.OP_CALENDAR_CREATE,
            ContractNames.OP_CALENDAR_UPDATE,
            ContractNames.OP_CALENDAR_DELETE,
        )

        /** A status whose capabilities are all ready (for sessions that need every operation). */
        fun allReadyStatus(): SessionStatus = Lp14Vectors.vectorStatus().copy(
            capabilities = Lp14Vectors.vectorStatus().capabilities.mapValues {
                CapabilityInfo(it.value.version, CapabilityStatus.READY, it.value.missing)
            },
            setup = SetupFlags(autoStart = true, notificationAccess = true),
        )
    }
}
