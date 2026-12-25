@file:Suppress("TooManyFunctions") // error classification helpers plus the envelope codec of LP.6

package com.bydmate.app.phonelink.protocol

/** A message that breaks the LP.6 envelope rules; the receiver closes without replying. */
class EnvelopeViolationException(message: String) : Exception(message)

/** One decoded LP.6 message envelope (the payload of a secure frame of type `0x01`). */
sealed interface LinkMessage {
    /** A request: `id` from the sender's own 1-based counter, [op], [body]. */
    data class Request(val id: Long, val op: String, val body: JsonValue.Obj) : LinkMessage

    /** A response to the request [id] with [body]. */
    data class Response(val id: Long, val body: JsonValue.Obj) : LinkMessage

    /** An error reply to the request [id]. */
    data class Error(val id: Long, val error: ContractError) : LinkMessage

    /** A push: the phone speaks on its own with [op] and [body]. */
    data class Push(val op: String, val body: JsonValue.Obj) : LinkMessage
}

/**
 * The `error` object of an LP.6 error message.
 *
 * [code] is kept as received up to [Limits.ERROR_CODE_MAX_CHARS] code points (so a peer cannot
 * make callers retain unbounded text); [kind] maps unknown codes to `failed` as LP.6 requires.
 */
data class ContractError(
    val code: String,
    val message: String? = null,
    val detail: JsonValue.Obj? = null,
    val retryAfterMs: Long? = null,
) {
    /** The error code with unknown codes treated as `failed` (LP.6). */
    val kind: ErrorCodeKind get() = ErrorCodeKind.fromWire(code)

    /** `detail.reason` when present and a string. */
    val reason: String? get() = detailString(ContractNames.F_REASON)

    /** `detail.field` when present and a string. */
    val field: String? get() = detailString(ContractNames.F_FIELD)

    /** `detail.missing` as strings; empty when absent. */
    val missing: List<String>
        get() = (detail?.fields?.get(ContractNames.F_MISSING) as? JsonValue.Arr)?.items
            ?.mapNotNull { (it as? JsonValue.Str)?.value }
            ?: emptyList()

    private fun detailString(key: String): String? =
        (detail?.fields?.get(key) as? JsonValue.Str)?.value
}

/** LP.6 error codes; [fromWire] maps anything unknown to [FAILED]. */
enum class ErrorCodeKind(val wire: String) {
    BAD_REQUEST(ContractNames.ERROR_BAD_REQUEST),
    UNKNOWN_OP(ContractNames.ERROR_UNKNOWN_OP),
    UNAVAILABLE(ContractNames.ERROR_UNAVAILABLE),
    PERMISSION_MISSING(ContractNames.ERROR_PERMISSION_MISSING),
    NOT_FOUND(ContractNames.ERROR_NOT_FOUND),
    NOT_ALLOWED(ContractNames.ERROR_NOT_ALLOWED),
    BUSY(ContractNames.ERROR_BUSY),
    FAILED(ContractNames.ERROR_FAILED),
    OUTCOME_UNKNOWN(ContractNames.ERROR_OUTCOME_UNKNOWN),
    INTERNAL(ContractNames.ERROR_INTERNAL),
    ;

    companion object {
        /** The code named [raw]; unknown codes are treated as [FAILED] (LP.6). */
        fun fromWire(raw: String): ErrorCodeKind = entries.firstOrNull { it.wire == raw } ?: FAILED
    }
}

/** LP.9 `not_allowed` reasons (`detail.reason`). */
enum class NotAllowedReason(val wire: String) {
    NO_REPLY_ACTION(ContractNames.REASON_NO_REPLY_ACTION),
    LINK_REJECTED(ContractNames.REASON_LINK_REJECTED),
    RATE_LIMITED(ContractNames.REASON_RATE_LIMITED),
    NO_MARK_READ_ACTION(ContractNames.REASON_NO_MARK_READ_ACTION),
    READ_ONLY_CALENDAR(ContractNames.REASON_READ_ONLY_CALENDAR),
    NOT_ORGANIZER(ContractNames.REASON_NOT_ORGANIZER),
    HAS_ATTENDEES(ContractNames.REASON_HAS_ATTENDEES),
    ;

    companion object {
        /** The reason named [raw], or null when unknown. */
        fun fromWire(raw: String?): NotAllowedReason? = entries.firstOrNull { it.wire == raw }
    }
}

