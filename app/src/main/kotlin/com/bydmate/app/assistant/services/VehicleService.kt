package com.bydmate.app.assistant.services

import com.bydmate.app.agent.AgentCommandCatalog
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.VehicleCommandOutcome
import com.bydmate.app.assistant.ports.VehiclePort
import com.bydmate.app.assistant.ports.VehicleReading
import com.bydmate.app.assistant.ports.VehicleStatusOutcome
import com.bydmate.app.assistant.ports.VehicleTopic
import com.bydmate.app.camera.BlindSpotPreferences
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.autoservice.Pm25Reader
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.carstatus.CarStatusReader
import com.bydmate.app.data.charging.AutoserviceChargingDetector
import com.bydmate.app.data.dtc.DtcKind
import com.bydmate.app.data.dtc.DtcParser
import com.bydmate.app.data.dtc.DtcScanRepository
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.nativestack.MotorPresence
import com.bydmate.app.data.nativestack.MotorSplit
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.nativestack.motorSplitPercent
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.tpms.TpmsRepository
import com.bydmate.app.data.tpms.TyreBattery
import com.bydmate.app.data.tpms.TyreWheelStatuses
import com.bydmate.app.data.vehicle.DriveMode
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.domain.battery.BatteryCalibration
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.ui.tech.TyrePressureUnit
import com.bydmate.app.voice.VoiceGate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * [VehiclePort] over the live vehicle snapshot, the battery health repositories and the command
 * dispatcher (Section 4.7, Section 4.9; INV-313/314 unchanged).
 *
 * Reads never invent a value: a topic lists only what [DiParsData] (or its repository) currently
 * reports, and a missing snapshot fails with [PortFailure.UNAVAILABLE]. Commands resolve through
 * [AgentCommandCatalog] and run through [ActionDispatcher], so the dispatcher's allowlist and
 * speed gates still apply. The driver's confirmation for dangerous commands happens in the tool
 * layer through the sensitive-action gate before [execute] is called.
 */
@Singleton
class VehicleService @Inject @Suppress("LongParameterList") constructor(
    voiceGate: VoiceGate,
    batteryStateRepository: BatteryStateRepository,
    rangeCalculator: RangeCalculator,
    chargeDao: ChargeDao,
    carStatusReader: CarStatusReader,
    dtcScanRepository: DtcScanRepository,
    tpmsRepository: TpmsRepository,
    pm25Reader: Pm25Reader,
    settingsRepository: SettingsRepository,
    vehicleKindMonitor: VehicleKindMonitor,
    helperClient: HelperClient,
    motorPresence: MotorPresence,
    actionDispatcher: ActionDispatcher,
    blindSpotPreferences: BlindSpotPreferences,
) : VehiclePort {
    /** Test seam: wall clock for fault-scan ages and battery calibration days. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }
    private val dispatcher = actionDispatcher
    private val gate = voiceGate
    private val statusReader = VehicleStatusReader(
        VehicleSources(
            voiceGate = voiceGate,
            batteryStateRepository = batteryStateRepository,
            rangeCalculator = rangeCalculator,
            chargeDao = chargeDao,
            carStatusReader = carStatusReader,
            dtcScanRepository = dtcScanRepository,
            tpmsRepository = tpmsRepository,
            pm25Reader = pm25Reader,
            settingsRepository = settingsRepository,
            vehicleKindMonitor = vehicleKindMonitor,
            helperClient = helperClient,
            motorPresence = motorPresence,
            blindSpotPreferences = blindSpotPreferences,
            nowMs = { this.nowMs() },
        ),
    )

    override suspend fun status(topics: List<VehicleTopic>): VehicleStatusOutcome = statusReader.read(topics)

    override suspend fun execute(command: String, value: String?): VehicleCommandOutcome {
        val cmd = AgentCommandCatalog.ALL.firstOrNull { it.id == command }
            ?: return VehicleCommandOutcome.Failure(PortFailure.UNSUPPORTED)
        val numeric = if (cmd.value == null) null else value?.trim()?.toIntOrNull()
        val chinese = AgentCommandCatalog.resolve(cmd.id, numeric)
            ?: return VehicleCommandOutcome.Failure(PortFailure.UNSUPPORTED)
        val result = dispatcher.dispatch(
            ActionDef(command = chinese, displayName = chinese, kind = PARAM_KIND),
            data = gate.vehicleSnapshot(),
        )
        return if (result.success) {
            VehicleCommandOutcome.Applied()
        } else {
            VehicleCommandOutcome.Failure(failureOf(result.errorCode))
        }
    }

    /** Maps dispatcher error codes to port failures; raw dispatcher reasons are localized UI text. */
    private fun failureOf(code: String?): PortFailure = when (code) {
        "forbidden", "forbidden_command", "not_supported", "not_equipped" -> PortFailure.UNSUPPORTED
        "speed_unknown", "speed_limit", "park_required", "drive_mode_speed", "state_blocked", "moving_blocked" ->
            PortFailure.PERMISSION_DENIED
        "helper_unreachable" -> PortFailure.UNAVAILABLE
        else -> PortFailure.FAILED
    }

    private companion object {
        const val PARAM_KIND = "param"
    }
}

