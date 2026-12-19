package com.bydmate.app.assistant.ports

/** A live-state topic `vehicle_status` can ask about (Section 4.7). */
enum class VehicleTopic {
    BATTERY,
    CHARGING,
    CLIMATE,
    DOORS_WINDOWS,
    TIRES,
    HEALTH,
    ADAS,

    /** Fuel readings on hybrids; never invented for a fully electric car. */
    FUEL,
}

/** One labelled reading of a vehicle topic; [label] and [value] are model-facing English. */
data class VehicleReading(val label: String, val value: String, val unit: String? = null)

/** Outcome of a vehicle status request. */
sealed interface VehicleStatusOutcome {
    data class Snapshot(val topics: Map<VehicleTopic, List<VehicleReading>>) : VehicleStatusOutcome

    data class Failure(val reason: PortFailure) : VehicleStatusOutcome
}

/** Outcome of executing one allow-listed comfort command (`AgentCommandCatalog` id). */
sealed interface VehicleCommandOutcome {
    data class Applied(val detail: String? = null) : VehicleCommandOutcome

    data class Failure(val reason: PortFailure) : VehicleCommandOutcome
}

/**
 * Live vehicle state and comfort commands (Section 4.7; DPP-002 unchanged).
 * Dangerous commands are gated by the `vehicle_control` tool before [execute] is called.
 */
interface VehiclePort {
    suspend fun status(topics: List<VehicleTopic>): VehicleStatusOutcome

    suspend fun execute(command: String, value: String?): VehicleCommandOutcome
}
