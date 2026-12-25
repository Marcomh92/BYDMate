package com.bydmate.app.phonelink.protocol

/** `sms.send` request (write, LP.9). */
data class SmsSendRequest(val opKey: String, val number: String, val text: String)

/** `sms.send` response. */
data class SmsSendResponse(val status: SendStatus, val parts: Int)

/** Codecs for `sms.send` (LP.9). */
object SmsCodecs {

    /**
     * The `number` of an `sms.send` request built from a contact's stored [number] and [e164]
     * (plan IOP-02): the phone's `e164` is preferred when valid, else the cleaned `number`;
     * null when neither is a valid request number.
     */
    fun requestNumber(number: String?, e164: String?): String? = LinkText.requestNumber(number, e164)

    /**
     * Encodes `sms.send` request; validates `op_key`, the LP.8 number rule and the text range, and
     * writes the wire number with Unicode spaces and format/control characters removed (plan IOP-02).
     */
    fun encodeSendRequest(request: SmsSendRequest): JsonValue.Obj {
        val number = validateSendRequest(request)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_NUMBER, number)
            put(ContractNames.F_TEXT, request.text)
        }
    }

    /** Decodes `sms.send` request with the same validation; returns the number as received. */
    fun decodeSendRequest(obj: JsonValue.Obj): SmsSendRequest {
        val request = SmsSendRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            number = obj.requireString(ContractNames.F_NUMBER),
            text = obj.requireString(ContractNames.F_TEXT),
        )
        validateSendRequest(request)
        return request
    }

    /** Validates the request and returns its wire number (plan IOP-02). */
    private fun validateSendRequest(request: SmsSendRequest): String {
        requireValidOpKey(request.opKey)
        val number = LinkText.wireRequestNumber(request.number)
            ?: throw ContractFieldException(ContractNames.F_NUMBER, "number must be + and 3-20 digits after separators are removed")
        requireCodePointRange(request.text, Limits.TEXT_MESSAGE_MIN, Limits.TEXT_MESSAGE_MAX, ContractNames.F_TEXT)
        return number
    }

    /** Encodes `sms.send` response. */
    fun encodeSendResponse(response: SmsSendResponse): JsonValue.Obj = jsonObject {
        put(ContractNames.F_STATUS, requireWire(response.status.wire, ContractNames.F_STATUS))
        put(ContractNames.F_PARTS, response.parts)
    }

    /** Decodes `sms.send` response. */
    fun decodeSendResponse(obj: JsonValue.Obj): SmsSendResponse = SmsSendResponse(
        status = SendStatus.fromWire(obj.requireString(ContractNames.F_STATUS)),
        parts = obj.requireInt(ContractNames.F_PARTS),
    )
}