/** Everything the status readers need, grouped into one dependency bundle. */
internal data class VehicleSources(
    val voiceGate: VoiceGate,
    val batteryStateRepository: BatteryStateRepository,
    val rangeCalculator: RangeCalculator,
    val chargeDao: ChargeDao,
    val carStatusReader: CarStatusReader,
    val dtcScanRepository: DtcScanRepository,
    val tpmsRepository: TpmsRepository,
    val pm25Reader: Pm25Reader,
    val settingsRepository: SettingsRepository,
    val vehicleKindMonitor: VehicleKindMonitor,
    val helperClient: HelperClient,
    val motorPresence: MotorPresence,
    val blindSpotPreferences: BlindSpotPreferences,
    val nowMs: () -> Long,
)

/** Value formatting and small derivations shared by the topic builders. */
internal object VehicleValues {
    fun round1(value: Double): Double = Math.round(value * 10.0) / 10.0

    fun yesNo(value: Boolean): String = if (value) "yes" else "no"

    fun chargingStatus(value: Int?): String? = when (value) {
        null -> null
        0 -> "not connected"
        1 -> "connected, not charging"
        2 -> "charging"
        else -> "unknown"
    }

    fun windMode(value: Int?): String? = when (value) {
        1 -> "face"
        2 -> "face and feet"
        3 -> "feet"
        4 -> "feet and windshield"
        5 -> "windshield"
        else -> null
    }

    fun cruise(value: Int?): String? {
        if (value == null) return null
        return when (value) {
            2 -> "off"
            5 -> "throttle override"
            in 3..7 -> "active"
            else -> "unknown"
        }
    }

    fun gear(value: Int?): String? = when (value) {
        1 -> "P"
        2 -> "R"
        3 -> "N"
        4 -> "D"
        else -> null
    }

    fun workMode(value: Int?): String? = when (value) {
        0 -> "stopped"
        1 -> "EV"
        2 -> "forced EV"
        3 -> "hybrid"
        else -> null
    }

    /** A DM-i reports its own ranges; SOC x capacity would be an invented range there. */
    fun hybridRange(data: DiParsData): HybridRange? {
        val ev = data.evRangeKm?.takeIf { it >= 0 }
        val fuel = data.fuelRangeKm?.takeIf { it >= 0 }
        if (ev == null && fuel == null) return null
        val total = if (ev != null && fuel != null) ev + fuel else null
        return HybridRange(ev, fuel, total)
    }

    data class HybridRange(val evKm: Int?, val fuelKm: Int?, val totalKm: Int?)
}

/**
 * Collects readings in a stable order; a null or blank value is skipped so a topic never lists a
 * field the car did not report.
 */
internal class ReadingList {
    private val items = ArrayList<VehicleReading>()

    fun add(reading: VehicleReading?) {
        if (reading != null) items += reading
    }

    fun add(label: String, value: Any?, unit: String? = null) {
        val text = value?.toString()?.takeIf { it.isNotBlank() } ?: return
        items += VehicleReading(label, text, unit)
    }

    fun build(): List<VehicleReading> = items.toList()
}

/** Builds the readings of one snapshot, except `health`, which [VehicleHealthReader] owns. */
internal class VehicleStatusReader(private val sources: VehicleSources) {
    private val health = VehicleHealthReader(sources)
    private val cabin = VehicleCabinReader(sources)

