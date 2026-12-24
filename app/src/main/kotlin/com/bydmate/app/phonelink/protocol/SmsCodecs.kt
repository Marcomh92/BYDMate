package com.bydmate.app.phonelink.protocol

/** `sms.send` request (write, LP.9). */
data class SmsSendRequest(val opKey: String, val number: String, val text: String)

/** `sms.send` response. */
data class SmsSendResponse(val status: SendStatus, val parts: Int)

/** Codecs for `sms.send` (LP.9). */
object SmsCodecs {

    /** Encodes `sms.send` request; validates `op_key`, the LP.8 number rule and the text range. */
    fun encodeSendRequest(request: SmsSendRequest): JsonValue.Obj {
        validateSendRequest(request)
        return jsonObject {
            put(ContractNames.F_OP_KEY, request.opKey)
            put(ContractNames.F_NUMBER, request.number)
            put(ContractNames.F_TEXT, request.text)
        }
    }

    /** Decodes `sms.send` request with the same validation. */
    fun decodeSendRequest(obj: JsonValue.Obj): SmsSendRequest {
        val request = SmsSendRequest(
            opKey = obj.requireString(ContractNames.F_OP_KEY),
            number = obj.requireString(ContractNames.F_NUMBER),
            text = obj.requireString(ContractNames.F_TEXT),
        )
        validateSendRequest(request)
        return request
    }

    private fun validateSendRequest(request: SmsSendRequest) {
        requireValidOpKey(request.opKey)
        if (LinkText.cleanRequestNumber(request.number) == null) {
            throw ContractFieldException(ContractNames.F_NUMBER, "number must be + and 3-20 digits after separators are removed")
        }
        requireCodePointRange(request.text, Limits.TEXT_MESSAGE_MIN, Limits.TEXT_MESSAGE_MAX, ContractNames.F_TEXT)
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
