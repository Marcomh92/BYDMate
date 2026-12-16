package com.bydmate.app.agent.cards

import android.util.Log
import com.bydmate.app.agent.AgentFeatureTools
import com.bydmate.app.agent.AgentToolCall
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Result of a card button tap, with the navigator's user-facing sentence when it gave one.
 *
 * [reasonTag] / [manualTag] are the stable machine tags mirrored from the tool JSON; the voice
 * layer maps them to localized card feedback while [message] stays the model-facing sentence.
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
 * Executes a card's context-aware action through the same feature-tool executor the assistant's
 * voice calls use.
 *
 * The action set is closed to the two nav tools below — the card UI can never pass a tool name or
 * raw arguments, so no new write path can be smuggled in through a card. The returned JSON is
 * discarded from history; the caller only surfaces its message to the driver.
 */
@Singleton
class CardActionExecutor @Inject constructor(
    private val tools: AgentFeatureTools,
) {
    /**
     * Runs [action] through its allow-listed tool and maps the result to a UI-friendly outcome.
     * Never throws except for cooperative cancellation: an unexpected contributor failure becomes
     * [CardActionOutcome.Failed] with a log line instead of escaping into the overlay caller.
     */
    @Suppress("TooGenericExceptionCaught") // boundary: contributor/resolver failures must not reach the UI coroutine
    suspend fun execute(action: CardAction): CardActionOutcome {
        val destination = action.destination.trim()
        if (destination.isEmpty()) return CardActionOutcome.Failed(null)
        val toolName = when (action) {
            is CardAction.StartRoute -> TOOL_START
            is CardAction.AddStop -> TOOL_ADD_STOP
        }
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
    }
}
