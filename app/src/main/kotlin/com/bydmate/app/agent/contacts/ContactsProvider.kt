package com.bydmate.app.agent.contacts

/**
 * On-device phone-book access for the assistant: the pick-list [search] and the rich per-contact
 * [details] used to show a Contact card and call a specific number.
 *
 * Implementations never throw for a denied permission or a provider failure: they return
 * [Result.failure] with a stable reason ([ContactsAccessDenied], a `SecurityException`, for a
 * missing `READ_CONTACTS`), and the tool contributor turns that into an honest `ok=false` result.
 */
interface ContactsProvider {

    /**
     * Finds phone-book entries whose name or number resembles [query].
     *
     * At most [limit] contacts come back, best match first, each carrying the mobile-first,
     * three-number view and the formatted postal address(es) only when addresses were requested.
     * The [Contact.phones] order of a search result is for pick lists only and is NOT the spoken
     * phone index authority: resolve and validate a phone index against [details].
     *
     * @param query a name fragment or a digit fragment of a phone number; blank matches nothing.
     * @param limit upper bound on returned contacts, best match first.
     * @param includeAddresses true when the caller needs postal addresses (address lookup costs one
     *   extra provider query per returned contact, so callers that never read the address leave it
     *   off). Also populates [Contact.addresses] alongside [Contact.address].
     */
    suspend fun search(query: String, limit: Int = 8, includeAddresses: Boolean = false): Result<List<Contact>>

    /**
     * Loads the complete phone-book entry for [contactId].
     *
     * [Contact.phones] carries every stored number in deterministic row id (`_ID` ascending) order
     * (no three-number cap, duplicate digit forms collapsed), each with the provider's type and
     * custom label; this list — and only this list — defines the 1-based spoken phone index
     * ("second number") for the contact. [Contact.addresses] lists every formatted postal address
     * in row id order (with [Contact.address] equal to the first), [Contact.emails] every email
     * address, [Contact.note] the first stored note, and [Contact.photoUri] the contact photo URI
     * when available (thumbnail URI as fallback). Sections without data stay empty/null; an id with
     * no contacts row resolves to `null`.
     *
     * Never throws for a denied permission or a provider failure: returns [Result.failure] with a
     * stable reason (`ContactsAccessDenied` for a missing `READ_CONTACTS`).
     */
    suspend fun details(contactId: Long): Result<Contact?>
}
