package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SmsCodecs
import com.bydmate.app.phonelink.protocol.SmsSendRequest

/**
 * SMS sending over the phone link (`sms.send`, LP.9; plan section 4.6.7).
 *
 * A write operation: [send] carries the proposal's `op_key` so a retry with the same key never
 * sends a second SMS (LP.6). A response status of `submitted` is the contract's partial result
 * (the text was handed to the radio without confirmation within 15 s) and is reported as sent.
 */
class LinkSmsSource internal constructor(
    private val backend: LinkBackendRouter,
) {
    /**
     * Sends [text] to [number] as an SMS from the phone's default subscription.
     *
     * [number] is sent exactly as stored (LP.8 strips separators on the phone); the car never
     * rewrites it with a country code (ADR-018). Long text is sent multipart by the phone. A
     * replayed response (the phone returned the recorded result of an earlier attempt with
     * [opKey]) carries [LinkResult.Ok.replayed] and [LinkResult.status] is
     * [LinkStatus.ALREADY_DONE].
     */
    suspend fun send(opKey: String, number: String, text: String): LinkResult<PhoneSendStatus> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.SMS_SEND,
            write = true,
            encode = { SmsCodecs.encodeSendRequest(SmsSendRequest(opKey = opKey, number = number, text = text)) },
            decode = { SmsCodecs.decodeSendResponse(it).status.toPhone() },
        )

    companion object {
        const val CAPABILITY = ContractNames.CAP_SMS
    }
}