    suspend fun read(topics: List<VehicleTopic>): VehicleStatusOutcome {
        val snapshot = sources.voiceGate.vehicleSnapshot()
            ?: return VehicleStatusOutcome.Failure(PortFailure.UNAVAILABLE)
        val hybrid = sources.vehicleKindMonitor.kind.value == VehicleKind.HYBRID
        val age = sources.voiceGate.snapshotAgeMs()
            ?.let { VehicleReading("Data age", (it / 1000L).toString(), "s") }
        val readings = LinkedHashMap<VehicleTopic, List<VehicleReading>>()
        for (topic in topics.distinct()) {
            readings[topic] = readingsFor(topic, snapshot, hybrid, age)
        }
        return VehicleStatusOutcome.Snapshot(readings)
    }

    private suspend fun readingsFor(
        topic: VehicleTopic,
        data: DiParsData,
        hybrid: Boolean,
        age: VehicleReading?,
    ): List<VehicleReading> = when (topic) {
        VehicleTopic.BATTERY -> batteryReadings(data, hybrid, age)
        VehicleTopic.HEALTH -> health.read(data, age)
        VehicleTopic.CHARGING -> cabin.chargingReadings(data, age)
        VehicleTopic.CLIMATE -> cabin.climateReadings(data, age)
        VehicleTopic.DOORS_WINDOWS -> cabin.doorsWindowsReadings(data, age)
        VehicleTopic.TIRES -> cabin.tireReadings(data, age)
        VehicleTopic.ADAS -> cabin.adasReadings(data, age)
        VehicleTopic.FUEL -> cabin.fuelReadings(data, hybrid, age)
    }

    private suspend fun batteryReadings(data: DiParsData, hybrid: Boolean, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        out.add("Charge", data.soc, "%")
        out.add("Power", data.power, "kW")
        val state = safeCallCancellable { sources.batteryStateRepository.cached() }
            .getOrNull()?.takeIf { it.autoserviceAvailable }
            ?: safeCallCancellable { sources.batteryStateRepository.refresh() }.getOrNull()
        val soh = state?.sohPercent?.toDouble()
        if (state != null) {
            out.add("Battery health", soh, "%")
            out.add("Lifetime mileage", state.lifetimeKm, "km")
            out.add("Lifetime energy", state.lifetimeKwh, "kWh")
        }
        if (hybrid) {
            // A DM-i reports its own range; SOC x capacity would be an invented range there.
            out.add("Range", VehicleValues.hybridRange(data)?.evKm, "km")
        } else {
            addElectricRange(out, data, soh)
        }
        addBatteryDetails(out, data)
        return out.build()
    }

    private suspend fun addElectricRange(out: ReadingList, data: DiParsData, soh: Double?) {
        val estimate = safeCallCancellable {
            sources.rangeCalculator.estimateDetailed(data.soc, data.totalElecConsumption, data.avgBatTemp)
        }.getOrNull() ?: return
        out.add("Range", estimate.rangeKm.roundToInt(), "km")
        out.add("Battery capacity", estimate.capacityKwh, "kWh")
        out.add("Remaining energy", VehicleValues.round1(estimate.remainingKwh), "kWh")
        out.add("Consumption", VehicleValues.round1(estimate.avgKwhPer100), "kWh/100 km")
        if (soh != null && soh in AutoserviceChargingDetector.SOH_SANITY_MIN..100.0) {
            out.add("Effective capacity", VehicleValues.round1(estimate.capacityKwh * soh / 100.0), "kWh")
        }
    }

    private suspend fun addBatteryDetails(out: ReadingList, data: DiParsData) {
        out.add("Drive mode", driveModeName(data.driveModeTarget, data.driveMode))
        out.add("Work mode", VehicleValues.workMode(data.workMode))
        out.add("12 V voltage", data.voltage12v, "V")
        out.add("Battery temperature avg", data.avgBatTemp, "C")
        out.add("Battery temperature max", data.maxBatTemp, "C")
        out.add("Battery temperature min", data.minBatTemp, "C")
        out.add("Cell voltage min", data.minCellVoltage, "V")
        out.add("Cell voltage max", data.maxCellVoltage, "V")
        val deltaMv = if (data.minCellVoltage != null && data.maxCellVoltage != null) {
            ((data.maxCellVoltage - data.minCellVoltage) * 1000).roundToInt()
        } else {
            null
        }
        out.add("Cell voltage delta", deltaMv, "mV")
        addMotorSplit(out, data)
    }

