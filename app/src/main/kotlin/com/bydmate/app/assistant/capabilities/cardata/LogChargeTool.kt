package com.bydmate.app.assistant.capabilities.cardata

import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.ChargeLogOutcome
import com.bydmate.app.assistant.ports.ChargeLogRequest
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

/** Wire statuses of `log_charge` (Section 4.7, Appendix A). */
enum class LogChargeStatus {
    LOGGED,
    FAILED,
}

/**
 * `log_charge`: records a manual charging session through [CarDataPort.logCharge]
 * (Section 4.7, Appendix A; ports the v1 `add_charge` tool).
 *
 * `kwh` is required; `cost` fixes the price by hand when given, otherwise the stored tariffs price
 * the session. `when` accepts `yesterday` or a `YYYY-MM-DD` date; anything else fails with a hint
 * to ask the driver, and omitting it logs the session now. `place` is recognised but the charge
 * log has no place column, so a session logged with a place returns `place_stored:false` and a
 * hint not to tell the driver the place was recorded. A successful result carries a `detail` with
 * the stored cost in the configured currency.
 */
class LogChargeTool @Inject constructor(
    private val carData: CarDataPort,
) : Tool {
    override val name: String = "log_charge"

    override val description: String =
        "Log a charging session the car did not record, e.g. at home. Give kwh; cost is the total " +
            "price when known; when is yesterday or YYYY-MM-DD (omit for now); place is not stored."

    override val schema: ToolSchema = ToolSchema {
        number("kwh", minimum = 0.1, maximum = 200.0)
        number("cost", minimum = 0.0)
        string("place", "Where the driver charged; not stored with the session", maxLength = 60)
        string("when", "yesterday or YYYY-MM-DD; omit for now", maxLength = 40)
        required("kwh")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.ACT,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val kwh = args.double("kwh") ?: return ToolResult.invalidArgs("kwh is required.")
        val request = ChargeLogRequest(
            kwh = kwh,
            cost = args.double("cost"),
            place = args.string("place")?.trim()?.takeIf { it.isNotEmpty() },
            whenText = args.string("when")?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (val outcome = carData.logCharge(request)) {
            is ChargeLogOutcome.Logged -> logged(outcome, request.place != null)
            is ChargeLogOutcome.Failure -> failure(outcome.reason)
        }
    }

    private fun logged(outcome: ChargeLogOutcome.Logged, hasPlace: Boolean): ToolResult =
        if (hasPlace) {
            ToolResult.ok(
                LogChargeStatus.LOGGED,
                "detail" to outcome.detail,
                "place_stored" to false,
                hint = PLACE_HINT,
            )
        } else {
            ToolResult.ok(LogChargeStatus.LOGGED, "detail" to outcome.detail)
        }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.UNSUPPORTED -> ToolResult.fail(LogChargeStatus.FAILED, hint = WHEN_HINT)
        else -> ToolResult.fail(LogChargeStatus.FAILED, hint = FAILED_HINT)
    }

    private companion object {
        const val WHEN_HINT =
            "The session was not saved: when must be yesterday or a YYYY-MM-DD date. Ask the driver " +
                "which day, or omit when to log it now. Do not claim it was saved."
        const val PLACE_HINT =
            "The session was saved without the place: the charge log has no place field. " +
                "Do not tell the driver the place was recorded."
        const val FAILED_HINT =
            "The charging session was not saved. Do not claim it was; tell the driver."
    }
}