/** LP.9 `unavailable` reasons (`detail.reason`). */
enum class UnavailableReason(val wire: String) {
    NO_SIM(ContractNames.REASON_NO_SIM),
    RADIO_OFF(ContractNames.REASON_RADIO_OFF),
    ;

    companion object {
        /** The reason named [raw], or null when unknown. */
        fun fromWire(raw: String?): UnavailableReason? = entries.firstOrNull { it.wire == raw }
    }
}

/** LP.9 `failed` reasons (`detail.reason`); the calendar edit refusals are plan CAL-17. */
enum class FailedReason(val wire: String) {
    LINK_REJECTED(ContractNames.REASON_LINK_REJECTED),
    RADIO_ERROR(ContractNames.REASON_RADIO_ERROR),
    TIMEOUT(ContractNames.REASON_TIMEOUT),
    SERIES_NOT_SYNCED(ContractNames.REASON_SERIES_NOT_SYNCED),
    SERIES_HAS_EXCEPTIONS(ContractNames.REASON_SERIES_HAS_EXCEPTIONS),
    SERIES_HAS_RDATE(ContractNames.REASON_SERIES_HAS_RDATE),
    CALENDAR_NOT_SYNCED(ContractNames.REASON_CALENDAR_NOT_SYNCED),
    ;

    companion object {
        /** The reason named [raw], or null when unknown. */
        fun fromWire(raw: String?): FailedReason? = entries.firstOrNull { it.wire == raw }
    }
}

/**
 * Encodes and decodes the LP.6 envelope.
 *
 * Decoding enforces every envelope rule the receiver can check on a single message: a valid
 * `kind`, the fields that `kind` requires with their types, an `id` that is an integer from 1 to
 * 2,147,483,647, and an `op` from `[a-z0-9_.]` of at most [Limits.OP_NAME_MAX_CHARS] characters
 * (LP.6 defines the alphabet only; the bound keeps peer text out of unbounded retention). Unknown
 * extra fields are ignored (LP.6 Unknown content). Failing any rule throws
 * [EnvelopeViolationException].
 */
object LinkEnvelope {

    private val OP_NAME = Regex("[a-z0-9_.]+")

    /** Encodes [message] in the contract's field order. */
    fun encode(message: LinkMessage): JsonValue.Obj = when (message) {
        is LinkMessage.Request -> {
            requireValidId(message.id)
            requireOpName(message.op)
            jsonObject {
                put(ContractNames.F_KIND, ContractNames.KIND_REQUEST)
                put(ContractNames.F_ID, message.id)
                put(ContractNames.F_OP, message.op)
                put(ContractNames.F_BODY, message.body)
            }
        }
        is LinkMessage.Response -> {
            requireValidId(message.id)
            jsonObject {
                put(ContractNames.F_KIND, ContractNames.KIND_RESPONSE)
                put(ContractNames.F_ID, message.id)
                put(ContractNames.F_BODY, message.body)
            }
        }
        is LinkMessage.Error -> {
            requireValidId(message.id)
            jsonObject {
                put(ContractNames.F_KIND, ContractNames.KIND_ERROR)
                put(ContractNames.F_ID, message.id)
                put(ContractNames.F_ERROR, encodeError(message.error))
            }
        }
        is LinkMessage.Push -> {
            requireOpName(message.op)
            jsonObject {
                put(ContractNames.F_KIND, ContractNames.KIND_PUSH)
                put(ContractNames.F_OP, message.op)
                put(ContractNames.F_BODY, message.body)
            }
        }
    }

    /** Decodes a parsed JSON object into an LP.6 message; see the class comment for the checks. */
    fun decode(obj: JsonValue.Obj): LinkMessage {
        val kind = try {
            obj.requireString(ContractNames.F_KIND)
        } catch (_: ContractFieldException) {
            throw EnvelopeViolationException("missing or invalid kind")
        }
        return when (kind) {
            ContractNames.KIND_REQUEST -> decodeRequest(obj)
            ContractNames.KIND_RESPONSE -> decodeResponse(obj)
            ContractNames.KIND_ERROR -> decodeErrorEnvelope(obj)
            ContractNames.KIND_PUSH -> decodePush(obj)
            else -> throw EnvelopeViolationException("unknown kind")
        }
    }

