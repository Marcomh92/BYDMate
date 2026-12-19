package com.bydmate.app.assistant.capabilities.system

import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SystemOutcome
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.SystemRequest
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
import javax.inject.Inject

/** Wire statuses of `system_control` (Section 4.7, Appendix A). */
enum class SystemControlStatus {
    DONE,
    NEEDS_CONFIRMATION,
    AMBIGUOUS,
    NOT_FOUND,
    UNSUPPORTED,
    UNAVAILABLE,
    NOT_ALLOWED,
    BLOCKED,
    FAILED,
}

/**
 * `system_control`: head-unit functions — apps, split screen, home/back, screen backlight, theme,
 * guard mode (sentry), hotspot and cluster projection (Section 4.7, Appendix A).
 *
 * Turning the guard mode off is a dangerous command (AV-04): it passes the sensitive-action gate
 * first, so it needs a confirmation card or an earlier confirmation, is denied in automation turns,
 * and never runs on a first unconfirmed request. Everything else goes straight to [SystemPort].
 */
class SystemControlTool @Inject constructor(
    private val system: SystemPort,
) : Tool {
    override val name: String = "system_control"

    override val description: String =
        "Head-unit functions: open_app and split_screen (target: app name), home, back, screen " +
            "(value: brightness 0-100 or off), theme (day, night, auto), sentry, hotspot and cluster " +
            "(value: on or off). Turning sentry off returns needs_confirmation: ask, and after a " +
            "yes call again with the same arguments."

    override val schema: ToolSchema = ToolSchema {
        enumString(
            "action",
            listOf("open_app", "split_screen", "home", "back", "screen", "theme", "sentry", "hotspot", "cluster"),
        )
        string("target", maxLength = 60)
        string("value", maxLength = 20)
        required("action")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val action = args.enumValue("action")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("action is required.")
        val value = args.string("value")?.trim()?.takeIf { it.isNotEmpty() }
        if (action == ACTION_SENTRY && isOff(value)) {
            val gateResult = checkSentryOffGate(ctx)
            if (gateResult != null) return gateResult
        }
        val request = SystemRequest(
            action = action,
            target = args.string("target")?.trim()?.takeIf { it.isNotEmpty() },
            value = value,
        )
        return when (val outcome = system.perform(request)) {
            is SystemOutcome.Done -> doneResult(outcome.detail)
            is SystemOutcome.Failure -> failure(outcome.reason)
        }
    }

    /**
     * The service reports several matching apps as a [SystemOutcome.Done] detail behind
     * [AMBIGUOUS_APPS_PREFIX] (the port has no ambiguous outcome); it becomes an `ambiguous`
     * failure naming the candidates so the model can ask which one. Other details are a plain done.
     */
    private fun doneResult(detail: String?): ToolResult =
        if (detail != null && detail.startsWith(AMBIGUOUS_APPS_PREFIX)) {
            val candidates = detail.removePrefix(AMBIGUOUS_APPS_PREFIX).replace(CANDIDATE_SEPARATOR, ", ")
            ToolResult.fail(
                SystemControlStatus.AMBIGUOUS,
                hint = "Several apps match: $candidates. Nothing was launched; ask the driver which one.",
            )
        } else {
            ToolResult.ok(SystemControlStatus.DONE, "detail" to detail)
        }

    /** Runs the sensitive-action gate for turning the guard mode off; null means it may proceed. */
    private fun checkSentryOffGate(ctx: ToolContext): ToolResult? {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val gateCtx = GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = scope.confirmAllCalls,
            tappedCard = scope.tappedCard,
        )
        val target = ActionTarget.VehicleCommand(command = ACTION_SENTRY, value = VALUE_OFF)
        return when (val decision = scope.gate.check(SensitiveActionKind.VEHICLE_COMMAND, target, gateCtx)) {
            is GateDecision.Denied -> denied(decision.reason)
            is GateDecision.ConfirmationRequired -> ToolResult.ok(
                SystemControlStatus.NEEDS_CONFIRMATION,
                "action" to ACTION_SENTRY,
                hint = if (ctx.cardsEnabled) SENTRY_OFF_HINT else SENTRY_OFF_VOICE_HINT,
            )
            GateDecision.Allowed -> null
        }
    }

    private fun denied(reason: GateDenyReason): ToolResult = when (reason) {
        GateDenyReason.NOT_IN_AUTOMATION -> ToolResult.fail(
            SystemControlStatus.NOT_ALLOWED,
            hint = "Turns launched by automation cannot turn the guard off.",
        )
        GateDenyReason.INVALID_TARGET -> ToolResult.fail(
            SystemControlStatus.FAILED,
            hint = "The guard mode was not changed. Tell the driver.",
        )
        GateDenyReason.CONFIRMATION_VISIBLE -> ToolResult.fail(
            SystemControlStatus.FAILED,
            hint = "Another confirmation is already open. Ask the driver to answer it first; the guard mode was not changed.",
        )
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(
            SystemControlStatus.NOT_FOUND,
            hint = "No app or saved split-screen pair matched that name on this car. Ask the " +
                "driver for the exact app name.",
        )
        PortFailure.UNSUPPORTED -> ToolResult.fail(
            SystemControlStatus.UNSUPPORTED,
            hint = "Tell the driver this function is not available on this car.",
        )
        PortFailure.UNAVAILABLE -> ToolResult.fail(
            SystemControlStatus.UNAVAILABLE,
            hint = "The car service is busy or restarting. Tell the driver to try again in a minute.",
        )
        // Only the screen-off speed check fails with PERMISSION_DENIED (moving or unknown speed).
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(
            SystemControlStatus.BLOCKED,
            hint = "The screen stays on: turning it off is blocked while the car is moving or its " +
                "speed could not be read. Do not claim it turned off; tell the driver.",
        )
        else -> ToolResult.fail(
            SystemControlStatus.FAILED,
            hint = "The command did not run. Do not claim it worked; tell the driver.",
        )
    }

    private fun isOff(raw: String?): Boolean = when (raw?.trim()?.lowercase()) {
        VALUE_OFF, "false" -> true
        else -> false
    }

    private companion object {
        const val ACTION_SENTRY = "sentry"
        const val VALUE_OFF = "off"

        /** Prefix of the service's ambiguous-apps detail sentinel; mirrored in `SystemService`. */
        const val AMBIGUOUS_APPS_PREFIX = "ambiguous_apps:"
        const val CANDIDATE_SEPARATOR = "|"

        /** Guard-off confirmation hint: cards on name the card tap; cards off only the voice answer. */
        const val SENTRY_OFF_HINT = "Ask \"Turn the guard off?\" and wait; a yes or a tap confirms."
        const val SENTRY_OFF_VOICE_HINT = "Ask \"Turn the guard off?\" and wait; a yes confirms."
    }
}
