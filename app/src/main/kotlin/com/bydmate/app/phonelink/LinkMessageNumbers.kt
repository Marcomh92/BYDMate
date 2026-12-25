package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.MessagesCodecs
import com.bydmate.app.phonelink.protocol.SmsCodecs

/**
 * Message number rules of LP.9 exposed at the phonelink domain level (plan section 4.3.5,
 * IOP-02), so the assistant ports can apply them without importing protocol internals.
 */
object LinkMessageNumbers {

    /**
     * The `numbers` of a `messages.routes` request built from a contact's [numbers] (plan
     * IOP-02): each number's valid `e164` is preferred, else the cleaned `number`; invalid
     * numbers are left out, duplicates are removed and the list is capped by the contract.
     */
    fun routeRequestNumbers(numbers: List<PhoneContactNumber>): List<String> =
        MessagesCodecs.requestNumbers(numbers.map { it.toProtocol() })

    /**
     * The `number` of an `sms.send` request built from a contact's stored [number] and [e164]
     * (plan IOP-02); null when neither is a valid request number.
     */
    fun smsRequestNumber(number: String?, e164: String?): String? =
        SmsCodecs.requestNumber(number, e164)
}
