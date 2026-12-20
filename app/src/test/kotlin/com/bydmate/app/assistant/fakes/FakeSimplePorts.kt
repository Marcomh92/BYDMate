package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.ports.ActiveRoute
import com.bydmate.app.assistant.ports.AppHelpOutcome
import com.bydmate.app.assistant.ports.AppHelpPort
import com.bydmate.app.assistant.ports.AutomationGuideOutcome
import com.bydmate.app.assistant.ports.AutomationListOutcome
import com.bydmate.app.assistant.ports.AutomationOutcome
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.AutomationRuleSummary
import com.bydmate.app.assistant.ports.CarDataOutcome
import com.bydmate.app.assistant.ports.CarDataPort
import com.bydmate.app.assistant.ports.CarDataRequest
import com.bydmate.app.assistant.ports.ChargeLogOutcome
import com.bydmate.app.assistant.ports.ChargeLogRequest
import com.bydmate.app.assistant.ports.DataField
import com.bydmate.app.assistant.ports.GeoFix
import com.bydmate.app.assistant.ports.LocationOutcome
import com.bydmate.app.assistant.ports.LocationPort
import com.bydmate.app.assistant.ports.MediaOutcome
import com.bydmate.app.assistant.ports.MediaPort
import com.bydmate.app.assistant.ports.MediaRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.RouteStatusOutcome
import com.bydmate.app.assistant.ports.RouteStatusPort
import com.bydmate.app.assistant.ports.SystemOutcome
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.SystemRequest
import com.bydmate.app.assistant.ports.TravelTimeEstimate
import com.bydmate.app.assistant.ports.TravelTimeOutcome
import com.bydmate.app.assistant.ports.TravelTimePort
import com.bydmate.app.assistant.ports.TravelTimeRequest
import com.bydmate.app.assistant.ports.VehicleCommandOutcome
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.ports.VehicleReading
import com.bydmate.app.assistant.ports.VehicleStatusOutcome
import com.bydmate.app.assistant.ports.VehicleTopic
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherPort
import com.bydmate.app.assistant.ports.WeatherReport
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.assistant.ports.WebSearchItem
import com.bydmate.app.assistant.ports.WebSearchOutcome
import com.bydmate.app.assistant.ports.WebSearchPort
import com.bydmate.app.assistant.ports.WebSearchRequest
import kotlinx.coroutines.delay

/** Deterministic [WeatherPort]: one fixed report; a named [WeatherRequest.where] renames it. */
class FakeWeatherPort(
    var report: WeatherReport = Section5Fixtures.weatherReport,
) : WeatherPort {

    var failure: PortFailure? = null
    var delayMs: Long = 0L

    val requests: MutableList<WeatherRequest> = mutableListOf()

    override suspend fun report(request: WeatherRequest): WeatherOutcome {
        requests += request
        if (delayMs > 0) delay(delayMs)
        failure?.let { return WeatherOutcome.Failure(it) }
        val where = request.where?.trim()?.takeIf { it.isNotEmpty() && it != "here" }
        val effective = if (where != null) report.copy(location = where) else report
        return WeatherOutcome.Found(effective)
    }
}

/** Deterministic [LocationPort]: a fixed fix (Damrak, Amsterdam) or the configured failure. */
class FakeLocationPort(
    var fix: GeoFix? = GeoFix(lat = 52.374, lon = 4.899),
) : LocationPort {

    var failure: PortFailure? = null

    override suspend fun currentFix(): LocationOutcome {
        failure?.let { return LocationOutcome.Failure(it) }
        val current = fix ?: return LocationOutcome.Failure(PortFailure.NO_LOCATION)
        return LocationOutcome.Fix(current)
    }
}

/** Deterministic [RouteStatusPort]: returns the configured [outcome] verbatim. */
class FakeRouteStatusPort(
    var outcome: RouteStatusOutcome = RouteStatusOutcome.None,
) : RouteStatusPort {

    override suspend fun current(): RouteStatusOutcome = outcome

    fun showRoute(route: ActiveRoute = Section5Fixtures.activeRoute) {
        outcome = RouteStatusOutcome.Active(route)
    }
}

