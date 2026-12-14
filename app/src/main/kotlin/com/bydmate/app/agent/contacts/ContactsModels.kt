package com.bydmate.app.agent.contacts

/**
 * One phone number of a contact, as read from the phone book.
 *
 * [number] is the raw display string from the provider ("+375 29 123-45-67"); [normalized] is the
 * digit-canonical form from [ContactNormalizer.normalizeNumber] used for every comparison, so a
 * model-invented formatting can never pass as a different number. [type] is the
 * `ContactsContract` phone type (mobile, home, work, …) and [typeLabel] its custom label, if any.
 */
data class ContactPhone(
    val number: String,
    val normalized: String,
    val type: Int,
    val typeLabel: String? = null,
)

/**
 * One phone-book entry: a display name, up to three numbers (mobile-ish first), and an optional
 * postal address used only by `navigate_to_contact`.
 */
data class Contact(
    val id: Long,
    val name: String,
    val phones: List<ContactPhone>,
    val address: String? = null,
)
