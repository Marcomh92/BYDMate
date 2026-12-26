package com.bydmate.app.data.charging

import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists the last-known autoservice state snapshot so that runCatchUp can
 * detect SOC / capacity changes across DiLink power-cycles.
 *
 * Replaces ChargingBaselineStore (v2.4.16 and earlier used lifetime_kwh as the
 * baseline signal; v2.4.17 cascade uses SOC + per-session chargingCapacityKwh).
 *
 * The last known [State] is held in memory because the detector reads it on every
 * vehicle poll tick. This relies on the store being the only writer of its keys
 * while the process lives (a backup restore replaces the DB and restarts the process).
 */
@Singleton
class ChargingStateStore @Inject constructor(
    private val settings: SettingsRepository
) {
    data class State(
        val socPercent: Int?,
        val mileageKm: Float?,
        val capacityKwh: Float?,
        val ts: Long
    )

    // Also serialises load against save: a read that overlaps a write must not
    // leave the old values behind as the cached copy.
    private val mutex = Mutex()
    private var cached: State? = null

    /** Returns the last known state, reading the settings only when no copy is held. */
    suspend fun load(): State = mutex.withLock {
        cached ?: readState().also { cached = it }
    }

    /**
     * Writes the state in one transaction, unconditionally. A null [socPercent] leaves
     * the stored SOC untouched, while a null [mileageKm] or [capacityKwh] clears its value.
     */
    suspend fun save(socPercent: Int?, mileageKm: Float?, capacityKwh: Float?, ts: Long) {
        // Single transactional write: a process kill mid-save must never leave
        // a mixed anchor (new mileage + stale SOC → false odometerMoved at the
        // next catch-up) — audit 2026-06-11.
        val values = buildMap {
            socPercent?.let { put(SettingsRepository.KEY_CHARGING_BASELINE_SOC, it.toString()) }
            put(SettingsRepository.KEY_LAST_MILEAGE_KM, mileageKm?.toString() ?: "")
            put(SettingsRepository.KEY_LAST_CAPACITY_KWH, capacityKwh?.toString() ?: "")
            put(SettingsRepository.KEY_LAST_STATE_TS, ts.toString())
        }
        mutex.withLock {
            // Dropped before writing: a failed or cancelled write must leave no copy.
            cached = null
            settings.setStrings(values)
            // With a null SOC the stored one is unknown here, so the next load re-reads.
            if (socPercent != null) cached = State(socPercent, mileageKm, capacityKwh, ts)
        }
    }

    private suspend fun readState(): State = State(
        socPercent = settings.getChargingBaselineSoc(),
        mileageKm = settings.getLastMileageKm(),
        capacityKwh = settings.getLastCapacityKwh(),
        ts = settings.getLastStateTs()
    )

    /** True when a charge session was observed in progress (gun connected) and
     *  has not yet been reconstructed or dismissed. */
    suspend fun loadChargePending(): Boolean = settings.getChargePending()

    suspend fun setChargePending(pending: Boolean) = settings.setChargePending(pending)
}
