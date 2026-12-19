package com.bydmate.app.assistant.capabilities.vehicle

import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.ports.VehicleReading
import com.bydmate.app.assistant.ports.VehicleStatusOutcome
import com.bydmate.app.assistant.ports.VehicleTopic
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.enumItem
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import java.util.Locale
import javax.inject.Inject

/** Wire statuses of `vehicle_status` (Section 4.7). */
enum class VehicleStateStatus {
    SNAPSHOT,
    UNAVAILABLE,
    FAILED,
}

/**
 * `vehicle_status`: the car's live state by topic through [VehiclePort] (Section 4.7, Appendix A).
 *
 * Each requested topic returns a list of `{label, value, unit?}` readings; a field the car does
 * not report is absent rather than guessed. Hybrids add the `fuel` topic to the schema, so the
 * schema reflects the car's powertrain. The schema is read when the tool offer is built: `fuel`
 * appears once [VehicleKindMonitor] has loaded and confirmed the car as a hybrid, and before that
 * a fuel request is rejected like any value outside the enum.
 */
class VehicleStatusTool internal constructor(
    private val vehicle: VehiclePort,
    private val isHybrid: () -> Boolean,
) : Tool {
    @Inject
    constructor(vehicle: VehiclePort, vehicleKind: VehicleKindMonitor) : this(
        vehicle,
        { vehicleKind.kind.value == VehicleKind.HYBRID },
    )

    override val name: String = "vehicle_status"

    override val description: String =
        "The car's live state by topic: battery (charge, range, consumption), charging, climate, " +
            "doors_windows, tires, health (warnings, 12 V battery), adas, and fuel on hybrids. " +
            "<context> already has charge and range, so call this for details or another topic."

    override val schema: ToolSchema
        get() = ToolSchema {
            array("topics", enumItem(topicNames()), minItems = 1)
            required("topics")
        }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = 10_000L,
        automation = ToolAutomation.ALLOWED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val topics = args.strings("topics").orEmpty().mapNotNull(::parseTopic).distinct()
        if (topics.isEmpty()) return ToolResult.invalidArgs("Give at least one topic from the schema.")
        if (VehicleTopic.FUEL in topics && !isHybrid()) {
            return ToolResult.invalidArgs("fuel is only reported by hybrid cars.")
        }
        return when (val outcome = vehicle.status(topics)) {
            is VehicleStatusOutcome.Failure -> failure(outcome.reason)
            is VehicleStatusOutcome.Snapshot -> snapshot(outcome.topics)
        }
    }

    private fun snapshot(topics: Map<VehicleTopic, List<VehicleReading>>): ToolResult {
        val payload = LinkedHashMap<String, Any?>()
        for ((topic, readings) in topics) {
            payload[topic.name.lowercase(Locale.ROOT)] = readings.map(::readingPayload)
        }
        return ToolResult.ok(VehicleStateStatus.SNAPSHOT, "topics" to payload)
    }

    private fun readingPayload(reading: VehicleReading): Map<String, Any?> = linkedMapOf(
        "label" to reading.label,
        "value" to reading.value,
        "unit" to reading.unit,
    )

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.UNAVAILABLE -> ToolResult.fail(VehicleStateStatus.UNAVAILABLE, hint = UNAVAILABLE_HINT)
        else -> ToolResult.fail(VehicleStateStatus.FAILED, hint = FAILED_HINT)
    }

    private fun topicNames(): List<String> =
        BASE_TOPICS + if (isHybrid()) listOf(TOPIC_FUEL) else emptyList()

    private fun parseTopic(name: String): VehicleTopic? = when (name) {
        "battery" -> VehicleTopic.BATTERY
        "charging" -> VehicleTopic.CHARGING
        "climate" -> VehicleTopic.CLIMATE
        "doors_windows" -> VehicleTopic.DOORS_WINDOWS
        "tires" -> VehicleTopic.TIRES
        "health" -> VehicleTopic.HEALTH
        "adas" -> VehicleTopic.ADAS
        "fuel" -> VehicleTopic.FUEL
        else -> null
    }

    private companion object {
        const val TOPIC_FUEL = "fuel"
        const val UNAVAILABLE_HINT = "The car is not reporting live data right now. Do not invent values; tell the driver."
        const val FAILED_HINT = "The car state could not be read. Do not invent values; tell the driver."
        val BASE_TOPICS = listOf("battery", "charging", "climate", "doors_windows", "tires", "health", "adas")
    }
}
