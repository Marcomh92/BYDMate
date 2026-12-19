package com.bydmate.app.assistant.capabilities.automations

import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.ports.AutomationListOutcome
import com.bydmate.app.assistant.ports.AutomationOutcome
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.AutomationRuleSummary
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
import org.json.JSONArray
import org.json.JSONObject

/** Wire statuses of `automations` (Section 4.7, Appendix A). */
enum class AutomationsStatus {
    LISTED,
    DONE,
    CONFIRMATION_REQUIRED,
    PARK_REQUIRED,
    NOT_FOUND,
    FAILED,
}

/**
 * `automations`: list the driver's automation rules, run one now, or turn one on or off
 * (Section 4.7, Appendix A).
 *
 * The tool is advertised in automation turns, where listing is allowed but running or changing a
 * rule is not (the v1 assistant withheld `run_automation` and `set_automation_enabled` from
 * automation sessions so a rule whose `agent_query` action called them could recurse): an
 * automation-origin turn gets `not_allowed` for anything but `list`.
 */
class AutomationsTool @Inject constructor(
    private val automations: AutomationPort,
) : Tool {
    override val name: String = "automations"

    override val description: String =
        "The driver's automation rules: list them, run one now, or turn one on or off."

    override val schema: ToolSchema = ToolSchema {
        enumString("action", listOf("list", "run", "enable", "disable"))
        string("id")
        required("action")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val action = args.enumValue("action")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("action is required.")
        return when (action) {
            ACTION_LIST -> listResult()
            ACTION_RUN -> runRule(args, ctx)
            ACTION_ENABLE, ACTION_DISABLE -> setEnabled(args, enabled = action == ACTION_ENABLE, ctx = ctx)
            else -> ToolResult.invalidArgs("action must be list, run, enable or disable.")
        }
    }

    private suspend fun listResult(): ToolResult = when (val outcome = automations.list()) {
        is AutomationListOutcome.Rules -> ToolResult.ok(
            AutomationsStatus.LISTED,
            "automations" to JSONArray(outcome.rules.map(::ruleJson)).toPayload(),
        )
        is AutomationListOutcome.Failure -> failure(outcome.reason)
    }

    private suspend fun runRule(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        if (ctx.isAutomation) return automationNotAllowed()
        val id = args.string("id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("id is required for action run; call automations with action list first.")
        return when (val outcome = automations.run(id)) {
            is AutomationOutcome.Done -> runDoneResult(id, outcome.detail)
            is AutomationOutcome.Failure -> failure(outcome.reason)
        }
    }

    /** A rule awaiting the on-screen confirmation has not run; it gets its own status and hint. */
    private fun runDoneResult(id: String, detail: String?): ToolResult =
        if (detail == DETAIL_CONFIRMATION_REQUIRED) {
            ToolResult.ok(
                AutomationsStatus.CONFIRMATION_REQUIRED,
                "id" to id,
                hint = "The rule has not run: the app is asking the driver to confirm it on screen. " +
                    "Tell the driver to confirm or cancel.",
            )
        } else {
            ToolResult.ok(AutomationsStatus.DONE, "id" to id, "detail" to detail)
        }

    private suspend fun setEnabled(args: ValidatedArgs, enabled: Boolean, ctx: ToolContext): ToolResult {
        if (ctx.isAutomation) return automationNotAllowed()
        val id = args.string("id")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("id is required for enable and disable; call automations with action list first.")
        return when (val outcome = automations.setEnabled(id, enabled)) {
            is AutomationOutcome.Done -> ToolResult.ok(
                AutomationsStatus.DONE,
                "id" to id,
                "enabled" to enabled,
                "detail" to outcome.detail,
            )
            is AutomationOutcome.Failure -> failure(outcome.reason)
        }
    }

    private fun ruleJson(rule: AutomationRuleSummary): JSONObject = JSONObject()
        .put("id", rule.id)
        .put("name", rule.name)
        .put("enabled", rule.enabled)
        .apply { rule.description?.let { put("description", it) } }

    private fun automationNotAllowed(): ToolResult = ToolResult.notAllowed(
        "Rules launched by an automation can list the rules but cannot run or change them.",
    )

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(
            AutomationsStatus.PARK_REQUIRED,
            hint = "The rule runs only when the car is parked. Tell the driver and do not claim it ran.",
        )
        PortFailure.NOT_FOUND -> ToolResult.fail(
            AutomationsStatus.NOT_FOUND,
            hint = "No such automation rule. Call automations with action list to get the current ids, then ask the driver.",
        )
        else -> ToolResult.fail(
            AutomationsStatus.FAILED,
            hint = "The automation command did not run. Do not claim it worked; tell the driver.",
        )
    }

    private companion object {
        /** `AutomationOutcome.Done` detail the service uses for a rule awaiting confirmation. */
        const val DETAIL_CONFIRMATION_REQUIRED = "confirmation_required"
        const val ACTION_LIST = "list"
        const val ACTION_RUN = "run"
        const val ACTION_ENABLE = "enable"
        const val ACTION_DISABLE = "disable"
    }
}
