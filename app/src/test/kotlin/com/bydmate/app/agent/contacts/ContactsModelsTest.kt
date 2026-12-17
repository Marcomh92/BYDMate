package com.bydmate.app.agent.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the rich [Contact] model defaults that the Contact card and per-number calling rely on:
 * legacy constructors stay source-compatible with empty/null rich fields, explicit rich values are
 * preserved in provider order, and a phone's custom label defaults to null so consumers derive the
 * display label from its type. Provider-side filling (trimming, dedup, first-address promotion)
 * is pinned in [AndroidContactsProviderTest]; this file only pins the data holders themselves.
 * Logic Verified: rich-field defaults, explicit rich-field preservation/order, phone label default.
 * Bugs Documented: none. Fakes Updated: none. Review Status: self-review (PARALLEL, no run).
 */
class ContactsModelsTest {

    @Test fun `legacy contact constructor defaults rich fields to empty and null`() {
        val contact = Contact(1L, "Маша", listOf(ContactPhone("+79161234567", "+79161234567", Phone.TYPE_MOBILE)))

        assertEquals(emptyList<String>(), contact.addresses)
        assertEquals(emptyList<String>(), contact.emails)
        assertNull(contact.address)
        assertNull(contact.note)
        assertNull(contact.photoUri)
    }

    @Test fun `legacy positional address argument keeps its meaning and leaves addresses empty`() {
        val contact = Contact(1L, "Маша", emptyList(), "Москва, ул. Ленина, 12")

        assertEquals("Москва, ул. Ленина, 12", contact.address)
        // The model does not promote the legacy address into the list; the provider does that
        // when it fills both fields from the same postal query.
        assertTrue(contact.addresses.isEmpty())
        assertTrue(contact.phones.isEmpty())
    }

    @Test fun `explicit rich fields are preserved verbatim in order`() {
        val contact = Contact(
            id = 7L,
            name = "Маша Иванова",
            phones = listOf(
                ContactPhone("+79161234561", "+79161234561", Phone.TYPE_HOME),
                ContactPhone("+79161234562", "+79161234562", Phone.TYPE_MOBILE, "личный"),
            ),
            address = "Москва, ул. Ленина, 12",
            addresses = listOf("Москва, ул. Ленина, 12", "МО, г. Химки"),
            emails = listOf("masha@example.com", "second@example.com"),
            note = "Звонить после 18:00",
            photoUri = "content://com.android.contacts/contacts/7/photo",
        )

        assertEquals(listOf("Москва, ул. Ленина, 12", "МО, г. Химки"), contact.addresses)
        assertEquals(contact.addresses.first(), contact.address)
        assertEquals(listOf("masha@example.com", "second@example.com"), contact.emails)
        assertEquals("Звонить после 18:00", contact.note)
        assertEquals("content://com.android.contacts/contacts/7/photo", contact.photoUri)
        assertEquals(listOf("+79161234561", "+79161234562"), contact.phones.map { it.number })
    }

    // The shape `attachAddresses` produces: copy a search-shaped contact (no addresses) with the
    // first address promoted into `address` and every address into `addresses`, original intact.
    @Test fun `copy attaches addresses like the provider does without mutating the original`() {
        val searched = Contact(1L, "Маша", listOf(ContactPhone("+79161234567", "+79161234567", Phone.TYPE_MOBILE)))
        val addresses = listOf("Москва, ул. Ленина, 12", "МО, г. Химки")

        val attached = searched.copy(address = addresses.first(), addresses = addresses)

        assertEquals("Москва, ул. Ленина, 12", attached.address)
        assertEquals(addresses, attached.addresses)
        assertNull(searched.address)
        assertTrue(searched.addresses.isEmpty())
    }

    @Test fun `phone custom label defaults to null and an explicit label is kept`() {
        val standard = ContactPhone("+79161234567", "+79161234567", Phone.TYPE_MOBILE)
        val custom = ContactPhone("+79161234568", "+79161234568", Phone.TYPE_CUSTOM, "дача")

        assertNull(standard.typeLabel)
        assertEquals("дача", custom.typeLabel)
    }
}
