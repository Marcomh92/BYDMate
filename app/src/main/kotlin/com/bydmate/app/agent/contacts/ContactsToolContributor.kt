package com.bydmate.app.agent.contacts

import android.util.Log
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceSessionManager
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phone-book tools: `search_contacts` and `navigate_to_contact`.
 *
 * Read-only lookups — nothing here writes to the car. A single match returns the number directly;
 * two or more matches always go through [ChoiceSessionManager] (kind `"contact"`, or
 * `"contact_place"` for an address lookup) because the pick comes back only as a label: a call
 * label carries `"<name>, <number>"` so the number survives the round trip, and an address label
 * carries `"<name>, <address>"` so the model can pass it straight to `navigation_start`. Names,
 * numbers, and addresses are returned in full; the only limit is the choice overlay's option
 * count. A denied permission, an empty book, or a contact without an address is an honest
 * `ok=false`, never a silent no-op. Hidden from automation turns: a pick list with no driver in
 * front of it would leak into the next real conversation. Its own logs carry counts and kinds
 * only; the agent trace redacts contact args and results.
 */
@Singleton
class ContactsToolContributor @Inject constructor(
    private val provider: ContactsProvider,
    private val aliases: DriverMemoryAliasResolver,
    private val choices: ChoiceSessionManager,
) : AgentToolContributor {

    override val key: String = "contacts"

    override val offeredInAutomation: Boolean = false

    override fun schemas(): List<JSONObject> = listOf(searchContactsSchema(), navigateToContactSchema())

    override fun supports(name: String): Boolean = name == TOOL_SEARCH || name == TOOL_NAVIGATE

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_SEARCH -> search(args)
        TOOL_NAVIGATE -> navigateToContact(args)
        else -> null
    }

    private suspend fun search(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return contactFailure("missing_query", "I did not hear a name — repeat who we are calling.")
        return when (val result = lookup(query, includeAddresses = false)) {
            is Lookup.Failed -> result.json
            is Lookup.Found -> {
                val contacts = result.contacts
                when {
                    contacts.isEmpty() -> contactFailure("not_found", "There is no such contact in the phone book.")
                    contacts.size == 1 -> single(contacts.first())
                    else -> present(contacts, CHOICE_KIND)
                }
            }
        }
    }

    private suspend fun navigateToContact(args: JSONObject): String {
        val query = args.optString("query").trim()
        if (query.isEmpty()) return contactFailure("missing_query", "I did not hear a name — repeat who we are going to.")
        return when (val result = lookup(query, includeAddresses = true)) {
            is Lookup.Failed -> result.json
            is Lookup.Found -> {
                val withAddress = result.contacts.filter { !it.address.isNullOrBlank() }
                when {
                    result.contacts.isEmpty() -> contactFailure("not_found", "There is no such contact in the phone book.")
                    withAddress.size == 1 && result.contacts.size == 1 -> destination(withAddress.first())
                    withAddress.isEmpty() ->
                        contactFailure("no_address", "The contact has no address — name the address in words.")
                    else -> present(withAddress, CHOICE_PLACE_KIND)
                }
            }
        }
    }

    private suspend fun lookup(query: String, includeAddresses: Boolean): Lookup {
        val effective = aliases.resolve() ?: query
        val found = provider.search(effective, includeAddresses = includeAddresses)
        if (found.isSuccess) return Lookup.Found(found.getOrDefault(emptyList()))
        val denied = found.exceptionOrNull() is ContactsAccessDenied
        Log.w(TAG, "contacts lookup failed: denied=$denied")
        return Lookup.Failed(
            if (denied) {
                contactFailure("permission_denied", "No access to contacts — grant access and try again.")
            } else {
                contactFailure("search_failed", "Could not open contacts — try again.")
            },
        )
    }

    private fun single(contact: Contact): String {
        val phone = contact.phones.firstOrNull()
            ?: return contactFailure("no_number", "The contact has no number.")
        Log.i(TAG, "contacts single match")
        return JSONObject()
            .put("ok", true)
            .put("status", "found")
            .put("contact", contact.name)
            .put("number", phone.number)
            .toString()
    }

    private fun destination(contact: Contact): String {
        Log.i(TAG, "contacts address resolved")
        return JSONObject()
            .put("ok", true)
            .put("destination", contact.address.orEmpty())
            .toString()
    }

    private fun present(contacts: List<Contact>, kind: String): String {
        val shown = contacts.take(if (kind == CHOICE_PLACE_KIND) MAX_PLACE_OPTIONS else MAX_OPTIONS)
        val options = shown.mapIndexed { index, contact ->
            ChoiceOption(
                id = "c" + (index + 1),
                label = if (kind == CHOICE_PLACE_KIND) contactPlaceLabel(contact)
                else contactOptionLabel(contact),
                detail = if (kind == CHOICE_PLACE_KIND) null
                else contact.phones.firstOrNull()?.let(::phoneTypeLabel),
            )
        }
        val presented = choices.present(kind = kind, title = titleOf(kind), options = options)
        Log.i(TAG, "contacts presented kind=$kind count=${shown.size} onScreen=${presented.shownOnScreen}")
        return JSONObject()
            .put("ok", true)
            .put("status", if (presented.shownOnScreen) "awaiting_selection" else "spoken_only")
            .put(
                "surface",
                if (presented.shownOnScreen) CardDisposition.SHOWN.wire else CardDisposition.UNAVAILABLE.wire,
            )
            .put("options", JSONArray(options.map { it.label }))
            .put("hint", if (contacts.size > shown.size) MANY_HINT else HINT)
            .toString()
    }

    private fun titleOf(kind: String): String? = when (kind) {
        CHOICE_PLACE_KIND -> "Адрес контакта"
        else -> "Кому звоним"
    }

    private sealed interface Lookup {
        data class Found(val contacts: List<Contact>) : Lookup
        data class Failed(val json: String) : Lookup
    }

    companion object {
        const val TOOL_SEARCH = "search_contacts"
        const val TOOL_NAVIGATE = "navigate_to_contact"

        /** Session kind for a contact pick; the label carries the number for the round trip. */
        const val CHOICE_KIND = "contact"

        /** Session kind for an address pick; the label carries the address for `navigation_start`. */
        const val CHOICE_PLACE_KIND = "contact_place"

        private const val TAG = "ContactsTools"

        /** Choice overlay option cap for a call pick; extra matches are summarised by [MANY_HINT]. */
        private const val MAX_OPTIONS = 5

        /** Choice overlay option cap for an address pick. */
        private const val MAX_PLACE_OPTIONS = 4

        private const val HINT = "List the options and ask which to choose"
        private const val MANY_HINT = "Showing the first ones — clarify if it is not the right one"
    }
}
