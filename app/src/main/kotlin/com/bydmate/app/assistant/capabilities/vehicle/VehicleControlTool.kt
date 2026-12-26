package com.bydmate.app.assistant.capabilities.vehicle

import com.bydmate.app.agent.AgentCommandCatalog
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.VehicleCommandOutcome
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.voice.SpeakerSeat
import javax.inject.Inject

/** Wire statuses of `vehicle_control` (Section 4.7, Section 4.9). */
enum class VehicleControlStatus {
    DONE,
    NEEDS_CONFIRMATION,
    NOT_IN_AUTOMATION,
    UNSUPPORTED,
    PERMISSION_DENIED,
    UNAVAILABLE,
    FAILED,
}

/**
 * `vehicle_control`: sends one command from [AgentCommandCatalog] through [VehiclePort]
 * (Section 4.7, Section 4.9, Appendix A).
 *
 * Commands the dispatcher treats as dangerous (`isDangerousAction`: door unlock, opening the
 * front or rear trunk) pass the conversation's sensitive-action gate first. A first request stages
 * the confirmation card and returns `needs_confirmation`; a confirmed retry with the same arguments
 * is allowed by the gate. Automation turns are refused with `not_in_automation`. The command value
 * is validated against the catalog's range before anything runs; the catalog command id and value
 * form the gate target, so a confirmation covers exactly what runs.
 *
 * The `_own_` commands act on the window or seat of whoever spoke. The tool, not the model, turns
 * one into the driver's or the passenger's catalog command and reports that command back; when
 * the speaker is unknown it is the driver's.
 */
