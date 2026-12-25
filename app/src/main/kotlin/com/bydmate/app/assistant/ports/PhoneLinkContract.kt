package com.bydmate.app.assistant.ports

/**
 * Port-facing phone-link contract helpers the capabilities use without importing `phonelink`.
 *
 * Each function forwards to the same phonelink rule, so the phone link layer stays the single
 * source of truth for the wire contract and the assistant behaviour is unchanged.
 */
object PhoneLinkContract {

    /** The lookup key of the link contact [contactId] (plan section 4.3.5). */
    fun contactLookupKey(contactId: String): String =
        com.bydmate.app.phonelink.LinkContactKeys.lookupKey(contactId)

    /** The link contact id of [lookupKey], or null when it isn't a link lookup key. */
    fun contactIdOf(lookupKey: String): String? =
        com.bydmate.app.phonelink.LinkContactKeys.contactIdOf(lookupKey)

    /** A new idempotency key for a phone-link write (LP.6). */
    fun newOpKey(): String = com.bydmate.app.phonelink.LinkOpKeys.newOpKey()

    /** The phone's problem hint for [failure], or null when it carries none. */
    fun problemHint(failure: LinkFailure): String? =
        com.bydmate.app.phonelink.LinkErrorMapper.problemHint(failure)

    /**
     * The valid request numbers of a contact's [numbers] for `messages.routes`, cleaned by the
     * LP.8 number rule, distinct and capped by the contract (plan IOP-02).
     */
    fun routeRequestNumbers(numbers: List<PhoneContactNumber>): List<String> =
        com.bydmate.app.phonelink.LinkMessageNumbers.routeRequestNumbers(numbers)

    /** The `sms.send` `number` built from a stored [number] and [e164] (plan IOP-02). */
    fun smsRequestNumber(number: String?, e164: String?): String? =
        com.bydmate.app.phonelink.LinkMessageNumbers.smsRequestNumber(number, e164)
}
