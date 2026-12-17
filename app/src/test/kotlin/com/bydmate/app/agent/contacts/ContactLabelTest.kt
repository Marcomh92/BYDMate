package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the pick-list label contract shared by the contacts and call packs: labels carry the
 * full name, the full number, and the full address — never shortened — so the round-trip value
 * the model passes back (the number for a call, the address for navigation) survives intact.
 */
class ContactLabelTest {

    private fun phone(number: String): ContactPhone = ContactPhone(
        number = number,
        normalized = ContactNormalizer.normalizeNumber(number),
        type = Phone.TYPE_MOBILE,
    )

    @Test fun `a long name still leaves the full number in a call label`() {
        val name = "Н".repeat(120)
        val number = "+791612345678901234567890"
        val label = contactOptionLabel(Contact(1L, name, listOf(phone(number))))

        assertEquals("$name, $number", label)
    }

    @Test fun `a long number survives in full behind a short name`() {
        val number = "+7" + "916".repeat(20)
        val label = contactOptionLabel(Contact(1L, "Маша", listOf(phone(number))))

        assertEquals("Маша, $number", label)
    }

    @Test fun `place labels end with the full address`() {
        val cases = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234567")), address = "Москва, ул. Ленина, 12"),
            Contact(2L, "Александр Сергеевич Пушкин", listOf(phone("+79161234568")), address = "ул. Пушкина, 1"),
            Contact(3L, "Н".repeat(40), listOf(phone("+79161234569")), address = "ул. Ленина, 12, кв. 34"),
        )
        for (contact in cases) {
            assertEquals("${contact.name}, ${contact.address}", contactPlaceLabel(contact))
        }
    }

    @Test fun `an overflowing address is preserved in full in the label`() {
        val name = "Н".repeat(40)
        val address = "А".repeat(100)
        val contact = Contact(
            id = 1L,
            name = name,
            phones = listOf(phone("+79161234567")),
            address = address,
        )

        assertEquals("$name, $address", contactPlaceLabel(contact))
    }

    @Test fun `a long failure message is preserved in full`() {
        val message = "M".repeat(200)

        val json = JSONObject(contactFailure("search_failed", message))

        assertFalse(json.getBoolean("ok"))
        assertEquals("search_failed", json.getString("status"))
        assertEquals(message, json.getString("message"))
    }

    @Test fun `a call label without a phone is just the name`() {
        assertEquals("Маша", contactOptionLabel(Contact(1L, "Маша", emptyList())))
    }

    @Test fun `phone type line maps the provider types`() {
        fun typedPhone(number: String, type: Int): ContactPhone = ContactPhone(
            number = number,
            normalized = ContactNormalizer.normalizeNumber(number),
            type = type,
        )
        assertEquals("мобильный", phoneTypeLabel(typedPhone("+79161234561", Phone.TYPE_MOBILE)))
        assertEquals("домашний", phoneTypeLabel(typedPhone("+79161234562", Phone.TYPE_HOME)))
        assertEquals("рабочий", phoneTypeLabel(typedPhone("+79161234563", Phone.TYPE_WORK)))
        assertEquals("основной", phoneTypeLabel(typedPhone("+79161234564", Phone.TYPE_MAIN)))
        assertEquals(
            "дача",
            phoneTypeLabel(
                ContactPhone("+79161234565", "+79161234565", Phone.TYPE_CUSTOM, "дача"),
            ),
        )
        assertNull(phoneTypeLabel(ContactPhone("+79161234566", "+79161234566", Phone.TYPE_CUSTOM, "  ")))
        assertNull(phoneTypeLabel(ContactPhone("+79161234567", "+79161234567", 999)))
    }
}
