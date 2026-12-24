package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneNumberKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 contact identity (plan Sections 4.3.5, 4.6.7): numbers dedupe on the contract
 * `e164` when both sides carry one, and a head-unit local Dutch `06...` merges with the
 * phone's `+316...` through the LP.8 last-9-digits rule when only the phone side has `e164`.
 */
class MessageContactsTest {

    private fun localNumber(raw: String, label: String? = "mobile"): SendNumber {
        val entity = Entity.ContactNumber(label = label, number = raw)
        return SendNumber(raw = raw, e164 = null, kind = MessageContacts.kindOf(label), label = label, primary = false, entity = entity)
    }

    private fun phoneNumber(raw: String, e164: String?): SendNumber {
        val entity = Entity.ContactNumber(label = "mobile", number = raw)
        return SendNumber(
            raw = raw,
            e164 = e164,
            kind = PhoneNumberKind.MOBILE,
            label = "mobile",
            primary = true,
            entity = entity,
        )
    }

    @Test
    fun `dutch local 06 number matches the phone e164 form by last nine digits`() {
        val local = localNumber("06-12345678")
        val phone = phoneNumber("+31612345678", "+31612345678")

        assertTrue(
            "06-12345678 and +31612345678 are the same subscriber number",
            MessageContacts.numbersMatch(local, phone),
        )
    }

    @Test
    fun `two different e164 values never match even with the same last nine digits`() {
        // Both e164s end in 612345678: only the both-e164 branch can keep these apart,
        // the last-9 fallback (proven by the Dutch test above) would wrongly merge them.
        val left = phoneNumber("+31612345678", "+31612345678")
        val right = phoneNumber("+491612345678", "+491612345678")

        assertFalse(MessageContacts.numbersMatch(left, right))
    }

    @Test
    fun `identical e164 values match regardless of formatting`() {
        val left = phoneNumber("+31 6 1234 5678", "+31612345678")
        val right = phoneNumber("+31612345678", "+31612345678")

        assertTrue(MessageContacts.numbersMatch(left, right))
    }

    @Test
    fun `combine merges a local contact with the same phone contact into one`() {
        val local = SendContact(
            ref = null,
            name = "Anna de Vries",
            numbers = listOf(localNumber("0612345678")),
            lookupKey = null,
            phoneContact = null,
        )
        val phone = MessageContacts.fromPhone(
            PhoneContact(
                contactId = "phone-1",
                name = "Anna de Vries",
                numbers = listOf(
                    PhoneContactNumber("+31612345678", PhoneNumberKind.MOBILE, primary = true, e164 = "+31612345678"),
                ),
            ),
        )

        val combined = MessageContacts.combine(listOf(local), listOf(phone))

        assertEquals(1, combined.size)
        assertEquals(1, combined.single().numbers.size)
        assertEquals("link:phone-1", combined.single().lookupKey)
    }

    @Test
    fun `combine keeps two different people apart`() {
        val anna = SendContact(null, "Anna", listOf(localNumber("0612345678")), null, null)
        val jan = MessageContacts.fromPhone(
            PhoneContact(
                contactId = "phone-2",
                name = "Jan",
                numbers = listOf(
                    PhoneContactNumber("+31687654321", PhoneNumberKind.MOBILE, primary = true, e164 = "+31687654321"),
                ),
            ),
        )

        val combined = MessageContacts.combine(listOf(anna), listOf(jan))

        assertEquals(2, combined.size)
    }

    @Test
    fun `sms numbers are the mobile numbers only`() {
        val contact = SendContact(
            ref = null,
            name = "Anna",
            numbers = listOf(
                localNumber("+31881234567", label = "work"),
                localNumber("0612345678", label = "mobile"),
            ),
            lookupKey = null,
            phoneContact = null,
        )

        val sms = MessageContacts.smsNumbers(contact)

        assertEquals(listOf("0612345678"), sms.map { it.raw })
    }

    @Test
    fun `a single unlabeled number is usable for sms but a mix is not guessed`() {
        val single = SendContact(null, "Anna", listOf(localNumber("0612345678", label = null)), null, null)
        assertEquals(1, MessageContacts.smsNumbers(single).size)

        val mixed = SendContact(
            ref = null,
            name = "Anna",
            numbers = listOf(
                localNumber("0612345678", label = null),
                localNumber("+31881234567", label = "work"),
            ),
            lookupKey = null,
            phoneContact = null,
        )
        assertTrue(MessageContacts.smsNumbers(mixed).isEmpty())
    }

    @Test
    fun `distinct numbers collapses the dutch pair to a single entry`() {
        val numbers = MessageContacts.distinctNumbers(
            listOf(localNumber("06-12345678"), phoneNumber("+31612345678", "+31612345678")),
        )

        assertEquals(1, numbers.size)
        assertEquals("06-12345678", numbers.single().raw)
    }
}
