package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pick-list label budgets shared by the contacts and call packs: a call label keeps the
 * full number even behind a 40-char name, and every address label ends with the address while
 * fitting the overlay width.
 */
class ContactLabelTest {

    private fun phone(number: String): ContactPhone = ContactPhone(
        number = number,
        normalized = ContactNormalizer.normalizeNumber(number),
        type = Phone.TYPE_MOBILE,
    )

    // The number is the round-trip value the model passes back, so the name is clipped first.
    @Test fun `forty-char name still leaves the full number in a call label`() {
        val number = "+79161234567"
        val label = contactOptionLabel(Contact(1L, "Н".repeat(40), listOf(phone(number))))

        assertTrue("number clipped out of label: $label", label.endsWith(number))
        assertTrue("label over budget: $label", label.length <= CONTACTS_MAX_LABEL)
    }

    // The address *is* the navigation query, so it is clipped last: a fitting address survives
    // in full at the end of the label.
    @Test fun `place labels end with the address and fit the overlay width`() {
        val cases = listOf(
            Contact(1L, "Маша", listOf(phone("+79161234567")), address = "Москва, ул. Ленина, 12"),
            Contact(2L, "Александр Сергеевич Пушкин", listOf(phone("+79161234568")), address = "ул. Пушкина, 1"),
            Contact(3L, "Н".repeat(40), listOf(phone("+79161234569")), address = "ул. Ленина, 12, кв. 34"),
        )
        for (contact in cases) {
            val address = contact.address.orEmpty()
            val label = contactPlaceLabel(contact)

            assertTrue("address clipped out of label: $label", label.endsWith(address))
            assertTrue("label over overlay width: $label", label.length <= PLACE_MAX_LABEL)
        }
    }

    // A 100-char address cannot fit: the label clips the address but stays a real label —
    // non-blank, with the full name budget and the head of the input address.
    @Test fun `an overflowing address is clipped but the label still fits`() {
        val address = "А".repeat(100)
        val contact = Contact(
            id = 1L,
            name = "Н".repeat(40),
            phones = listOf(phone("+79161234567")),
            address = address,
        )
        val label = contactPlaceLabel(contact)

        assertTrue("label over overlay width: $label", label.length <= PLACE_MAX_LABEL)
        assertTrue("label must stay a label: $label", label.isNotBlank())
        val nameHalf = label.substringBefore(", ")
        assertTrue("name clipped below its floor: $label", nameHalf.length >= CONTACTS_MIN_NAME)
        val addressHalf = label.substringAfter(", ")
        assertTrue("address head lost: $label", address.startsWith(addressHalf.dropLast(1)))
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
