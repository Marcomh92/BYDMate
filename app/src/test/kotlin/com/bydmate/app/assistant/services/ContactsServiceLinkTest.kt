package com.bydmate.app.assistant.services

import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.PhoneContact
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneNumberKind
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11-T1 contact identity (plan Section 4.3.5): `link:<contact_id>` lookup keys are answered
 * from [LinkContactsSource]'s remembered phone contacts without touching the device
 * phone-book provider; every other key keeps the device layers.
 */
class ContactsServiceLinkTest {

    private class CountingProvider(
        var detailContact: Contact? = null,
    ) : ContactsProvider {
        var detailsCalls = 0
        var searchCalls = 0

        override suspend fun search(
            query: String,
            limit: Int,
            includeAddresses: Boolean,
        ): Result<List<Contact>> {
            searchCalls++
            return Result.success(emptyList())
        }

        override suspend fun details(contactId: Long): Result<Contact?> {
            detailsCalls++
            return Result.success(detailContact)
        }
    }

    private fun linkContact(): PhoneContact = PhoneContact(
        contactId = "abc-123",
        name = "Anna de Vries",
        numbers = listOf(
            PhoneContactNumber("+31612345678", PhoneNumberKind.MOBILE, primary = true, e164 = "+31612345678"),
            PhoneContactNumber("+31201234567", PhoneNumberKind.HOME, primary = false),
        ),
    )

    private fun service(provider: CountingProvider, remembered: PhoneContact?): ContactsService {
        val link = mockk<LinkContactsSource>()
        every { link.rememberedContact(any()) } returns remembered
        return ContactsService(provider).also { it.attachLinkContacts(link) }
    }

    @Test
    fun `link key is answered from the phone link source only`() = runTest {
        val provider = CountingProvider()
        val service = service(provider, linkContact())

        val outcome = service.details("link:abc-123")

        assertTrue(outcome is ContactDetailsOutcome.Found)
        val found = outcome as ContactDetailsOutcome.Found
        assertEquals("link_contacts", found.backend)
        assertEquals("link:abc-123", found.contact.providerId)
        assertEquals("Anna de Vries", found.contact.name)
        assertEquals(
            listOf("mobile" to "+31612345678", "home" to "+31201234567"),
            found.contact.numbers.map { it.label to it.number },
        )
        assertTrue("link contacts never carry postal addresses", found.contact.addresses.isEmpty())
        assertEquals("the device provider must not be consulted for a link key", 0, provider.detailsCalls)
    }

    @Test
    fun `forgotten link contact is not found and never falls back to the device provider`() = runTest {
        val provider = CountingProvider()
        val service = service(provider, remembered = null)

        val outcome = service.details("link:gone")

        assertEquals(ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND), outcome)
        assertEquals(0, provider.detailsCalls)
    }

    @Test
    fun `bare link prefix is not a link key and does not reach the provider`() = runTest {
        val provider = CountingProvider()
        val service = service(provider, linkContact())

        val outcome = service.details("link:")

        assertEquals(ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND), outcome)
        assertEquals(0, provider.detailsCalls)
    }

    @Test
    fun `numeric key still goes to the device provider`() = runTest {
        val stored = Contact(
            id = 42L,
            name = "Jan Jansen",
            phones = listOf(ContactPhone(number = "0612345678", normalized = "0612345678", type = 2)),
        )
        val provider = CountingProvider(detailContact = stored)
        val service = service(provider, remembered = null)

        val outcome = service.details("42")

        assertTrue(outcome is ContactDetailsOutcome.Found)
        assertEquals("device_contacts", (outcome as ContactDetailsOutcome.Found).backend)
        assertEquals(1, provider.detailsCalls)
    }

    @Test
    fun `non numeric non link key is not found without a provider call`() = runTest {
        val provider = CountingProvider()
        val service = service(provider, remembered = null)

        val outcome = service.details("not-a-key")

        assertEquals(ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND), outcome)
        assertEquals(0, provider.detailsCalls)
    }
}