    private fun addMotorSplit(out: ReadingList, data: DiParsData) {
        when (val split = motorSplitPercent(data.motorCurrentFront, data.motorCurrentRear)) {
            is MotorSplit.Share -> {
                out.add("Front motor share", split.frontPercent, "%")
                out.add("Rear motor share", split.rearPercent, "%")
            }
            MotorSplit.Idle -> out.add("Motor share", "the motors are not pulling right now")
            null -> Unit
        }
    }

    private suspend fun driveModeName(targetFromSnapshot: Int?, fallback: Int?): String? {
        val target = if (targetFromSnapshot != null) {
            SentinelDecoder.decodeInt(targetFromSnapshot)
        } else {
            safeCallCancellable {
                sources.helperClient.read(WriteAllowlist.DRIVE_MODE_DEV, WriteAllowlist.DRIVE_MODE_TARGET_FID)
            }.getOrNull()?.toInt()?.let { SentinelDecoder.decodeInt(it) }
        }
        val name = when (target) {
            null -> null
            DriveMode.TARGET_FLOTATION -> "FLOTATION"
            else -> DriveMode.entries.firstOrNull { it.value == target }?.name
        }
        return name ?: when (fallback) {
            1 -> "ECO"
            2 -> "SPORT"
            3 -> "NORMAL"
            4 -> "SNOW"
            else -> null
        }
    }
}

/** Builds the snapshot-only topics: charging, climate, doors_windows, tires, adas and fuel. */
internal class VehicleCabinReader(private val sources: VehicleSources) {
    private fun vehicleYesNo(value: Boolean?): String? = value?.let(VehicleValues::yesNo)

    fun chargingReadings(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        val status = VehicleValues.chargingStatus(data.chargingStatus)
        out.add("Charging status", status)
        if (status == STATUS_CHARGING) {
            data.batteryPowerW?.takeIf { it < 0.0 }?.let { watts ->
                out.add("Charging power", VehicleValues.round1(-watts / 1000.0), "kW")
            }
        }
        out.add("Charge", data.soc, "%")
        out.add("Charge gun connected", vehicleYesNo(data.chargeGunState?.let { it >= 2 }))
        out.add("Remaining energy", data.batteryRemainKwh, "kWh")
        out.add("Max charge power", data.bmsMaxChargeKw, "kW")
        out.add("Max discharge power", data.bmsMaxDischargeAllowKw, "kW")
        out.add("HV voltage", data.hvVoltage, "V")
        out.add("HV current", data.hvCurrent, "A")
        return out.build()
    }

    fun climateReadings(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        out.add("AC on", vehicleYesNo(data.acStatus?.let { it == 1 }))
        out.add("Inside temperature", data.insideTemp, "C")
        out.add("Outside temperature", data.exteriorTemp, "C")
        out.add("AC temperature", data.acTemp, "C")
        out.add("Fan level", data.fanLevel)
        out.add("Air direction", VehicleValues.windMode(data.acWindMode))
        out.add("Air recirculation", vehicleYesNo(data.acCirc?.let { it == 1 }))
        out.add("AC auto mode", vehicleYesNo(data.acCtrlMode?.let { it == 0 }))
        out.add("Front defrost", vehicleYesNo(data.acDefrostFront?.let { it == 1 }))
        out.add("Driver seat heating", data.seatHeatDriver)
        out.add("Driver seat ventilation", data.seatVentDriver)
        out.add("Passenger seat heating", data.seatHeatPassenger)
        out.add("Passenger seat ventilation", data.seatVentPassenger)
        return out.build()
    }

