package com.bydmate.app.assistant.services

import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.ContactsSearchResult
import com.bydmate.app.agent.contacts.PhonebookUnavailable
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.ContactMatch
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.linkNumber
import com.bydmate.app.phonelink.LinkContactKeys
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.PhoneContact
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * [ContactsPort] over the on-device phone-book provider (Section 4.7; INV-311).
 *
 * Every lookup runs on the device through [ContactsProvider], which layers the standard
 * `ContactsContract` provider, vendor phonebooks and the Bluetooth PBAP fallback behind one
 * call. The service returns dialable numbers only, in the provider's details order, each with its
 * display label from [phoneTypeLabel]: the number is the provider's stored number as read
 * ([ContactPhone.number]), never its matching normal form, so dialing cannot invent or rewrite a
 * country code (D6.2). Names, stored numbers, addresses and photo URIs are handed in full to the
 * tool layer, which masks numbers for the model through `ModelViews`. A missing `READ_CONTACTS`
 * grant maps to [PortFailure.PERMISSION_DENIED], a phonebook no phone delivered
 * ([PhonebookUnavailable]) to [PortFailure.UNAVAILABLE], every other provider failure to
 * [PortFailure.FAILED]; logs carry counts and exception class names only.
 *
 * Link contacts (Section 4.3.5) are routed here by their `link:<contact_id>` lookup key:
 * [details] answers those keys from [LinkContactsSource]'s in-memory lookup results, while all
 * other keys keep the device layers. Link contacts serve the message features only and never
 * join `CompositeContactsProvider`, so calls by name keep today's layers.
 */
