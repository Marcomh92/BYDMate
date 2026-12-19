package com.bydmate.app.agent.contacts

/**
 * One phone number of a contact, as read from the phone book.
 *
 * [number] is the raw display string from the provider ("+375 29 123-45-67"); [normalized] is the
 * digit-canonical form from [ContactNormalizer.normalizeNumber] used for every comparison, so a
 * model-invented formatting can never pass as a different number. [type] is the
 * `ContactsContract` phone type (mobile, home, work, …); standard types leave [typeLabel] null, so
 * consumers derive their display label from [type] (as
 * [com.bydmate.app.assistant.services.ContactsService] does for its contact numbers).
 * [typeLabel] holds the stored custom label only: [ContactsProvider.details] trims
 * it to null when blank, while [ContactsProvider.search] passes the provider's stored label as-is.
 */
data class ContactPhone(
    val number: String,
    val normalized: String,
    val type: Int,
    val typeLabel: String? = null,
)

/**
 * One phone-book entry.
 *
 * [phones] ordering depends on the producer: [ContactsProvider.search] returns the mobile-first,
 * three-number view used for pick lists, while [ContactsProvider.details] returns every stored
 * number in deterministic row id (`_ID` ascending) order. The spoken phone index ("second number")
 * is defined ONLY on the [ContactsProvider.details] phone list — 1-based, all numbers, row id
 * order. Callers that resolve, render, or validate a spoken phone index must use
 * `details(contactId)` and must never derive or verify an index from a [ContactsProvider.search]
 * result (its list is prioritized differently and capped at three, so the same index can name a
 * different number).
 *
 * [address] is the first formatted postal address (the value `navigate_to_contact` uses);
 * [addresses] holds every formatted address in row id order, with [address] equal to the first
 * when non-empty. [emails], [note], and [photoUri] (the contact photo URI, falling back to its
 * thumbnail URI) are populated by [ContactsProvider.details] and stay empty/null when the phone
 * book has no such data.
 *
 * Contact data stays on-device (INV-311): never log or trace a `Contact` instance — its generated
 * `toString` includes every rich field.
 */
data class Contact(
    val id: Long,
    val name: String,
    val phones: List<ContactPhone>,
    val address: String? = null,
    val addresses: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val note: String? = null,
    val photoUri: String? = null,
)