/**
 * Deterministic [TravelTimePort]: 24 min to Kerkstraat/Home, 6 min to an Albert Heijn
 * label, 10 min anywhere else; requests are recorded.
 */
class FakeTravelTimePort : TravelTimePort {

    var failure: PortFailure? = null

    /** Virtual delay before answering; lets budget tests park the estimate past a deadline. */
    var delayMs: Long = 0L

    /** When set, thrown instead of answering; exercises the catch around the assessment. */
    var throwOnEstimate: Throwable? = null

    val requests: MutableList<TravelTimeRequest> = mutableListOf()

    override suspend fun estimate(request: TravelTimeRequest): TravelTimeOutcome {
        requests += request
        if (delayMs > 0) delay(delayMs)
        throwOnEstimate?.let { throw it }
        failure?.let { return TravelTimeOutcome.Failure(it) }
        val label = request.destination.label
        val estimate = when {
            label.contains("Kerkstraat") || label.startsWith("Home") ->
                TravelTimeEstimate(minutes = 24, km = 18.5, rangeOk = true, arrivalBatteryPct = 58)
            label.contains("Albert Heijn") ->
                TravelTimeEstimate(minutes = 6, km = 2.1, rangeOk = true, arrivalBatteryPct = 74)
            else -> TravelTimeEstimate(minutes = 10, km = 5.0, rangeOk = true, arrivalBatteryPct = 70)
        }
        return TravelTimeOutcome.Estimate(estimate)
    }
}

/** Deterministic [VehiclePort] over [Section5Fixtures.vehicleReadings]; commands are recorded. */
class FakeVehiclePort(
    var readings: Map<VehicleTopic, List<VehicleReading>> = Section5Fixtures.vehicleReadings,
) : VehiclePort {

    var statusFailure: PortFailure? = null
    var executeFailure: PortFailure? = null

    val executedCommands: MutableList<Pair<String, String?>> = mutableListOf()

    override suspend fun status(topics: List<VehicleTopic>): VehicleStatusOutcome {
        statusFailure?.let { return VehicleStatusOutcome.Failure(it) }
        return VehicleStatusOutcome.Snapshot(topics = topics.associateWith { readings[it].orEmpty() })
    }

    override suspend fun execute(command: String, value: String?): VehicleCommandOutcome {
        executedCommands += command to value
        executeFailure?.let { return VehicleCommandOutcome.Failure(it) }
        return VehicleCommandOutcome.Applied(detail = "$command${value?.let { " $it" }.orEmpty()}")
    }
}

/** Deterministic [CarDataPort]: fixed summary figures; manual charge logs are recorded. */
class FakeCarDataPort : CarDataPort {

    var result: CarDataOutcome.Result = CarDataOutcome.Result(
        fields = listOf(
            DataField(label = "Trips today", value = "2"),
            DataField(label = "Distance today", value = "18.4", unit = "km"),
        ),
    )
    var failure: PortFailure? = null

    val queries: MutableList<CarDataRequest> = mutableListOf()
    val chargeLogs: MutableList<ChargeLogRequest> = mutableListOf()

    override suspend fun query(request: CarDataRequest): CarDataOutcome {
        queries += request
        failure?.let { return CarDataOutcome.Failure(it) }
        return result
    }

    override suspend fun logCharge(request: ChargeLogRequest): ChargeLogOutcome {
        chargeLogs += request
        failure?.let { return ChargeLogOutcome.Failure(it) }
        return ChargeLogOutcome.Logged(detail = "Logged ${request.kwh} kWh")
    }
}

/** Recording [MediaPort]: every request succeeds with the action as detail. */
class FakeMediaPort : MediaPort {

    var failure: PortFailure? = null

    val requests: MutableList<MediaRequest> = mutableListOf()

    override suspend fun perform(request: MediaRequest): MediaOutcome {
        requests += request
        failure?.let { return MediaOutcome.Failure(it) }
        return MediaOutcome.Done(detail = request.action)
    }
}