    fun doorsWindowsReadings(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        out.add("Doors locked", vehicleYesNo(data.lockFL?.let { it == 2 }))
        val doors = listOf(data.doorFL, data.doorFR, data.doorRL, data.doorRR)
        if (doors.any { it != null }) {
            out.add("Open doors", doors.count { it == 1 })
        }
        out.add("Front left window", data.windowFL, "%")
        out.add("Front right window", data.windowFR, "%")
        out.add("Rear left window", data.windowRL, "%")
        out.add("Rear right window", data.windowRR, "%")
        out.add("Sunroof", data.sunroof, "%")
        out.add("Trunk open", vehicleYesNo(data.trunk?.let { it == 1 }))
        out.add("Front trunk open", vehicleYesNo(data.frontTrunk?.let { it == 1 }))
        out.add("Hood open", vehicleYesNo(data.hood?.let { it == 1 }))
        return out.build()
    }

    suspend fun tireReadings(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        val unit = safeCallCancellable { sources.settingsRepository.getTyrePressureUnit() }
            .getOrDefault(TyrePressureUnit.Unit.BAR)
        val pressures = listOf(data.tirePressFL, data.tirePressFR, data.tirePressRL, data.tirePressRR)
        addTirePressure(out, "Front left", data.tirePressFL, unit)
        addTirePressure(out, "Front right", data.tirePressFR, unit)
        addTirePressure(out, "Rear left", data.tirePressRL, unit)
        addTirePressure(out, "Rear right", data.tirePressRR, unit)
        if (pressures.any { it != null && it < TIRE_WARN_MIN_KPA }) {
            out.add("Tire pressure warning", "one wheel is below normal, warn the driver")
        }
        out.add("Front left tire temperature", data.tyreTempFL, "C")
        out.add("Front right tire temperature", data.tyreTempFR, "C")
        out.add("Rear left tire temperature", data.tyreTempRL, "C")
        out.add("Rear right tire temperature", data.tyreTempRR, "C")
        return out.build()
    }

    private fun addTirePressure(out: ReadingList, label: String, kpa: Int?, unit: TyrePressureUnit.Unit) {
        if (kpa == null) return
        val converted = TyrePressureUnit.convert(kpa / 100.0, unit)
        out.add("$label tire pressure", Math.round(converted * 100.0) / 100.0, unit.name.lowercase())
    }

    fun adasReadings(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        out.add("Cruise control", VehicleValues.cruise(data.cruiseMode))
        out.add("Auto park", vehicleYesNo(data.autoPark?.let { it == 1 }))
        out.add("Rain sensor", vehicleYesNo(data.rain?.let { it == 1 }))
        val blindSpot = safeCallCancellable { sources.blindSpotPreferences.enabled }.getOrNull()
        if (blindSpot != null) {
            out.add("Blind spot cameras", VehicleValues.yesNo(blindSpot))
            if (blindSpot) {
                out.add("Blind spot cameras from speed", sources.blindSpotPreferences.thresholdKmh, "km/h")
            }
        }
        out.add("Speed", data.speed, "km/h")
        out.add("Gear", VehicleValues.gear(data.gear))
        return out.build()
    }

    fun fuelReadings(data: DiParsData, hybrid: Boolean, age: VehicleReading?): List<VehicleReading> {
        if (!hybrid) return emptyList()
        val out = ReadingList()
        out.add(age)
        val range = VehicleValues.hybridRange(data)
        out.add("Fuel level", data.fuelPercent, "%")
        out.add("Fuel range", range?.fuelKm, "km")
        out.add("Total range", range?.totalKm, "km")
        out.add("Fuel amount", data.fuelTotalL?.let(VehicleValues::round1), "L")
        out.add("Engine speed", data.engineRpm, "rpm")
        out.add("Distance on fuel", data.mileageHevKm, "km")
        out.add("Distance on battery", data.mileageEvKm, "km")
        return out.build()
    }

    private companion object {
        const val TIRE_WARN_MIN_KPA = 210
        const val STATUS_CHARGING = "charging"
    }
}

/** Builds the `health` topic: 12 V battery, maintenance, fault codes, tyre sensors, calibration, motors and air. */
internal class VehicleHealthReader(private val sources: VehicleSources) {
    suspend fun read(data: DiParsData, age: VehicleReading?): List<VehicleReading> {
        val out = ReadingList()
        out.add(age)
        out.add("12 V voltage", data.voltage12v, "V")
        out.add("Key fob battery", when (data.keyBatteryStatus) {
            0 -> "ok"
            null -> null
            else -> "low"
        })
        val now = sources.nowMs()
        maintenance(out)
        diagnostics(out, now)
        tpms(out)
        batteryCalibration(out, data, now)
        motors(out, data)
        air(out)
        return out.build()
    }

