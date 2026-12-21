package com.bydmate.app.assistant.capabilities.weather

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject

/** Wire statuses of `get_weather` (Section 4.7, Appendix A). */
enum class WeatherStatus {
    FOUND,
    NOT_FOUND,
    NO_LOCATION,

    /**
     * The active route's destination is unknown (hidden by the navigator) and it has no current
     * target; ask the driver for a town or use here.
     */
    DESTINATION_UNKNOWN,
    KEY_MISSING,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `get_weather`: weather now and forecast up to 7 days (Section 4.7, Appendix A).
 *
 * A report is registered as a detail weather entity and returned as `w<n>` through
 * [ModelViews.weatherView]; `show_card{w<n>}` shows it. A lookup never draws. An active route
 * whose destination the navigator hides falls back to the route's current target; when neither is
 * known it fails `destination_unknown` with a hint to ask the driver for a town or use `here`.
 */
class GetWeatherTool @Inject constructor(
    private val weather: WeatherPort,
) : Tool {
    override val name: String = "get_weather"

    override val description: String =
        "Weather now and forecast up to 7 days. Returns a weather ref (e.g. w1) for show_card."

    override val schema: ToolSchema = ToolSchema {
        string("where", "here (default), destination, home, work or a place name", maxLength = 80)
        string("when", "now (default), today, tonight, tomorrow, a weekday or a date", maxLength = 40)
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 8_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val request = WeatherRequest(
            where = args.string("where")?.trim()?.takeIf { it.isNotEmpty() },
            whenText = args.string("when")?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (val outcome = weather.report(request)) {
            is WeatherOutcome.Failure -> failure(outcome.reason)
            is WeatherOutcome.Found -> foundResult(outcome.report, scope)
        }
    }

    private fun foundResult(report: WeatherReport, scope: CapabilityScope): ToolResult {
        val ref = scope.entities.allocate(EntityKind.WEATHER)
        val entity = Entity.Weather(
            ref = ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance(name, report.backend, scope.turnId),
            location = report.location,
            now = report.now,
            forecast = report.forecast,
        )
        scope.entities.put(entity)
        return ToolResult.ok(WeatherStatus.FOUND, "weather" to ModelViews.weatherView(entity).toPayload())
    }

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(WeatherStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        PortFailure.NO_LOCATION -> ToolResult.fail(WeatherStatus.NO_LOCATION, hint = NO_LOCATION_HINT)
        PortFailure.DESTINATION_UNKNOWN ->
            ToolResult.fail(WeatherStatus.DESTINATION_UNKNOWN, hint = DESTINATION_UNKNOWN_HINT)
        PortFailure.KEY_MISSING -> ToolResult.fail(WeatherStatus.KEY_MISSING)
        PortFailure.TIMEOUT -> ToolResult.fail(WeatherStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(WeatherStatus.UNAVAILABLE)
        else -> ToolResult.fail(WeatherStatus.FAILED)
    }

    private companion object {
        const val NOT_FOUND_HINT = "No weather was found for that place. Ask the driver for a town or use here."
        const val NO_LOCATION_HINT = "The car's location is unknown. Ask the driver for a town."
        const val DESTINATION_UNKNOWN_HINT =
            "The active route's destination is hidden by the navigator. Ask the driver for a town or use here."
    }
}