/** Recording [SystemPort]: every request succeeds with the action as detail. */
class FakeSystemPort : SystemPort {

    var failure: PortFailure? = null

    val requests: MutableList<SystemRequest> = mutableListOf()

    override suspend fun perform(request: SystemRequest): SystemOutcome {
        requests += request
        failure?.let { return SystemOutcome.Failure(it) }
        return SystemOutcome.Done(detail = request.action)
    }
}

/** Deterministic [WebSearchPort]: one untrusted roadworks item unless reconfigured. */
class FakeWebSearchPort(
    var items: List<WebSearchItem> = listOf(
        WebSearchItem(
            title = "Roadworks on the A10",
            source = "rijkswaterstaat.nl",
            age = "2 days",
            snippet = "Expect delays near Amsterdam this evening.",
        ),
    ),
) : WebSearchPort {

    var failure: PortFailure? = null

    val requests: MutableList<WebSearchRequest> = mutableListOf()

    override suspend fun search(request: WebSearchRequest): WebSearchOutcome {
        requests += request
        failure?.let { return WebSearchOutcome.Failure(it) }
        return WebSearchOutcome.Results(items = items, backend = BACKEND)
    }

    companion object {
        const val BACKEND: String = "fake-web"
    }
}

/** Deterministic [AutomationPort] with two editable rules; created specs are recorded. */
class FakeAutomationPort(
    rules: List<AutomationRuleSummary> = listOf(
        AutomationRuleSummary(id = "r1", name = "Morning lights", enabled = true, description = "Turn the lights on"),
        AutomationRuleSummary(id = "r2", name = "Charge at night", enabled = false),
    ),
) : AutomationPort {

    var failure: PortFailure? = null

    val rules: MutableList<AutomationRuleSummary> = rules.toMutableList()
    val createdSpecs: MutableList<String> = mutableListOf()
    val ranIds: MutableList<String> = mutableListOf()

    override suspend fun list(): AutomationListOutcome {
        failure?.let { return AutomationListOutcome.Failure(it) }
        return AutomationListOutcome.Rules(rules.toList())
    }

    override suspend fun run(id: String): AutomationOutcome {
        failure?.let { return AutomationOutcome.Failure(it) }
        if (rules.none { it.id == id }) return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        ranIds += id
        return AutomationOutcome.Done(detail = "ran $id")
    }

    override suspend fun setEnabled(id: String, enabled: Boolean): AutomationOutcome {
        failure?.let { return AutomationOutcome.Failure(it) }
        val index = rules.indexOfFirst { it.id == id }
        if (index < 0) return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        rules[index] = rules[index].copy(enabled = enabled)
        return AutomationOutcome.Done(detail = "$id ${if (enabled) "enabled" else "disabled"}")
    }

    override suspend fun builderGuide(): AutomationGuideOutcome {
        failure?.let { return AutomationGuideOutcome.Failure(it) }
        return AutomationGuideOutcome.Guide(
            text = "Create a rule with a trigger and an action.",
            savedPlaces = listOf("Home", "Work"),
        )
    }

    override suspend fun create(specJson: String): AutomationOutcome {
        failure?.let { return AutomationOutcome.Failure(it) }
        createdSpecs += specJson
        return AutomationOutcome.Done(detail = "created")
    }
}

/** Deterministic [AppHelpPort]: canned answers for the `changelog`/`status` topics. */
class FakeAppHelpPort : AppHelpPort {

    var failure: PortFailure? = null

    override suspend fun help(topic: String): AppHelpOutcome {
        failure?.let { return AppHelpOutcome.Failure(it) }
        val text = when (topic.trim().lowercase(java.util.Locale.ROOT)) {
            "changelog" -> "Changelog: cards, memory and call confirmations were reworked."
            "status" -> "Status: connected, location available."
            else -> "Help about ${topic.trim()}."
        }
        return AppHelpOutcome.Answer(text)
    }
}
