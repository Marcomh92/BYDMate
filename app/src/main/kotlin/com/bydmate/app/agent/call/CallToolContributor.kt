package com.bydmate.app.agent.call

import android.util.Log
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.contacts.ContactsAccessDenied
import com.bydmate.app.agent.contacts.ContactsProvider
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.DriverMemoryAliasResolver
import com.bydmate.app.agent.contacts.clipText
import com.bydmate.app.agent.contacts.contactFailure
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * `place_call`: dials exactly one phone-book number.
 *
 * The only action in the assistant, so it is fenced on every side. Resolution is number-first: a
 * `number` argument digit-matches the stored phones and picks the contact that owns it, even when
 * several contacts share the name the pick list returned; only when no number is given does the
 * name alone decide (and ambiguity refuses). A model-invented number matches nothing and is
 * refused with `not_a_contact`. Ambiguity never presents a list from this tool; the model is told
 * to run `search_contacts` first. Outcomes stay honest: `calling` only when the call was actually
 * placed, `dial_opened` when just a dial screen opened, `ok=false` otherwise. Hidden from
 * automation turns: a call needs the driver in front of it. Its own logs carry no contact data;
 * the agent trace redacts contact tool args and results.
 */
@Singleton
class CallToolContributor @Inject constructor(
    private val provider: ContactsProvider,
    private val aliases: DriverMemoryAliasResolver,
    private val resolver: CallStarterResolver,
) : AgentToolContributor {

    override val key: String = "call"

    override val offeredInAutomation: Boolean = false

    override fun schemas(): List<JSONObject> = listOf(placeCallSchema())

    override fun supports(name: String): Boolean = name == TOOL_PLACE_CALL

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_PLACE_CALL -> placeCall(args)
        else -> null
    }

    private suspend fun placeCall(args: JSONObject): String {
        val contactQuery = args.optString("contact").trim()
        val numberArg = args.optString("number").trim()
        if (contactQuery.isEmpty() && numberArg.isEmpty()) {
            return contactFailure("missing_contact", "Не услышал имя — повтори, кому звоним.")
        }
        if (numberArg.isNotEmpty()) return dialByNumber(contactQuery, numberArg)
        return when (val lookup = lookup(contactQuery)) {
            is Lookup.Failed -> lookup.json
            is Lookup.Found -> {
                val contacts = lookup.contacts
                if (contacts.isEmpty()) return contactFailure("not_found", "Такого контакта в телефоне нет.")
                if (contacts.size > 1) {
                    return contactFailure(
                        "ambiguous",
                        "Несколько контактов подходят — уточни через search_contacts.",
                    )
                }
                dialSingle(contacts.first())
            }
        }
    }

    /**
     * Number-first resolution: the contact that owns [numberArg] wins, whatever the name matched.
     * The name narrows the first lookup; when it does not contain the owner, the digit fragment
     * searches the book directly, so a picked label always terminates in a call.
     */
    private suspend fun dialByNumber(contactQuery: String, numberArg: String): String {
        val wanted = ContactNormalizer.normalizeNumber(numberArg)
        if (wanted.isEmpty()) return notAContact()
        val candidates = ArrayList<Contact>()
        if (contactQuery.isNotEmpty()) {
            when (val found = lookup(contactQuery)) {
                is Lookup.Failed -> return found.json
                is Lookup.Found -> candidates += found.contacts
            }
        }
        if (candidates.none { owns(it, wanted) }) {
            when (val found = lookup(numberArg)) {
                is Lookup.Failed -> return found.json
                is Lookup.Found -> {
                    val known = candidates.map { it.id }.toSet()
                    candidates += found.contacts.filter { it.id !in known }
                }
            }
        }
        if (candidates.none { owns(it, wanted) }) return notAContact()
        return dialResolved(wanted)
    }

    private suspend fun lookup(query: String): Lookup {
        val effective = aliases.resolve() ?: query
        val found = provider.search(effective)
        if (found.isSuccess) return Lookup.Found(found.getOrDefault(emptyList()))
        val denied = found.exceptionOrNull() is ContactsAccessDenied
        Log.w(TAG, "call lookup failed: denied=$denied")
        return Lookup.Failed(
            if (denied) {
                contactFailure("permission_denied", "Нет доступа к контактам — разреши доступ и повтори.")
            } else {
                contactFailure("search_failed", "Не смог открыть контакты — попробуй ещё раз.")
            },
        )
    }

    /** Name-only path: exactly one stored number may be dialled without asking. */
    private suspend fun dialSingle(contact: Contact): String {
        val chosen = contact.phones.singleOrNull()?.normalized?.takeIf { it.isNotEmpty() }
        if (chosen == null) {
            if (contact.phones.isEmpty()) {
                return contactFailure("no_number", "У контакта нет номера.")
            }
            Log.w(TAG, "call ambiguous: several numbers")
            return contactFailure("ambiguous", "У контакта несколько номеров — уточни номер через search_contacts.")
        }
        return dialResolved(chosen)
    }

    private suspend fun dialResolved(normalized: String): String {
        return when (val outcome = resolver.resolve().start(normalized)) {
            is CallOutcome.Started -> {
                Log.i(TAG, "call placed")
                JSONObject()
                    .put("ok", true)
                    .put("status", "calling")
                    .put("number", clipText(normalized, MAX_NUMBER))
                    .toString()
            }
            is CallOutcome.NeedsUserTap -> {
                Log.i(TAG, "dial screen opened, needs tap")
                JSONObject()
                    .put("ok", true)
                    .put("status", "dial_opened")
                    .put("message", TAP_GREEN_BUTTON)
                    .toString()
            }
            is CallOutcome.Failed -> {
                Log.w(TAG, "call failed")
                if (outcome.reason == AndroidCallStarter.REASON_PERMISSION_DENIED) {
                    contactFailure("permission_denied", "Нет разрешения на звонки — разреши и повтори.")
                } else {
                    contactFailure("call_failed", "Не смог позвонить — попробуй ещё раз.")
                }
            }
        }
    }

    private fun owns(contact: Contact, wanted: String): Boolean =
        contact.phones.any { it.normalized == wanted }

    private fun notAContact(): String {
        Log.w(TAG, "call refused: number not in contacts")
        return contactFailure("not_a_contact", "Такого номера у контакта нет — звонить не буду.")
    }

    private sealed interface Lookup {
        data class Found(val contacts: List<Contact>) : Lookup
        data class Failed(val json: String) : Lookup
    }

    companion object {
        const val TOOL_PLACE_CALL = "place_call"

        private const val TAG = "CallTool"
        private const val MAX_NUMBER = 32
        private const val TAP_GREEN_BUTTON = "Нажми зелёную кнопку"
    }
}
