@file:Suppress("TooManyFunctions") // contact, number and lookup codecs of the contacts capability (LP.9)

package com.bydmate.app.phonelink.protocol

/**
 * Contact number type of `contacts.lookup` and event contacts; `other` is both a defined value
 * and the fallback for unknown values (LP.6 Unknown content).
 */
enum class ContactNumberType(val wire: String) {
    MOBILE(ContractNames.NUMBER_TYPE_MOBILE),
    HOME(ContractNames.NUMBER_TYPE_HOME),
    WORK(ContractNames.NUMBER_TYPE_WORK),
    OTHER(ContractNames.NUMBER_TYPE_OTHER),
    ;

    companion object {
        /** Maps a wire value, unknown values to [OTHER]. */
        fun fromWire(raw: String): ContactNumberType = entries.firstOrNull { it.wire == raw } ?: OTHER
    }
}

/** A phone number of a contact or attendee. */
data class ContactNumber(
    val number: String,
    val type: ContactNumberType,
    val primary: Boolean,
    val e164: String? = null,
)

/** A contact with at least one phone number; also the `contact` of an attendee. */
data class LinkContact(
    val contactId: String,
    val name: String,
    val numbers: List<ContactNumber>,
)

/** `contacts.lookup` request; exactly one of [name] and [number] is present. */
data class ContactsLookupRequest(
    val name: String? = null,
    val number: String? = null,
    val limit: Int = Limits.CONTACTS_LOOKUP_LIMIT_DEFAULT,
)

/** `contacts.lookup` response; [truncated] is true when the phone shortened the list (LP.6 Size). */
data class ContactsLookupResponse(val contacts: List<LinkContact>, val truncated: Boolean = false)

/** Codecs for `contacts.lookup` and the shared contact-number shapes (LP.9). */
object ContactsCodecs {

    /** Encodes `contacts.lookup` request. */
    fun encodeLookupRequest(request: ContactsLookupRequest): JsonValue.Obj {
        validateLookupRequest(request)
        return jsonObject {
            putIfPresent(ContractNames.F_NAME, request.name)
            putIfPresent(ContractNames.F_NUMBER, request.number)
            put(ContractNames.F_LIMIT, request.limit)
        }
    }

    /** Decodes `contacts.lookup` request. */
    fun decodeLookupRequest(obj: JsonValue.Obj): ContactsLookupRequest {
        val request = ContactsLookupRequest(
            name = obj.stringOrNull(ContractNames.F_NAME),
            number = obj.stringOrNull(ContractNames.F_NUMBER),
            limit = obj.intOrNull(ContractNames.F_LIMIT) ?: Limits.CONTACTS_LOOKUP_LIMIT_DEFAULT,
        )
        validateLookupRequest(request)
        return request
    }

    private fun validateLookupRequest(request: ContactsLookupRequest) {
        if ((request.name == null) == (request.number == null)) {
            throw ContractFieldException(ContractNames.F_NAME, "exactly one of name and number is required")
        }
        request.name?.let { requireMaxCodePoints(it, Limits.TEXT_NAME_MAX, ContractNames.F_NAME) }
        request.number?.let {
            if (LinkText.cleanRequestNumber(it) == null) {
                throw ContractFieldException(ContractNames.F_NUMBER, "number must be + and 3-20 digits after separators are removed")
            }
        }
        requireRange(request.limit, Limits.CONTACTS_LOOKUP_LIMIT_MIN, Limits.CONTACTS_LOOKUP_LIMIT_MAX, ContractNames.F_LIMIT)
    }

    /** Encodes `contacts.lookup` response. */
    fun encodeLookupResponse(response: ContactsLookupResponse): JsonValue.Obj = jsonObject {
        putObjects(ContractNames.F_CONTACTS, response.contacts.map { encodeContact(it) })
        if (response.truncated) put(ContractNames.F_TRUNCATED, true)
    }

    /** Decodes `contacts.lookup` response. */
    fun decodeLookupResponse(obj: JsonValue.Obj): ContactsLookupResponse = ContactsLookupResponse(
        contacts = obj.requireObjects(ContractNames.F_CONTACTS).map { decodeContact(it) },
        truncated = obj.boolOrNull(ContractNames.F_TRUNCATED) ?: false,
    )

    /** Encodes a contact object (`contact_id`, `name`, `numbers`). */
    fun encodeContact(contact: LinkContact): JsonValue.Obj = jsonObject {
        put(ContractNames.F_CONTACT_ID, contact.contactId)
        put(ContractNames.F_NAME, contact.name)
        putObjects(ContractNames.F_NUMBERS, contact.numbers.map { encodeNumber(it) })
    }

    /** Decodes a contact object. */
    fun decodeContact(obj: JsonValue.Obj): LinkContact = LinkContact(
        contactId = obj.requireString(ContractNames.F_CONTACT_ID),
        name = obj.requireString(ContractNames.F_NAME),
        numbers = obj.requireObjects(ContractNames.F_NUMBERS).map { decodeNumber(it) },
    )

    /** Encodes a number object (`number`, `e164`, `type`, `primary`). */
    fun encodeNumber(number: ContactNumber): JsonValue.Obj = jsonObject {
        put(ContractNames.F_NUMBER, number.number)
        putIfPresent(ContractNames.F_E164, number.e164)
        put(ContractNames.F_TYPE, number.type.wire)
        put(ContractNames.F_PRIMARY, number.primary)
    }

    /** Decodes a number object. */
    fun decodeNumber(obj: JsonValue.Obj): ContactNumber = ContactNumber(
        number = obj.requireString(ContractNames.F_NUMBER),
        type = ContactNumberType.fromWire(obj.requireString(ContractNames.F_TYPE)),
        primary = obj.requireBool(ContractNames.F_PRIMARY),
        e164 = obj.stringOrNull(ContractNames.F_E164),
    )
}