    private fun decodeRequest(obj: JsonValue.Obj): LinkMessage.Request {
        val id = requireEnvelopeId(obj)
        val op = requireOp(obj)
        val body = requireBody(obj)
        return LinkMessage.Request(id, op, body)
    }

    private fun decodeResponse(obj: JsonValue.Obj): LinkMessage.Response {
        val id = requireEnvelopeId(obj)
        val body = requireBody(obj)
        return LinkMessage.Response(id, body)
    }

    private fun decodeErrorEnvelope(obj: JsonValue.Obj): LinkMessage.Error {
        val id = requireEnvelopeId(obj)
        val errorObject = try {
            obj.requireObject(ContractNames.F_ERROR)
        } catch (_: ContractFieldException) {
            throw EnvelopeViolationException("missing or invalid error object")
        }
        return LinkMessage.Error(id, decodeError(errorObject))
    }

    private fun decodePush(obj: JsonValue.Obj): LinkMessage.Push {
        val op = requireOp(obj)
        val body = requireBody(obj)
        return LinkMessage.Push(op, body)
    }

    private fun requireEnvelopeId(obj: JsonValue.Obj): Long {
        val id = try {
            obj.requireLong(ContractNames.F_ID)
        } catch (_: ContractFieldException) {
            throw EnvelopeViolationException("missing or invalid id")
        }
        if (id < Limits.ENVELOPE_ID_MIN || id > Limits.ENVELOPE_ID_MAX) {
            throw EnvelopeViolationException("id outside 1..2147483647")
        }
        return id
    }

    private fun requireOp(obj: JsonValue.Obj): String {
        val op = try {
            obj.requireString(ContractNames.F_OP)
        } catch (_: ContractFieldException) {
            throw EnvelopeViolationException("missing or invalid op")
        }
        if (op.length > Limits.OP_NAME_MAX_CHARS || !OP_NAME.matches(op)) {
            throw EnvelopeViolationException("op outside [a-z0-9_.] or too long")
        }
        return op
    }

    private fun requireBody(obj: JsonValue.Obj): JsonValue.Obj = try {
        obj.requireObject(ContractNames.F_BODY)
    } catch (_: ContractFieldException) {
        throw EnvelopeViolationException("missing or invalid body")
    }

    /**
     * Whether a write response body carries `"replayed": true`, which LP.6 adds when the phone
     * returns the recorded body of an earlier attempt with the same `op_key`.
     */
    fun isReplayed(body: JsonValue.Obj): Boolean =
        (body[ContractNames.F_REPLAYED] as? JsonValue.Bool)?.value == true

    /** Encodes an error object: only `code` is required; absent optionals are omitted. */
    fun encodeError(error: ContractError): JsonValue.Obj = jsonObject {
        put(ContractNames.F_CODE, error.code)
        putIfPresent(ContractNames.F_MESSAGE, error.message)
        putIfPresent(ContractNames.F_DETAIL, error.detail)
        putIfPresent(ContractNames.F_RETRY_AFTER_MS, error.retryAfterMs)
    }

    /**
     * Decodes an error object; `code` is required and any wrong-typed optional field is a
     * violation. A `code` longer than [Limits.ERROR_CODE_MAX_CHARS] code points is stored truncated.
     */
    fun decodeError(obj: JsonValue.Obj): ContractError = try {
        ContractError(
            code = LinkText.truncateCodePoints(
                obj.requireString(ContractNames.F_CODE),
                Limits.ERROR_CODE_MAX_CHARS,
            ),
            message = obj.stringOrNull(ContractNames.F_MESSAGE),
            detail = obj.objectOrNull(ContractNames.F_DETAIL),
            retryAfterMs = obj.longOrNull(ContractNames.F_RETRY_AFTER_MS),
        )
    } catch (_: ContractFieldException) {
        throw EnvelopeViolationException("invalid error object")
    }

    private fun requireValidId(id: Long) {
        require(id in Limits.ENVELOPE_ID_MIN..Limits.ENVELOPE_ID_MAX) { "envelope id outside 1..2147483647" }
    }

    private fun requireOpName(op: String) {
        require(op.length <= Limits.OP_NAME_MAX_CHARS && OP_NAME.matches(op)) {
            "op outside [a-z0-9_.] or longer than ${Limits.OP_NAME_MAX_CHARS} characters"
        }
    }
}
