package com.bydmate.app.assistant.capabilities.help

import android.util.Log
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.ports.AppHelpOutcome
import com.bydmate.app.assistant.ports.AppHelpPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject
import org.json.JSONException
import org.json.JSONObject

private const val TAG = "AppHelpTool"

/** Wire statuses of `app_help` (Section 4.7, Appendix A). */
enum class AppHelpStatus {
    ANSWER,
    UNAVAILABLE,
    FAILED,
}

/**
 * `app_help`: help about BYDMate itself — feature and setting questions, `changelog` for what's
 * new, and `status` for permissions, connections and data sources (Section 4.7, Appendix A;
 * Appendix E: `get_app_status`, `search_app_help` and `get_app_changelog`).
 *
 * The answer is the offline documentation or readiness document in the voice language; it never
 * reaches the general web and needs no network. The service returns those documents as v1 result
 * JSON; the tool embeds them as a JSON object so the model reads structure without re-parsing a
 * string.
 */
class AppHelpTool @Inject constructor(
    private val appHelp: AppHelpPort,
) : Tool {
    override val name: String = "app_help"

    override val description: String =
        "Help about BYDMate itself: how a feature or setting works; topic \"changelog\" for " +
            "what's new; topic \"status\" for permissions, connections and data sources."

    override val schema: ToolSchema = ToolSchema {
        string("topic", maxLength = 100)
        required("topic")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val topic = args.string("topic")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("topic is required.")
        return when (val outcome = appHelp.help(topic)) {
            is AppHelpOutcome.Answer -> ToolResult.ok(
                AppHelpStatus.ANSWER,
                "topic" to topic,
                "answer" to answerPayload(outcome.text),
            )
            is AppHelpOutcome.Failure -> failure(outcome.reason)
        }
    }

    /** Help, changelog and status answers are JSON documents; non-object text falls back to raw. */
    private fun answerPayload(text: String): Any = try {
        JSONObject(text).toPayload()
    } catch (error: JSONException) {
        Log.w(TAG, "app help answer is not a JSON object: ${error.javaClass.simpleName}")
        text
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.UNAVAILABLE -> ToolResult.fail(
            AppHelpStatus.UNAVAILABLE,
            hint = "App help is unavailable right now. Tell the driver.",
        )
        else -> ToolResult.fail(
            AppHelpStatus.FAILED,
            hint = "App help failed. Do not claim you found an answer; tell the driver.",
        )
    }
}
