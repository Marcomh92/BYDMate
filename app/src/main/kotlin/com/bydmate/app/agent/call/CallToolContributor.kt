package com.bydmate.app.agent.call

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.contacts.ContactCallFlow
import com.bydmate.app.agent.place.PlaceCallFlow
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * Call tools: `call_contact` dials one phone-book contact number through [ContactCallFlow]'s
 * two-step confirmation, and `call_place` runs the two-step place call through [PlaceCallFlow].
 *
 * Neither tool dials during the lookup/display turn that resolves the contact or place: the first
 * step shows the Contact/Place card and asks for confirmation, and a card Call tap or a later-turn
 * confirmation consumes the turn-stamped pending record once. Outcomes stay honest: `calling`
 * only when the call was actually placed, `dial_opened` when just a dial screen opened, `ok=false`
 * otherwise. Both are hidden from automation turns and their logs carry no contact/phone data;
 * the agent trace redacts both tools' args and results.
 */
@Singleton
class CallToolContributor @Inject constructor() : AgentToolContributor {

    override val key: String = "call"

    override val offeredInAutomation: Boolean = false

    // Method injection keeps the constructor free of the flows so unit tests can inject fakes.
    private var placeCalls: PlaceCallFlow? = null
    private var contactCalls: ContactCallFlow? = null

    /** Called by Hilt after construction; call manually in unit tests that execute `call_place`. */
    @Inject
    internal fun injectPlaceCallFlow(flow: PlaceCallFlow) {
        placeCalls = flow
    }

    /** Called by Hilt after construction; call manually in unit tests that execute `call_contact`. */
    @Inject
    internal fun injectContactCallFlow(flow: ContactCallFlow) {
        contactCalls = flow
    }

    override fun schemas(): List<JSONObject> = listOf(callContactSchema(), callPlaceSchema())

    override fun supports(name: String): Boolean = name == TOOL_CALL_CONTACT || name == TOOL_CALL_PLACE

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_CALL_CONTACT -> callContact(args)
        TOOL_CALL_PLACE -> callPlace(args)
        else -> null
    }

    private suspend fun callContact(args: JSONObject): String =
        contactCalls?.execute(args) ?: unavailableJson("Звонок контакту недоступен — попробуй ещё раз.")

    private suspend fun callPlace(args: JSONObject): String =
        placeCalls?.execute(args) ?: unavailableJson("Звонок по месту недоступен — попробуй ещё раз.")

    private fun unavailableJson(hint: String): String = JSONObject()
        .put("ok", false)
        .put("status", "unavailable")
        .put("hint", hint)
        .toString()

    companion object {
        const val TOOL_CALL_CONTACT = "call_contact"
        const val TOOL_CALL_PLACE = "call_place"
    }
}
