package com.bydmate.app.agent.cards

import android.util.Log
import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.ContactDialOutcome
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Result of a card button tap, with the navigator's user-facing sentence when it gave one.
 *
 * [reasonTag] / [manualTag] are the stable machine tags mirrored from the tool JSON (or the
 * place-call outcome); the voice layer maps them to localized card feedback while [message] stays
 * the model-facing sentence.
 */
sealed interface CardActionOutcome {
    val message: String?
    val reasonTag: String?
    val manualTag: String?

    data class Ok(
        override val message: String?,
        override val reasonTag: String? = null,
        override val manualTag: String? = null,
    ) : CardActionOutcome

    data class Failed(
        override val message: String?,
        override val reasonTag: String? = null,
        override val manualTag: String? = null,
    ) : CardActionOutcome
}

/**
 * Executes a card's context-aware action.
 *
 * Route and stop actions go through the same feature-tool executor the assistant's voice calls
 * use, limited to the two nav tools. A [CardAction.Call] goes to [PlaceCallDispatcher] and a
 * [CardAction.CallContact] goes to [ContactCallDispatcher]; both dial the backend-verified phone
 * stored behind the card's opaque ref through the existing call starter — no tool name, raw
 * arguments or model-supplied number can be smuggled in through a card. The returned payload is
 * discarded from history; the caller only surfaces its message or localized tag to the driver.
 * Automation turns never reach here: the emission gate denies cards.
 */
