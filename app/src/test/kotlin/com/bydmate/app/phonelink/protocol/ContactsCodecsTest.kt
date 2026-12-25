package com.bydmate.app.phonelink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `contacts.lookup` codec contract (LP.9): exactly one of name/number, the LP.8 number rule, the
 * 80-character name limit and limit 1-10 are validated; response contact numbers keep their type,
 * primary flag and optional e164, unknown number types decode to [ContactNumberType.OTHER] (LP.6),
 * and the truncated flag round-trips only when set in version 1.
 */
class ContactsCodecsTest {

    private fun fieldOf(block: () -> Unit): String {
        try {
            block()
        } catch (e: ContractFieldException) {
            return e.field
        }
        fail("expected ContractFieldException")
        return ""
    }

    @Test
    fun `lookup by name omits number and round-trips`() {
        val request = ContactsLookupRequest(name = "Invented Person", limit = 3)
        val encoded = ContactsCodecs.encodeLookupRequest(request)
        assertEquals(null, encoded.fields[ContractNames.F_NUMBER])
        assertEquals(request, ContactsCodecs.decodeLookupRequest(encoded))
    }

    @Test
    fun `lookup by number omits name and defaults the limit`() {
        val body = jsonObject { put(ContractNames.F_NUMBER, "+31612345678") }
        val decoded = ContactsCodecs.decodeLookupRequest(body)
        assertEquals("+31612345678", decoded.number)
        assertEquals(null, decoded.name)
        assertEquals(Limits.CONTACTS_LOOKUP_LIMIT_DEFAULT, decoded.limit)
    }

    @Test
    fun `both name and number or neither is rejected on field name`() {
        assertEquals(
            ContractNames.F_NAME,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "A", number = "+31612345678")) },
        )
        assertEquals(
            ContractNames.F_NAME,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest()) },
        )
    }

    @Test
    fun `invalid number and out-of-range limit are rejected on their fields`() {
        assertEquals(
            ContractNames.F_NUMBER,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(number = "abc")) },
        )
        assertEquals(
            ContractNames.F_LIMIT,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "A", limit = 0)) },
        )
        assertEquals(
            ContractNames.F_LIMIT,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "A", limit = 11)) },
        )
    }

    @Test
    fun `overlong name is rejected on field name`() {
        assertEquals(
            ContractNames.F_NAME,
            fieldOf { ContactsCodecs.encodeLookupRequest(ContactsLookupRequest(name = "x".repeat(81))) },
        )
    }

    @Test
    fun `lookup response round-trips contacts with and without e164`() {
        val response = ContactsLookupResponse(
            contacts = listOf(
                LinkContact(
                    contactId = "c-1",
                    name = "Invented Person",
                    numbers = listOf(
                        ContactNumber("+31612345678", ContactNumberType.MOBILE, primary = true, e164 = "+31612345678"),
                        ContactNumber("0201234567", ContactNumberType.HOME, primary = false),
                    ),
                ),
            ),
        )
        assertEquals(response, ContactsCodecs.decodeLookupResponse(ContactsCodecs.encodeLookupResponse(response)))
    }

    @Test
    fun `truncated flag is encoded only when true`() {
        val plain = ContactsCodecs.encodeLookupResponse(ContactsLookupResponse(emptyList()))
        assertFalse(plain.fields.containsKey(ContractNames.F_TRUNCATED))

        val truncated = ContactsCodecs.encodeLookupResponse(ContactsLookupResponse(emptyList(), truncated = true))
        assertEquals(JsonValue.Bool(true), truncated.fields[ContractNames.F_TRUNCATED])
        assertTrue(ContactsCodecs.decodeLookupResponse(truncated).truncated)
    }

    @Test
    fun `unknown number type decodes to OTHER`() {
        val body = jsonObject {
            putObjects(
                ContractNames.F_CONTACTS,
                listOf(
                    jsonObject {
                        put(ContractNames.F_CONTACT_ID, "c-9")
                        put(ContractNames.F_NAME, "Invented Future")
                        putObjects(
                            ContractNames.F_NUMBERS,
                            listOf(
                                jsonObject {
                                    put(ContractNames.F_NUMBER, "+31699999999")
                                    put(ContractNames.F_TYPE, "satellite")
                                    put(ContractNames.F_PRIMARY, false)
                                },
                            ),
                        )
                    },
                ),
            )
        }
        val decoded = ContactsCodecs.decodeLookupResponse(body)
        assertEquals(ContactNumberType.OTHER, decoded.contacts.single().numbers.single().type)
    }
}
