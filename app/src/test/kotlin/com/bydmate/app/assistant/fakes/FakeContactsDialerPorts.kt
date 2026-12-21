package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.ContactMatch
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.PortFailure
import kotlinx.coroutines.delay

/**
 * Deterministic [ContactsPort] over [Section5Fixtures.contacts].
 *
 * Search matches every query token against the contact name, so "Jan" finds the three Jans
 * and "Anna" finds Anna de Vries. Details are keyed by the provider id handed out at search.
 */
class FakeContactsPort(
    var contacts: List<ContactDetailsRecord> = Section5Fixtures.contacts,
) : ContactsPort {

    var failure: PortFailure? = null
    var detailsFailure: PortFailure? = null
    var searchDelayMs: Long = 0L
    var detailsDelayMs: Long = 0L

    /** When true, every search reports the phonebook still loading (D1.4) instead of matching. */
    var loading: Boolean = false

    val searchQueries: MutableList<Pair<String, Int>> = mutableListOf()

    /** Epoch-ms deadlines handed to the deadline-aware search, in call order (D1.2). */
    val searchDeadlines: MutableList<Long> = mutableListOf()
    val detailsRequests: MutableList<String> = mutableListOf()

    override suspend fun search(query: String, limit: Int): ContactSearchOutcome =
        search(query, limit, Long.MAX_VALUE)

    override suspend fun search(
        query: String,
        limit: Int,
        deadlineMs: Long,
    ): ContactSearchOutcome {
        searchQueries += query to limit
        searchDeadlines += deadlineMs
        if (searchDelayMs > 0) delay(searchDelayMs)
        if (loading) return ContactSearchOutcome.Loading
        failure?.let { return ContactSearchOutcome.Failure(it) }
        val matched = contacts.filter { matchesAllTokens(it.name, query) }
        return ContactSearchOutcome.Matches(
            matches = matched.take(limit.coerceAtLeast(0)).map { contact ->
                ContactMatch(
                    providerId = contact.providerId,
                    name = contact.name,
                    address = contact.addresses.firstOrNull(),
                )
            },
            totalFound = matched.size,
            backend = BACKEND,
        )
    }

    override suspend fun details(providerId: String): ContactDetailsOutcome {
        detailsRequests += providerId
        if (detailsDelayMs > 0) delay(detailsDelayMs)
        detailsFailure?.let { return ContactDetailsOutcome.Failure(it) }
        val contact = contacts.firstOrNull { it.providerId == providerId }
            ?: return ContactDetailsOutcome.Failure(PortFailure.NOT_FOUND)
        return ContactDetailsOutcome.Found(contact, BACKEND)
    }

    companion object {
        const val BACKEND: String = "fake-contacts"
    }
}

/**
 * Recording [DialerPort]: preflight answers [preflightResult] and never dials; [dial]
 * records the number and reports the outcome the preflight implies, like the real starters.
 */
class FakeDialerPort : DialerPort {

    var preflightResult: DialPreflight = DialPreflight.DirectCall

    /** Numbers passed to [preflight], in call order. */
    val preflightedNumbers: MutableList<String> = mutableListOf()

    /** Numbers passed to [dial], in call order. The `call` tool itself must never add here. */
    val dialedNumbers: MutableList<String> = mutableListOf()

    override suspend fun preflight(number: String): DialPreflight {
        preflightedNumbers += number
        return preflightResult
    }

    override suspend fun dial(number: String): DialOutcome {
        dialedNumbers += number
        return when (preflightResult) {
            DialPreflight.DirectCall -> DialOutcome.CallPlaced
            DialPreflight.DialScreenOnly -> DialOutcome.DialOpened
            DialPreflight.PermissionDenied -> DialOutcome.PermissionDenied
            DialPreflight.Failed -> DialOutcome.Failed
        }
    }
}
