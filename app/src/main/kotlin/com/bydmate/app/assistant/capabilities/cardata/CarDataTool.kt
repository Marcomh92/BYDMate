package com.bydmate.app.assistant.capabilities.cardata

import com.bydmate.app.assistant.ports.CarDataOutcome
import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.CarDataRequest
import com.bydmate.app.assistant.ports.DataField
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

/** Wire statuses of `car_data` (Section 4.7, Appendix A). */
enum class CarDataStatus {
    RESULT,
    NOT_FOUND,
    UNSUPPORTED,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `car_data`: reads recorded trips, consumption, charging sessions and statistics through
 * [CarDataPort] (Section 4.7, Appendix A).
 *
 * The result carries `fields` (summary figures), `rows` (per-trip or per-charge lists of fields)
 * and an optional `note`; each field is `{label, value, unit?}`, in English. `period` defaults to
 * `this_week`; `recent_trips` ignores it and `charges` lists all recent charges when it is
 * omitted, while `stats_week`/`stats_month` always cover the last 7/30 days. A `not_found` failure
 * means the period has no recorded data, and an unsupported query or malformed period returns
 * `unsupported`.
 */
class CarDataTool @Inject constructor(
    private val carData: CarDataPort,
) : Tool {
    override val name: String = "car_data"

    override val description: String =
        "History recorded by BYDMate: trips, consumption, charging sessions and costs, weekly or " +
            "monthly statistics. Use for past trips, charges or statistics; live values are in " +
            "vehicle_status."

    override val schema: ToolSchema = ToolSchema {
        enumString("query", QUERIES)
        string(
            "period",
            "today, yesterday, this_week (default), last_week, this_month, last_month or YYYY-MM-DD..YYYY-MM-DD",
            maxLength = 40,
        )
        required("query")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 10_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val query = args.enumValue("query")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.invalidArgs("query is required.")
        val request = CarDataRequest(
            query = query,
            period = args.string("period")?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (val outcome = carData.query(request)) {
            is CarDataOutcome.Failure -> failure(outcome.reason)
            is CarDataOutcome.Result -> result(outcome)
        }
    }

    private fun result(outcome: CarDataOutcome.Result): ToolResult = ToolResult.ok(
        CarDataStatus.RESULT,
        "fields" to outcome.fields.takeIf { it.isNotEmpty() }?.map(::fieldPayload),
        "rows" to outcome.rows.takeIf { it.isNotEmpty() }?.map { row -> row.map(::fieldPayload) },
        "note" to outcome.note?.takeIf { it.isNotBlank() },
    )

    private fun fieldPayload(field: DataField): Map<String, Any?> = linkedMapOf(
        "label" to field.label,
        "value" to field.value,
        "unit" to field.unit,
    )

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(CarDataStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        PortFailure.UNSUPPORTED -> ToolResult.fail(CarDataStatus.UNSUPPORTED, hint = UNSUPPORTED_HINT)
        PortFailure.TIMEOUT -> ToolResult.fail(CarDataStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(CarDataStatus.UNAVAILABLE, hint = FAILED_HINT)
        else -> ToolResult.fail(CarDataStatus.FAILED, hint = FAILED_HINT)
    }

    private companion object {
        val QUERIES = listOf(
            "recent_trips",
            "trips_summary",
            "charges",
            "charging_summary",
            "consumption",
            "stats_week",
            "stats_month",
        )
        const val NOT_FOUND_HINT = "No data was recorded for that period. Tell the driver."
        const val UNSUPPORTED_HINT =
            "That query or period is not supported. Ask for today, yesterday, this_week, last_week, " +
                "this_month, last_month or a YYYY-MM-DD..YYYY-MM-DD range."
        const val FAILED_HINT = "The trip history could not be read. Do not invent numbers; tell the driver."
    }
}