@Singleton
class ContactsService @Inject constructor(
    private val provider: ContactsProvider,
) : ContactsPort {

    @Volatile
    private var linkContacts: LinkContactsSource? = null

    /**
     * Attaches the phone link's contact source for `link:` detail lookups (method injection, so
     * direct constructors in existing tests still build without the link).
     */
    @Inject
    fun attachLinkContacts(source: LinkContactsSource) {
        linkContacts = source
    }

    override suspend fun search(query: String, limit: Int): ContactSearchOutcome =
        search(query, limit, Long.MAX_VALUE)

    /**
     * Searches contacts under [deadlineMs] (absolute epoch ms): [ContactSearchOutcome.Loading]
     * passes through unchanged when the phonebook was still loading at the deadline and nothing
     * else matched. A non-positive [limit] still checks permission through the provider; only
     * successful matches become empty for it, while loading passes through either way.
     */
    @Suppress("TooGenericExceptionCaught") // a misbehaving provider must become a typed failure, never crash the tool
    override suspend fun search(query: String, limit: Int, deadlineMs: Long): ContactSearchOutcome {
        val found = try {
            // Addresses cost one provider query per match, but a `multiple` summary reports
            // `has_address` from the search result without a details call per match. The provider
            // checks the contacts permission first, so even a non-positive limit sees a denial.
            provider.searchWithDeadline(
                query,
                limit = limit.coerceAtLeast(1),
                includeAddresses = true,
                deadlineMs = deadlineMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ContactSearchOutcome.Failure(failureOf(SEARCH_FAILURE, error))
        }
        return when (found) {
            is ContactsSearchResult.Matches ->
                if (limit <= 0) {
                    ContactSearchOutcome.Matches(emptyList(), 0, BACKEND)
                } else {
                    matchesOf(found.contacts)
                }
            ContactsSearchResult.Loading -> ContactSearchOutcome.Loading
            is ContactsSearchResult.Failure ->
                ContactSearchOutcome.Failure(failureOf(SEARCH_FAILURE, found.error))
        }
    }

    @Suppress("TooGenericExceptionCaught") // a misbehaving provider must become a typed failure, never crash the tool
    override suspend fun details(providerId: String): ContactDetailsOutcome {
        val key = providerId.trim()
        if (LinkContactKeys.isLinkKey(key)) return linkDetails(key)
        val contactId = key.toLongOrNull()
            ?: return ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        val loaded = try {
            provider.details(contactId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ContactDetailsOutcome.Failure(failureOf(DETAILS_FAILURE, error))
        }
        return loaded.fold(
            onSuccess = { contact -> foundDetails(contact) },
            onFailure = { error -> ContactDetailsOutcome.Failure(failureOf(DETAILS_FAILURE, error)) },
        )
    }

    /**
     * Answers a `link:<contact_id>` key from the in-memory lookup results of [LinkContactsSource]
     * (the link has no lookup-by-id operation). Unknown, expired or cleared contacts are
     * [PortFailure.NOT_FOUND]; a link contact never carries postal addresses (LP.9).
     */
    private fun linkDetails(key: String): ContactDetailsOutcome {
        val contactId = LinkContactKeys.contactIdOf(key)
            ?: return ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        val contact = linkContacts?.rememberedContact(contactId)
            ?: return ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        val record = ContactDetailsRecord(
            providerId = key,
            name = contact.name,
            numbers = contact.numbers.mapNotNull(::linkNumber),
            addresses = emptyList(),
            photoUri = null,
        )
        return ContactDetailsOutcome.Found(record, LINK_BACKEND)
    }

    /**
     * Maps provider search rows in rank order. [ContactSearchOutcome.Matches.totalFound] is the
     * provider-returned row count, capped at the requested limit (a floor for the true total).
     */
    private fun matchesOf(contacts: List<Contact>): ContactSearchOutcome.Matches {
        val matches = contacts.map { contact ->
            ContactMatch(
                providerId = contact.id.toString(),
                name = contact.name,
                address = contactAddresses(contact).firstOrNull(),
            )
        }
        Log.i(TAG, "contact search matched=${matches.size}")
        return ContactSearchOutcome.Matches(matches, contacts.size, BACKEND)
    }

    private fun foundDetails(contact: Contact?): ContactDetailsOutcome =
        if (contact == null) {
            ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        } else {
            ContactDetailsOutcome.Found(contactRecord(contact), BACKEND)
        }

    /**
     * Logs [error] by class name only and maps it to a [PortFailure]: a denied `READ_CONTACTS`
     * grant surfaces as a `SecurityException` (the provider's `ContactsAccessDenied` reason).
     */
    private fun failureOf(label: String, error: Throwable): PortFailure {
        Log.w(TAG, "$label failed: ${error.javaClass.simpleName}")
        return when (error) {
            is SecurityException -> PortFailure.PERMISSION_DENIED
            is PhonebookUnavailable -> PortFailure.UNAVAILABLE
            else -> PortFailure.FAILED
        }
    }

    internal companion object {
        /** Provenance backend for contacts read from the device phone book. */
        const val BACKEND: String = "device_contacts"

        /** Provenance backend for a contact remembered from a phone link lookup. */
        const val LINK_BACKEND: String = "link_contacts"

        private const val TAG = "ContactsService"
        private const val SEARCH_FAILURE = "contact search"
        private const val DETAILS_FAILURE = "contact details"
    }
}

// Detail mapping is file-level so the service class stays under detekt's function budget.
private fun contactRecord(contact: Contact): ContactDetailsRecord = ContactDetailsRecord(
    providerId = contact.id.toString(),
    name = contact.name,
    numbers = contact.phones.mapNotNull(::verifiedNumber),
    addresses = contactAddresses(contact),
    photoUri = contact.photoUri?.takeIf { it.isNotBlank() },
)

/**
 * One dialable stored number as the provider stored it: the raw [ContactPhone.number] trimmed,
 * kept unchanged so dialing applies the dial rule once (`PhoneNumbers.dialString`) and never a
 * rewritten country code (D6.2). Rows whose stored number has no digit are dropped so they can
 * never be called.
 */
private fun verifiedNumber(phone: ContactPhone): Entity.ContactNumber? {
    val raw = phone.number.trim()
    if (dialString(raw) == null) return null
    return Entity.ContactNumber(label = phoneTypeLabel(phone), number = raw)
}

private fun contactAddresses(contact: Contact): List<String> {
    val addresses = contact.addresses.map { it.trim() }.filter { it.isNotEmpty() }
    if (addresses.isNotEmpty()) return addresses
    return listOfNotNull(contact.address?.trim()?.takeIf { it.isNotEmpty() })
}

/**
 * Model-facing display label of [phone]: the stable English name of the stored provider type
 * (`mobile`, `home`, `work`, `main`) or the stored custom label for `TYPE_CUSTOM`; null when
 * the type has no label (other types, or a blank custom label).
 */
internal fun phoneTypeLabel(phone: ContactPhone): String? = when (phone.type) {
    Phone.TYPE_MOBILE -> "mobile"
    Phone.TYPE_HOME -> "home"
    Phone.TYPE_WORK -> "work"
    Phone.TYPE_MAIN -> "main"
    Phone.TYPE_CUSTOM -> phone.typeLabel?.trim()?.takeIf { it.isNotEmpty() }
    else -> null
}