@Singleton
class CardActionExecutor @Inject constructor(
    private val tools: AgentFeatureTools,
) {
    private var placeCalls: PlaceCallDispatcher? = null
    private var contactCalls: ContactCallDispatcher? = null

    /** Called by Hilt after construction; call manually in unit tests that tap a Call action. */
    @Inject
    internal fun injectPlaceCalls(dispatcher: PlaceCallDispatcher) {
        placeCalls = dispatcher
    }

    /** Called by Hilt after construction; call manually in unit tests that tap a contact Call. */
    @Inject
    internal fun injectContactCalls(dispatcher: ContactCallDispatcher) {
        contactCalls = dispatcher
    }

    /**
     * Runs [action] through its allow-listed tool or verified call path and maps the result to a
     * UI-friendly outcome. Never throws except for cooperative cancellation: an unexpected
     * contributor failure becomes [CardActionOutcome.Failed] with a log line instead of escaping
     * into the overlay caller.
     */
    suspend fun execute(action: CardAction): CardActionOutcome = when (action) {
        is CardAction.StartRoute -> executeNav(TOOL_START, action.destination)
        is CardAction.AddStop -> executeNav(TOOL_ADD_STOP, action.destination)
        is CardAction.Call -> executeCall(action.placeRef)
        is CardAction.CallContact -> executeContactCall(action.contactRef, action.phoneIndex)
    }

    @Suppress("TooGenericExceptionCaught") // boundary: contributor/resolver failures must not reach the UI coroutine
    private suspend fun executeNav(toolName: String, rawDestination: String): CardActionOutcome {
        val destination = rawDestination.trim()
        if (destination.isEmpty()) return CardActionOutcome.Failed(null)
        val args = JSONObject().put("destination", destination)
        val call = AgentToolCall(id = ACTION_CALL_ID, name = toolName, arguments = args.toString())
        val raw = try {
            tools.execute(call, args, allowAutomationTools = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "card action $toolName failed: ${e.javaClass.simpleName}")
            return CardActionOutcome.Failed(null)
        } ?: return CardActionOutcome.Failed(null)
        return outcomeOf(raw)
    }

    @Suppress("TooGenericExceptionCaught") // boundary: starter failures must map to honest feedback
    private suspend fun executeCall(placeRef: String): CardActionOutcome {
        val dispatcher = placeCalls ?: run {
            Log.w(TAG, "place call dispatcher not injected")
            return CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        }
        val outcome = try {
            dispatcher.dialByRef(placeRef)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "card call action failed: ${e.javaClass.simpleName}")
            return CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        }
        return callOutcomeOf(outcome)
    }

    private fun callOutcomeOf(outcome: PlaceDialOutcome): CardActionOutcome = when (outcome) {
        PlaceDialOutcome.Started -> CardActionOutcome.Ok(null, reasonTag = TAG_CALL_STARTED)
        PlaceDialOutcome.NeedsUserTap -> CardActionOutcome.Ok(null, reasonTag = TAG_CALL_DIAL_OPENED)
        PlaceDialOutcome.PermissionDenied ->
            CardActionOutcome.Failed(null, reasonTag = TAG_CALL_PERMISSION_DENIED)
        PlaceDialOutcome.Failed -> CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        PlaceDialOutcome.NoPhone -> CardActionOutcome.Failed(null, reasonTag = TAG_CALL_NO_PHONE)
        PlaceDialOutcome.Expired, PlaceDialOutcome.AlreadyConsumed ->
            CardActionOutcome.Failed(null, reasonTag = TAG_CALL_EXPIRED)
    }

    @Suppress("TooGenericExceptionCaught") // boundary: starter failures must map to honest feedback
    private suspend fun executeContactCall(contactRef: String, phoneIndex: Int): CardActionOutcome {
        val dispatcher = contactCalls ?: run {
            Log.w(TAG, "contact call dispatcher not injected")
            return CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        }
        val outcome = try {
            dispatcher.dialByRef(contactRef, phoneIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "card contact call action failed: ${e.javaClass.simpleName}")
            return CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        }
        return contactCallOutcomeOf(outcome)
    }

    private fun contactCallOutcomeOf(outcome: ContactDialOutcome): CardActionOutcome = when (outcome) {
        ContactDialOutcome.Started -> CardActionOutcome.Ok(null, reasonTag = TAG_CALL_STARTED)
        ContactDialOutcome.NeedsUserTap -> CardActionOutcome.Ok(null, reasonTag = TAG_CALL_DIAL_OPENED)
        ContactDialOutcome.PermissionDenied ->
            CardActionOutcome.Failed(null, reasonTag = TAG_CALL_PERMISSION_DENIED)
        ContactDialOutcome.Failed -> CardActionOutcome.Failed(null, reasonTag = TAG_CALL_FAILED)
        ContactDialOutcome.NoPhone -> CardActionOutcome.Failed(null, reasonTag = TAG_CONTACT_NO_PHONE)
        ContactDialOutcome.Expired, ContactDialOutcome.AlreadyConsumed ->
            CardActionOutcome.Failed(null, reasonTag = TAG_CONTACT_EXPIRED)
    }

    private fun outcomeOf(raw: String): CardActionOutcome {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return CardActionOutcome.Failed(null)
        val message = listOfNotNull(
            json.optString("message").trim().takeIf { it.isNotEmpty() },
            json.optString("manual").trim().takeIf { it.isNotEmpty() },
        ).joinToString(" ").takeIf { it.isNotEmpty() }
        val reasonTag = tagOf(json, "reason")
        val manualTag = tagOf(json, "manual_reason")
        return if (json.optBoolean("ok", false)) {
            CardActionOutcome.Ok(message, reasonTag, manualTag)
        } else {
            CardActionOutcome.Failed(message, reasonTag, manualTag)
        }
    }

    private fun tagOf(json: JSONObject, key: String): String? =
        if (json.has(key) && !json.isNull(key)) {
            json.optString(key).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

    private companion object {
        const val TAG = "CardActionExecutor"
        const val TOOL_START = "navigation_start"
        const val TOOL_ADD_STOP = "navigation_add_stop"
        const val ACTION_CALL_ID = "card-action"

        const val TAG_CALL_STARTED = "call_started"
        const val TAG_CALL_DIAL_OPENED = "call_dial_opened"
        const val TAG_CALL_PERMISSION_DENIED = "call_permission_denied"
        const val TAG_CALL_FAILED = "call_failed"
        const val TAG_CALL_NO_PHONE = "call_no_phone"
        const val TAG_CALL_EXPIRED = "call_expired"
        const val TAG_CONTACT_NO_PHONE = "contact_call_no_phone"
        const val TAG_CONTACT_EXPIRED = "contact_call_expired"
    }
}
