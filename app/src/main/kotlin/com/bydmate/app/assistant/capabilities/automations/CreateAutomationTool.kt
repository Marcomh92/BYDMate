package com.bydmate.app.assistant.capabilities.automations

import android.util.Log
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.ports.AutomationGuideOutcome
import com.bydmate.app.assistant.ports.AutomationOutcome
import com.bydmate.app.assistant.ports.AutomationPort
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
import org.json.JSONException
import org.json.JSONObject

private const val TAG = "CreateAutomationTool"

/** Wire statuses of `create_automation` (Section 4.7, Appendix A). */
enum class CreateAutomationStatus {
    GUIDE,
    CREATED,
    INVALID_SPEC,
    NOT_FOUND,
    UNAVAILABLE,
    FAILED,
}

/**
 * `create_automation`: create one automation rule from a validated `spec_json`, or — called
 * without it — return the builder guide plus the saved places (Section 4.7, Appendix A;
 * Appendix E: `list_places`, `get_automation_builder_guide` and `create_automation`).
 *
 * `spec_json` is the rule spec JSON (`name`, `trigger`, `actions`, optional `cooldown_seconds`
 * and `play_sound`); the automation service validates it with the rule validators before
 * inserting. The tool is denied in automation turns.
 */
class CreateAutomationTool @Inject constructor(
    private val automations: AutomationPort,
) : Tool {
    override val name: String = "create_automation"

    override val description: String =
        "Create an automation rule. Call first without spec_json to get the builder guide and the " +
            "saved places. Describe the rule to the driver and get a yes before creating it."

    override val schema: ToolSchema = ToolSchema {
        string("spec_json", maxLength = 4000)
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val spec = args.string("spec_json")?.trim()
        return if (spec.isNullOrEmpty()) guideResult() else createResult(spec)
    }

    /** First call: the builder guide and the saved place names a place trigger may refer to. */
    private suspend fun guideResult(): ToolResult = when (val outcome = automations.builderGuide()) {
        is AutomationGuideOutcome.Guide -> ToolResult.ok(
            CreateAutomationStatus.GUIDE,
            "guide" to guidePayload(outcome.text),
            "saved_places" to JSONArray(outcome.savedPlaces).toPayload(),
            hint = "Build the rule only from this guide. Describe it to the driver and get a yes " +
                "before calling create_automation again with spec_json.",
        )
        is AutomationGuideOutcome.Failure -> guideFailure(outcome.reason)
    }

    /** A guide read failure is never a spec rejection: no spec was sent. */
    private fun guideFailure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.UNAVAILABLE -> ToolResult.fail(
            CreateAutomationStatus.UNAVAILABLE,
            hint = "The automation guide is unavailable right now. Tell the driver to try again later.",
        )
        else -> ToolResult.fail(
            CreateAutomationStatus.FAILED,
            hint = "The automation guide could not be loaded. Do not claim it was shown; tell the driver.",
        )
    }

    /** The guide is a JSON document; embed it as an object so the model reads it as structure. */
    private fun guidePayload(text: String): Any = try {
        JSONObject(text).toPayload()
    } catch (error: JSONException) {
        Log.w(TAG, "builder guide is not a JSON object: ${error.javaClass.simpleName}")
        text
    }

    private suspend fun createResult(specJson: String): ToolResult = when (val outcome = automations.create(specJson)) {
        is AutomationOutcome.Done -> ToolResult.ok(
            CreateAutomationStatus.CREATED,
            "rule" to outcome.detail,
            hint = "Read the created rule back to the driver as described in rule; they can turn it " +
                "off by asking to disable the automation.",
        )
        is AutomationOutcome.Failure -> failure(outcome.reason)
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(
            CreateAutomationStatus.NOT_FOUND,
            hint = "The place named in the rule does not exist. Call create_automation without " +
                "spec_json to see the saved places, then fix the rule and ask the driver.",
        )
        PortFailure.UNAVAILABLE -> ToolResult.fail(
            CreateAutomationStatus.UNAVAILABLE,
            hint = "The automation store could not be read or written right now. The rule was not " +
                "created; tell the driver to try again later.",
        )
        else -> ToolResult.fail(
            CreateAutomationStatus.INVALID_SPEC,
            hint = "The rule was not created: spec_json was rejected by the rule validators or the " +
                "limit of 50 automations was reached. Call create_automation without spec_json to " +
                "re-read the builder guide, fix the spec, and ask the driver before trying again.",
        )
    }
}
