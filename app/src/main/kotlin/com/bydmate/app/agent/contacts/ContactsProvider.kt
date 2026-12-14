package com.bydmate.app.agent.contacts

/**
 * Reads phone-book entries whose name or number resembles [query].
 *
 * Implementations never throw for a denied permission or a provider failure: they return
 * [Result.failure] with a stable reason (`SecurityException` for a missing `READ_CONTACTS`), and
 * the tool contributor turns that into an honest `ok=false` result. At most [limit] contacts come
 * back, best match first.
 */
interface ContactsProvider {

    /**
     * Finds contacts matching [query].
     *
     * @param query a name fragment or a digit fragment of a phone number; blank matches nothing.
     * @param limit upper bound on returned contacts, best match first.
     * @param includeAddresses true when the caller needs postal addresses (address lookup costs one
     *   extra provider query per returned contact, so callers that never read the address leave it
     *   off).
     */
    suspend fun search(query: String, limit: Int = 8, includeAddresses: Boolean = false): Result<List<Contact>>
}
