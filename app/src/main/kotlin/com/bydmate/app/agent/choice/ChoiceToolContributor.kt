package com.bydmate.app.agent.choice

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.ToolResultContract
import com.bydmate.app.agent.cards.CardDisposition
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Implements `present_options`: turns the model's candidate list into a live [ChoiceSession].
 *
 * The result returned to the model is deliberately tiny — status, session id, count, and the full
 * labels when the screen is unavailable. The candidates themselves stay in the session, so the
 * model cannot invent a sixth option or paraphrase one into the wrong action; it only learns
 * which one the user picked, through the bridge note on the next turn. Labels, details, ids,
 * titles, and kinds are kept as given; the only cap is the overlay's five-option limit.
 */
@Singleton
class ChoiceToolContributor @Inject constructor(
    private val sessions: ChoiceSessionManager,
) : AgentToolContributor {

    override val key: String = "choice"

    /** An automation-origin turn has no user in front of it; a pick list there would be orphaned. */
    override val offeredInAutomation: Boolean = false

    override fun schemas(): List<JSONObject> = listOf(presentOptionsSchema())

    override fun supports(name: String): Boolean = name == TOOL_NAME

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? {
        if (call.name != TOOL_NAME) return null
        return presentOptions(args)
    }

    private fun presentOptions(args: JSONObject): String {
        val options = parseOptions(args.optJSONArray("options") ?: return BAD_OPTIONS)
        if (options.isEmpty()) return BAD_OPTIONS
        if (options.size > MAX_OPTIONS) return TOO_MANY
        // Ids are the selection key; a duplicate would make resolveOptionId pick the first silently.
        if (options.map { it.id }.distinct().size != options.size) return DUPLICATE_IDS

        val kind = args.optString("kind").trim().ifBlank { "generic" }
        val title = args.optString("title").trim().takeIf { it.isNotEmpty() }
        val presented = sessions.present(kind, title, options)
        val id = presented.session.id

        return if (presented.shownOnScreen) {
            """{"status":"awaiting_selection","surface":"${CardDisposition.SHOWN.wire}","choice_id":"$id","count":${options.size},"hint":"$AWAITING_HINT"}"""
        } else {
            val spoken = JSONArray(options.map { it.label })
            """{"status":"spoken_only","surface":"${CardDisposition.UNAVAILABLE.wire}","choice_id":"$id","count":${options.size},"options":$spoken,"hint":"$SPOKEN_HINT"}"""
        }
    }

    private fun parseOptions(array: JSONArray): List<ChoiceOption> =
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.toChoiceOption(index)
        }

    private fun JSONObject.toChoiceOption(index: Int): ChoiceOption? {
        val label = optString("label").trim().takeIf { it.isNotEmpty() } ?: return null
        return ChoiceOption(
            id = optString("id").trim().ifBlank { "o${index + 1}" },
            label = label,
            detail = optString("detail").trim().takeIf { it.isNotEmpty() },
        )
    }

    private companion object {
        const val TOOL_NAME = "present_options"

        /** Choice overlay option limit; the executor and the schema both reject a longer list. */
        const val MAX_OPTIONS = 5

        val BAD_OPTIONS = ToolResultContract.error(
            "a non-empty options list with label is required",
            "Provide a non-empty options array; every option needs a non-empty label, then call again.",
        )
        val TOO_MANY = ToolResultContract.error(
            "at most 5 options",
            "Provide at most 5 options, then call again.",
        )
        val DUPLICATE_IDS = ToolResultContract.error(
            "option ids must differ",
            "Give each option a distinct id, then call again.",
        )
        const val AWAITING_HINT =
            "Ask which option, and wait for an answer; do not list the options"
        const val SPOKEN_HINT =
            "Screen unavailable: name the options by number and wait for an answer"
    }
}
