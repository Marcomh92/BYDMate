package com.bydmate.app.assistant.ports

/** A history query over recorded trips, consumption, charges or statistics. */
data class CarDataRequest(
    /** Query id from the `car_data.query` catalog (trips, consumption, charges or statistics). */
    val query: String,
    /** Period as the driver gave it (`today`, `this_week`, `YYYY-MM-DD..YYYY-MM-DD`, ...); null means the default. */
    val period: String? = null,
)

/** One labelled value in a car-data answer. */
data class DataField(val label: String, val value: String, val unit: String? = null)

/** Outcome of a car-data query. */
sealed interface CarDataOutcome {
    /** [fields] are summary figures; [rows] are optional per-item lists of fields. */
    data class Result(
        val fields: List<DataField> = emptyList(),
        val rows: List<List<DataField>> = emptyList(),
        val note: String? = null,
    ) : CarDataOutcome

    data class Failure(val reason: PortFailure) : CarDataOutcome
}

/** A manual charging session the car did not record. */
data class ChargeLogRequest(
    val kwh: Double,
    val cost: Double? = null,
    val place: String? = null,
    val whenText: String? = null,
)

/** Outcome of logging a manual charging session. */
sealed interface ChargeLogOutcome {
    data class Logged(val detail: String? = null) : ChargeLogOutcome

    data class Failure(val reason: PortFailure) : ChargeLogOutcome
}

/** History recorded by BYDMate: trips, consumption, charges and statistics (Section 4.7). */
interface CarDataPort {
    suspend fun query(request: CarDataRequest): CarDataOutcome

    suspend fun logCharge(request: ChargeLogRequest): ChargeLogOutcome
}
