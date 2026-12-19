package com.bydmate.app.assistant.ports

import com.bydmate.app.assistant.entities.Entity

/**
 * One contact match from a search.
 *
 * [providerId] is the device lookup key for a later details call and is never model-facing;
 * [address] is the first formatted postal address when the provider supplies one in search
 * results, so a `multiple` summary can report `has_address` without exposing the address.
 */
data class ContactMatch(
    val providerId: String,
    val name: String,
    val address: String? = null,
)

/**
 * Full details of one contact (INV-311: the data stays on the device).
 *
 * Raw [numbers], [addresses] and [photoUri] never reach the model; the tool layer masks numbers
 * through `ModelViews`. [numbers] is in the provider's details order, which defines the 1-based
 * model index.
 */
data class ContactDetailsRecord(
    val providerId: String,
    val name: String,
    val numbers: List<Entity.ContactNumber> = emptyList(),
    val addresses: List<String> = emptyList(),
    val photoUri: String? = null,
)

/** Outcome of a contact search; an empty [ContactSearchOutcome.Matches.matches] list means nothing matched. */
sealed interface ContactSearchOutcome {
    data class Matches(
        val matches: List<ContactMatch>,
        val totalFound: Int,
        val backend: String,
    ) : ContactSearchOutcome

    data class Failure(val reason: PortFailure) : ContactSearchOutcome
}

/** Outcome of a contact details lookup. */
sealed interface ContactDetailsOutcome {
    data class Found(val contact: ContactDetailsRecord, val backend: String) : ContactDetailsOutcome

    data class Failure(val reason: PortFailure) : ContactDetailsOutcome
}

/**
 * Phone-book lookup over the existing contacts providers (Section 4.7; INV-311).
 *
 * Implementations resolve each number's display label (`mobile`, `work`, ...) and return
 * verified, dialable numbers only. Implemented in P3-U3 by `ContactsService`.
 */
interface ContactsPort {
    /** Searches contacts by [query], returning at most [limit] matches; `PERMISSION_DENIED` without contacts access. */
    suspend fun search(query: String, limit: Int): ContactSearchOutcome

    /** Fetches the full numbers and addresses of one contact identified by [providerId]. */
    suspend fun details(providerId: String): ContactDetailsOutcome
}