    private suspend fun maintenance(out: ReadingList) {
        val status = safeCallCancellable { sources.carStatusReader.read() }.getOrNull() ?: return
        out.add("Maintenance faults", status.faults)
        out.add("Days to service", status.daysLeft)
        out.add("Distance to service", status.kmLeft, "km")
    }

    private fun diagnostics(out: ReadingList, now: Long) {
        val scan = safeCallCancellable { sources.dtcScanRepository.last.value }.getOrNull() ?: return
        val summary = DtcParser.summarize(scan.results)
        out.add("Fault scan age", ((now - scan.at) / MINUTE_MS).coerceAtLeast(0L), "min")
        out.add(
            "Active fault codes",
            summary.found.filter { it.row.kind == DtcKind.NOW }.map { it.row.code }.distinct().take(MAX_DTC_CODES)
                .joinToString(", "),
        )
        out.add(
            "Stored fault codes",
            summary.found.filter { it.row.kind != DtcKind.NOW }.map { it.row.code }.distinct().take(MAX_DTC_CODES)
                .joinToString(", "),
        )
    }

    private fun tpms(out: ReadingList) {
        val state = safeCallCancellable { sources.tpmsRepository.state.value }.getOrNull() ?: return
        val lastRead = state.lastRead ?: return
        val statuses = TyreWheelStatuses.of(TpmsRepository.slots(lastRead), lastRead.dtcBefore)
        val lowBattery = ArrayList<String>()
        val noSignal = ArrayList<String>()
        statuses.forEachIndexed { index, wheel ->
            val label = WHEEL_LABELS.getOrElse(index) { "W$index" }
            if (wheel.battery == TyreBattery.LOW) lowBattery += label
            if (wheel.heard == false) noSignal += label
        }
        out.add("Tire sensor low battery", lowBattery.joinToString(", "))
        out.add("Tire sensor no signal", noSignal.joinToString(", "))
    }

    private suspend fun batteryCalibration(out: ReadingList, data: DiParsData, now: Long) {
        val charges = safeCallCancellable { sources.chargeDao.getCompletedSince(0L) }.getOrDefault(emptyList())
        val marks = BatteryCalibration.marks(charges)
        out.add("Insulation resistance", data.insulationKohm, "kOhm")
        val deltaMv = if (data.minCellVoltage != null && data.maxCellVoltage != null) {
            ((data.maxCellVoltage - data.minCellVoltage) * 1000).roundToInt()
        } else {
            null
        }
        out.add("Cell voltage delta", deltaMv, "mV")
        out.add("Days since full charge", marks.lastFullChargeTs?.let { BatteryCalibration.daysSince(it, now) })
        out.add("Full charge level", BatteryCalibration.sinceFullChargeLevel(marks.lastFullChargeTs, now)?.name?.lowercase())
        out.add("Days since calibration", marks.lastCalibrationTs?.let { BatteryCalibration.daysSince(it, now) })
        out.add("Calibration level", BatteryCalibration.calibrationLevel(marks.lastCalibrationTs, now)?.name?.lowercase())
    }

    private fun motors(out: ReadingList, data: DiParsData) {
        if (!safeCallCancellable { sources.motorPresence.frontAbsent }.getOrDefault(false)) {
            out.add("Front motor temperature", data.motorTempFront, "C")
            out.add("Front inverter temperature", data.inverterTempFront, "C")
        }
        if (!safeCallCancellable { sources.motorPresence.rearAbsent }.getOrDefault(false)) {
            out.add("Rear motor temperature", data.motorTempRear, "C")
            out.add("Rear inverter temperature", data.inverterTempRear, "C")
        }
    }

    private suspend fun air(out: ReadingList) {
        val pm25 = safeCallCancellable { sources.pm25Reader.read() }.getOrNull() ?: return
        out.add("PM2.5 inside", pm25.inside, "ug/m3")
        out.add("PM2.5 outside", pm25.outside, "ug/m3")
    }

    private companion object {
        const val MINUTE_MS = 60_000L
        const val MAX_DTC_CODES = 10
        val WHEEL_LABELS = listOf("FL", "FR", "RL", "RR")
    }
}
