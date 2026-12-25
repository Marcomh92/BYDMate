package com.bydmate.app.phonelink

import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.phonelink.protocol.ContactsCodecs
import com.bydmate.app.phonelink.protocol.ContactsLookupRequest
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.phonelink.protocol.Limits
import com.bydmate.app.phonelink.protocol.Operation
import java.util.concurrent.ConcurrentHashMap

/**
 * Contact lookups over the phone link (`contacts.lookup`, LP.9; plan section 4.3.5).
 *
 * Link contacts serve the message features; their lookup key is `link:<contact_id>`
 * ([LinkContactKeys]). The link never returns postal addresses. A contact seen in a lookup is
 * remembered in memory (phone content, cleared per AV-16) so a `link:` detail lookup can be
 * answered without another request.
 */
class LinkContactsSource internal constructor(
    private val backend: LinkBackendRouter,
    private val contentGate: LinkContentGate,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : LinkContentHolder {

    private data class Remembered(val contact: PhoneContact, val receivedAtMs: Long)

    private val remembered = ConcurrentHashMap<String, Remembered>()

    init {
        contentGate.register(this)
        // The held contacts serve messages and calls, so switching either off drops them (D-1).
        // The gate takes one kind per holder, hence one delegate for each.
        listOf(PhoneContentKind.MESSAGES, PhoneContentKind.CALLS).forEach { kind ->
            contentGate.register(
                object : LinkContentHolder {
                    override fun clearLinkContent() = remembered.clear()
                },
                kind,
            )
        }
    }

    /** Contacts whose name matches [name], best match first (`contacts.lookup` by name). */
    suspend fun lookupByName(name: String, limit: Int = Limits.CONTACTS_LOOKUP_LIMIT_DEFAULT): LinkResult<List<PhoneContact>> =
        lookup(ContactsLookupRequest(name = name, limit = limit))

    /** Contacts whose number matches [number] (LP.8 number matching). */
    suspend fun lookupByNumber(number: String, limit: Int = Limits.CONTACTS_LOOKUP_LIMIT_DEFAULT): LinkResult<List<PhoneContact>> =
        lookup(ContactsLookupRequest(number = number, limit = limit))

    /**
     * A contact returned by an earlier lookup, or null when it isn't in memory.
     *
     * There is no contract operation that looks a contact up by id; callers use this for the
     * `link:<contact_id>` keys they already hold.
     */
    fun rememberedContact(contactId: String): PhoneContact? = remembered[contactId]?.contact

    override fun clearLinkContent() {
        remembered.clear()
    }

    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        remembered.entries.removeIf { (_, value) -> nowWallMs - value.receivedAtMs > maxAgeMs }
    }

    private suspend fun lookup(request: ContactsLookupRequest): LinkResult<List<PhoneContact>> =
        backend.encodeExecute(
            capability = CAPABILITY,
            op = Operation.CONTACTS_LOOKUP,
            write = false,
            encode = { ContactsCodecs.encodeLookupRequest(request) },
            decode = { body ->
                val contacts = ContactsCodecs.decodeLookupResponse(body).contacts.map { it.toPhone() }
                val now = wallClock()
                contacts.forEach { contact -> remembered[contact.contactId] = Remembered(contact, now) }
                contacts
            },
        )

    companion object {
        const val CAPABILITY = ContractNames.CAP_CONTACTS
    }
}
