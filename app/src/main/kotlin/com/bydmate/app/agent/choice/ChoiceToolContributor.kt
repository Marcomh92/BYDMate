package com.bydmate.app.agent.choice

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Implements `present_options`: turns the model's candidate list into a live [ChoiceSession].
 *
 * The result returned to the model is deliberately tiny — status, session id, count, and at most a
 * few truncated labels when the screen is unavailable. The candidates themselves stay in the
 * session, so the model cannot invent a sixth option or paraphrase one into the wrong action; it
 * only learns which one the user picked, through the bridge note on the next turn.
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

        val kind = args.optString("kind").trim().ifBlank { "generic" }.take(MAX_KIND)
        val title = args.optString("title").trim().takeIf { it.isNotEmpty() }?.take(MAX_TITLE)
        val presented = sessions.present(kind, title, options)
        val id = presented.session.id

        return if (presented.shownOnScreen) {
            """{"status":"awaiting_selection","choice_id":"$id","count":${options.size},"hint":"$AWAITING_HINT"}"""
        } else {
            val spoken = JSONArray(options.map { it.label.take(SPOKEN_LABEL_MAX) })
            """{"status":"spoken_only","choice_id":"$id","count":${options.size},"options":$spoken,"hint":"$SPOKEN_HINT"}"""
        }
    }

    private fun parseOptions(array: JSONArray): List<ChoiceOption> =
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.toChoiceOption(index)
        }

    private fun JSONObject.toChoiceOption(index: Int): ChoiceOption? {
        val label = optString("label").trim().takeIf { it.isNotEmpty() } ?: return null
        return ChoiceOption(
            id = optString("id").trim().ifBlank { "o${index + 1}" }.take(MAX_ID),
            label = label.take(MAX_LABEL),
            detail = optString("detail").trim().takeIf { it.isNotEmpty() }?.take(MAX_DETAIL),
        )
    }

    private companion object {
        const val TOOL_NAME = "present_options"
        const val MAX_OPTIONS = 5
        const val MAX_ID = 24
        const val MAX_KIND = 24
        const val MAX_TITLE = 48
        const val MAX_LABEL = 64
        const val MAX_DETAIL = 48

        /** Labels are read aloud only when the overlay cannot be drawn; keep that result < 400 B. */
        const val SPOKEN_LABEL_MAX = 24

        const val BAD_OPTIONS = """{"error":"нужен непустой список options с label"}"""
        const val TOO_MANY = """{"error":"максимум 5 вариантов"}"""
        const val DUPLICATE_IDS = """{"error":"id вариантов должны различаться"}"""
        const val AWAITING_HINT =
            "Спроси, какой вариант, и жди ответа; не перечисляй варианты"
        const val SPOKEN_HINT =
            "Экран недоступен: назови варианты по номерам и жди ответа"
    }
}
