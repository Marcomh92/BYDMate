package com.bydmate.app.assistant.ports

import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.phonelink.PhoneContactNumber
import com.bydmate.app.phonelink.PhoneNumberKind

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

/**
 * Outcome of a contact search; an empty [ContactSearchOutcome.Matches.matches] list means nothing
 * matched, while [Loading] means the Bluetooth phonebook was still being fetched when the search
 * deadline passed and no other layer matched (D1.4).
 */
sealed interface ContactSearchOutcome {
    data class Matches(
        val matches: List<ContactMatch>,
        val totalFound: Int,
        val backend: String,
    ) : ContactSearchOutcome

    data class Failure(val reason: PortFailure) : ContactSearchOutcome

    /**
     * The search deadline passed while the phone's phonebook was still loading over Bluetooth
     * and no other layer produced a match; the fetch keeps running, so a later lookup can hit.
     */
    data object Loading : ContactSearchOutcome
}

/**
 * Model-facing hint for a [ContactSearchOutcome.Loading] search (D1.4): the driver is told the
 * phonebook is still loading and that asking again shortly works, never that the contact does not
 * exist.
 */
const val CONTACTS_LOADING_HINT: String =
    "The phone's contacts are still loading over Bluetooth. Tell the driver that, and that asking " +
        "again in a few seconds will work. Do not say the contact does not exist."

/**
 * Model-facing hint for a search that failed with [PortFailure.UNAVAILABLE]: no phone could be
 * asked for its contacts, so an unmatched name must not be reported as unknown.
 */
const val CONTACTS_UNAVAILABLE_HINT: String =
    "The phone's contacts aren't available. Tell the driver that, and suggest connecting the phone " +
        "over Bluetooth or linking it in the app. Do not say the contact does not exist."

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

    /**
     * Deadline-aware [search]: [deadlineMs] is an absolute epoch-millisecond instant (compare it
     * with `System.currentTimeMillis()`, like `RouteLauncherPort.postLaunchDeadlineMs`). When the
     * phonebook layer is still loading at that instant and nothing else matched, the result is
     * [ContactSearchOutcome.Loading] instead of an empty match or a framework timeout.
     *
     * The default delegates to [search] for ports without a layered phonebook.
     */
    suspend fun search(query: String, limit: Int, deadlineMs: Long): ContactSearchOutcome =
        search(query, limit)

    /** Fetches the full numbers and addresses of one contact identified by [providerId]. */
    suspend fun details(providerId: String): ContactDetailsOutcome
}

/**
 * One link contact number as the phone stores it (never rewritten, ADR-018), labelled with the
 * stable English name of its [PhoneNumberKind]: `mobile`, `home`, `work`, or no label for other.
 * Numbers without a digit are dropped. The link's `e164` is not kept on the entity: duplicates
 * across sources compare through [messageNumberKey] while the link contact is being resolved.
 */
internal fun linkNumber(number: PhoneContactNumber): Entity.ContactNumber? {
    val raw = number.number.trim()
    if (dialString(raw) == null) return null
    val label = when (number.kind) {
        PhoneNumberKind.MOBILE -> "mobile"
        PhoneNumberKind.HOME -> "home"
        PhoneNumberKind.WORK -> "work"
        PhoneNumberKind.OTHER -> null
    }
    return Entity.ContactNumber(label = label, number = raw)
}

/**
 * Dedupe key for one phone number across contact sources (Section 4.3.5): the contract's `e164`
 * when present, otherwise [ContactNormalizer.normalizeNumber]. A Dutch `06…` and `+316…`
 * therefore match only through the `e164` the phone supplies (BUG-029, open).
 */
fun messageNumberKey(e164: String?, number: String): String =
    e164?.trim()?.takeIf { it.isNotEmpty() } ?: ContactNormalizer.normalizeNumber(number)