class VehicleControlTool @Inject constructor(
    private val vehicle: VehiclePort,
) : Tool {
    override val name: String = "vehicle_control"

    override val description: String =
        "Comfort functions: climate, windows, sunroof, seats, lights, locks and drive mode. When no " +
            "seat or window is named, or it is \"my\", use the _own_ command: the app applies it to " +
            "whoever spoke (context speaker). value is only for ranged commands: degrees for " +
            "ac_set_temp (16-33), fan level for ac_fan_level (1-7), degrees for fridge_cool (-6 to 6) " +
            "and fridge_heat (35-50); no other command takes one. Some commands (e.g. doors_unlock, " +
            "trunk_open, front_trunk_open) return needs_confirmation: ask, and after a yes call again " +
            "with the same arguments."

    override val schema: ToolSchema = ToolSchema {
        enumString("command", AgentCommandCatalog.ALL.map { it.id } + OWN_COMMANDS)
        string("value", maxLength = 20)
        required("command")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val command = forSpeaker(args.enumValue("command")?.trim().orEmpty(), ctx.capabilityScope()?.speaker)
        val cmd = AgentCommandCatalog.ALL.firstOrNull { it.id == command }
            ?: return ToolResult.fail(VehicleControlStatus.UNSUPPORTED, hint = UNSUPPORTED_HINT)
        val rawValue = args.string("value")?.trim()?.takeIf { it.isNotEmpty() }
        val range = cmd.value
        val value: String?
        if (range == null) {
            if (rawValue != null) return ToolResult.invalidArgs("Command \"${cmd.id}\" takes no value.")
            value = null
        } else {
            val numeric = rawValue?.toIntOrNull()
                ?: return ToolResult.invalidArgs(
                    "Command \"${cmd.id}\" needs an integer value from ${range.first} to ${range.last}.",
                )
            if (numeric !in range) {
                return ToolResult.invalidArgs("value for \"${cmd.id}\" must be from ${range.first} to ${range.last}.")
            }
            value = numeric.toString()
        }
        if (isDangerous(cmd)) return gated(cmd.id, value, ctx)
        return executeCommand(cmd.id, value)
    }

    private suspend fun gated(command: String, value: String?, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val gateContext = GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = scope.confirmAllCalls,
            tappedCard = scope.tappedCard,
        )
        val target = ActionTarget.VehicleCommand(command, value)
        return when (val decision = scope.gate.check(SensitiveActionKind.VEHICLE_COMMAND, target, gateContext)) {
            is GateDecision.Denied -> denied(decision.reason)
            is GateDecision.ConfirmationRequired -> ToolResult.ok(
                VehicleControlStatus.NEEDS_CONFIRMATION,
                "command" to command,
                "value" to value,
                hint = if (ctx.cardsEnabled) CONFIRMATION_HINT else CONFIRMATION_VOICE_HINT,
            )
            GateDecision.Allowed -> executeCommand(command, value)
        }
    }

    private suspend fun executeCommand(command: String, value: String?): ToolResult =
        when (val outcome = vehicle.execute(command, value)) {
            is VehicleCommandOutcome.Applied -> ToolResult.ok(
                VehicleControlStatus.DONE,
                "command" to command,
                "value" to value,
                "detail" to outcome.detail,
            )
            is VehicleCommandOutcome.Failure -> failure(outcome.reason)
        }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(VehicleControlStatus.PERMISSION_DENIED, hint = PERMISSION_HINT)
        PortFailure.UNSUPPORTED -> ToolResult.fail(VehicleControlStatus.UNSUPPORTED, hint = UNSUPPORTED_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(VehicleControlStatus.UNAVAILABLE, hint = UNAVAILABLE_HINT)
        else -> ToolResult.fail(VehicleControlStatus.FAILED, hint = FAILED_HINT)
    }

    private fun denied(reason: GateDenyReason): ToolResult = when (reason) {
        GateDenyReason.NOT_IN_AUTOMATION ->
            ToolResult.fail(VehicleControlStatus.NOT_IN_AUTOMATION, hint = AUTOMATION_HINT)
        GateDenyReason.INVALID_TARGET -> ToolResult.fail(VehicleControlStatus.FAILED, hint = FAILED_HINT)
        GateDenyReason.CONFIRMATION_VISIBLE ->
            ToolResult.fail(VehicleControlStatus.FAILED, hint = CONFIRMATION_OPEN_HINT)
    }

    /** A dangerous catalog command resolves to the same Chinese command the dispatcher gates. */
    private fun isDangerous(cmd: AgentCommandCatalog.Cmd): Boolean {
        if (cmd.value != null) return false
        val resolved = AgentCommandCatalog.resolve(cmd.id, null) ?: return false
        return ActionDispatcher.isDangerousAction(ActionDef(command = resolved, displayName = resolved))
    }

    private companion object {
        const val OWN = "_own_"

        /** The driver's window and seat commands, renamed to the speaker's own. */
        val OWN_COMMANDS: List<String> = "_${SpeakerSeat.DRIVER.wire}_".let { driver ->
            AgentCommandCatalog.ALL.map { it.id }.filter { driver in it }.map { it.replace(driver, OWN) }
        }

        /** The catalog command [command] stands for when [speaker] asked; other ids stay as they are. */
        fun forSpeaker(command: String, speaker: SpeakerSeat?): String =
            command.replace(OWN, "_${(speaker ?: SpeakerSeat.DRIVER).wire}_")

        /** Dangerous-command confirmation hint: cards on name the card tap; cards off only the voice answer. */
        const val CONFIRMATION_HINT =
            "Ask the driver to confirm this command aloud and wait; a yes or a tap on the card confirms. " +
                "After a yes, call again with the same arguments."
        const val CONFIRMATION_VOICE_HINT =
            "Ask the driver to confirm this command aloud and wait; a yes confirms. " +
                "After a yes, call again with the same arguments."
        const val AUTOMATION_HINT = "Dangerous car commands cannot run automatically. Tell the driver to ask directly."
        const val CONFIRMATION_OPEN_HINT =
            "Another confirmation is already open. Ask the driver to answer it first; this command did not run."
        const val PERMISSION_HINT =
            "The car refused the command right now (for example while moving). Do not claim it ran; tell the driver."
        const val UNSUPPORTED_HINT = "The car does not support that command. Tell the driver."
        const val UNAVAILABLE_HINT = "The car did not answer. Do not claim the command ran; tell the driver."
        const val FAILED_HINT = "The command failed. Do not claim it worked; tell the driver."
    }
}
