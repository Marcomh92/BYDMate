@file:Suppress("TooManyFunctions") // one codec pair per calls push and call_log/call_control operation (LP.9)

package com.bydmate.app.phonelink.protocol

/** `calls.state.state`: the phone's call state; [OTHER] is any unknown value. */
enum class CallStateKind(val wire: String?) {
    IDLE(ContractNames.CALL_STATE_IDLE),
    RINGING(ContractNames.CALL_STATE_RINGING),
    OFFHOOK(ContractNames.CALL_STATE_OFFHOOK),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): CallStateKind = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** `call_log.query` call type; [OTHER] is any unknown value (a request cannot name it). */
enum class CallLogType(val wire: String?) {
    MISSED(ContractNames.CALL_TYPE_MISSED),
    INCOMING(ContractNames.CALL_TYPE_INCOMING),
    OUTGOING(ContractNames.CALL_TYPE_OUTGOING),
    REJECTED(ContractNames.CALL_TYPE_REJECTED),
    OTHER(null),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): CallLogType = enumOrOther(raw, entries, { it.wire }, OTHER)
    }
}

/** The `calls.state` push body (LP.9). */
data class CallsStatePush(
    val state: CallStateKind,
    val tsMs: Long,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** The `calls.missed` push body (LP.9). */
data class CallsMissedPush(
    val tsMs: Long,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** `call_log.query` request. */
data class CallLogQueryRequest(
    val types: List<CallLogType> = listOf(CallLogType.MISSED),
    val limit: Int = Limits.CALL_LOG_LIMIT_DEFAULT,
    val sinceMs: Long? = null,
)

/** One call of the `call_log.query` response. */
data class CallLogEntry(
    val callId: String,
    val type: CallLogType,
    val tsMs: Long,
    val durationS: Int,
    val isNew: Boolean,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** `call_log.query` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class CallLogQueryResponse(val calls: List<CallLogEntry>, val truncated: Boolean = false)

/** Codecs for the `calls` pushes, `call_log.query` and `call_control.*` (LP.9). */
object CallsCodecs {

    /** Encodes the `calls.state` push body. */
    fun encodeStatePush(push: CallsStatePush): JsonValue.Obj = jsonObject {
        put(ContractNames.F_STATE, requireWire(push.state.wire, ContractNames.F_STATE))
        putIfPresent(ContractNames.F_NUMBER, push.number)
        putIfPresent(ContractNames.F_E164, push.e164)
        putIfPresent(ContractNames.F_NAME, push.name)
        putIfPresent(ContractNames.F_CONTACT_ID, push.contactId)
        put(ContractNames.F_TS_MS, push.tsMs)
    }

    /** Decodes the `calls.state` push body. */
    fun decodeStatePush(obj: JsonValue.Obj): CallsStatePush = CallsStatePush(
        state = CallStateKind.fromWire(obj.requireString(ContractNames.F_STATE)),
        tsMs = obj.requireLong(ContractNames.F_TS_MS),
        number = obj.stringOrNull(ContractNames.F_NUMBER),
        e164 = obj.stringOrNull(ContractNames.F_E164),
        name = obj.stringOrNull(ContractNames.F_NAME),
        contactId = obj.stringOrNull(ContractNames.F_CONTACT_ID),
    )

    /** Encodes the `calls.missed` push body. */
    fun encodeMissedPush(push: CallsMissedPush): JsonValue.Obj = jsonObject {
        putIfPresent(ContractNames.F_NUMBER, push.number)
        putIfPresent(ContractNames.F_E164, push.e164)
        putIfPresent(ContractNames.F_NAME, push.name)
        putIfPresent(ContractNames.F_CONTACT_ID, push.contactId)
        put(ContractNames.F_TS_MS, push.tsMs)
    }

    /** Decodes the `calls.missed` push body. */
    fun decodeMissedPush(obj: JsonValue.Obj): CallsMissedPush = CallsMissedPush(
        tsMs = obj.requireLong(ContractNames.F_TS_MS),
        number = obj.stringOrNull(ContractNames.F_NUMBER),
        e164 = obj.stringOrNull(ContractNames.F_E164),
        name = obj.stringOrNull(ContractNames.F_NAME),
        contactId = obj.stringOrNull(ContractNames.F_CONTACT_ID),
    )

    /** Encodes `call_log.query` request. */
    fun encodeQueryRequest(request: CallLogQueryRequest): JsonValue.Obj {
        validateQueryRequest(request)
        return jsonObject {
            putArray(ContractNames.F_TYPES) { request.types.forEach { add(requireWire(it.wire, ContractNames.F_TYPES)) } }
            put(ContractNames.F_LIMIT, request.limit)
            putIfPresent(ContractNames.F_SINCE_MS, request.sinceMs)
        }
    }

    /** Decodes `call_log.query` request with the same validation. */
    fun decodeQueryRequest(obj: JsonValue.Obj): CallLogQueryRequest {
        val request = CallLogQueryRequest(
            types = obj.stringListOrNull(ContractNames.F_TYPES)?.map { raw ->
                enumStrict(raw, ContractNames.F_TYPES, CallLogType.entries) { it.wire }
            } ?: listOf(CallLogType.MISSED),
            limit = obj.intOrNull(ContractNames.F_LIMIT) ?: Limits.CALL_LOG_LIMIT_DEFAULT,
            sinceMs = obj.longOrNull(ContractNames.F_SINCE_MS),
        )
        validateQueryRequest(request)
        return request
    }

    private fun validateQueryRequest(request: CallLogQueryRequest) {
        request.types.forEach { requireWire(it.wire, ContractNames.F_TYPES) }
        requireRange(request.limit, Limits.CALL_LOG_LIMIT_MIN, Limits.CALL_LOG_LIMIT_MAX, ContractNames.F_LIMIT)
    }

    /** Encodes `call_log.query` response. */
    fun encodeQueryResponse(response: CallLogQueryResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_CALLS, response.calls.map { encodeCall(it) })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `call_log.query` response. */
    fun decodeQueryResponse(obj: JsonValue.Obj): CallLogQueryResponse = CallLogQueryResponse(
        calls = obj.requireObjects(ContractNames.F_CALLS).map { decodeCall(it) },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    private fun encodeCall(call: CallLogEntry): JsonValue.Obj = jsonObject {
        put(ContractNames.F_CALL_ID, call.callId)
        put(ContractNames.F_TYPE, requireWire(call.type.wire, ContractNames.F_TYPE))
        putIfPresent(ContractNames.F_NUMBER, call.number)
        putIfPresent(ContractNames.F_E164, call.e164)
        putIfPresent(ContractNames.F_NAME, call.name)
        putIfPresent(ContractNames.F_CONTACT_ID, call.contactId)
        put(ContractNames.F_TS_MS, call.tsMs)
        put(ContractNames.F_DURATION_S, call.durationS)
        put(ContractNames.F_IS_NEW, call.isNew)
    }

    private fun decodeCall(obj: JsonValue.Obj): CallLogEntry = CallLogEntry(
        callId = obj.requireString(ContractNames.F_CALL_ID),
        type = CallLogType.fromWire(obj.requireString(ContractNames.F_TYPE)),
        tsMs = obj.requireLong(ContractNames.F_TS_MS),
        durationS = obj.requireInt(ContractNames.F_DURATION_S),
        isNew = obj.requireBool(ContractNames.F_IS_NEW),
        number = obj.stringOrNull(ContractNames.F_NUMBER),
        e164 = obj.stringOrNull(ContractNames.F_E164),
        name = obj.stringOrNull(ContractNames.F_NAME),
        contactId = obj.stringOrNull(ContractNames.F_CONTACT_ID),
    )

    /** The empty `{}` request body of `call_control.answer`, `decline` and `hangup`. */
    fun encodeControlRequest(): JsonValue.Obj = JsonValue.Obj(emptyMap())

    /** Returns [obj] unchanged: the request body is empty in version 1 and unknown fields are ignored. */
    fun decodeControlRequest(obj: JsonValue.Obj): JsonValue.Obj = obj

    /** The empty `{}` response body of `call_control.answer`, `decline` and `hangup`. */
    fun encodeControlResponse(): JsonValue.Obj = JsonValue.Obj(emptyMap())

    /** Returns [obj] unchanged: the response body is empty in version 1 and unknown fields are ignored. */
    fun decodeControlResponse(obj: JsonValue.Obj): JsonValue.Obj = obj
}
