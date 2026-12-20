package com.bydmate.app.agent

import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.VoiceGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stable, slow-changing vehicle profile for the voice agent's System[1] message.
 * Carries NO live telemetry (no SOC, speed, or clock time) so prompt caching stays intact.
 */
data class CarPassportInput(
    val modelName: String? = null,
    val isHybrid: Boolean = false,
    val motorCount: Int? = null,
    val missingOptions: List<String> = emptyList(),
    val distanceUnit: String = "km",
    val pressureUnit: String = "bar",
    val currency: String = "BYN",
    val placeNames: List<String> = emptyList(),
    val enabledAutomationNames: List<String> = emptyList(),
)

/**
 * Builds the compact deterministic Car Passport (~50 tokens, <= [MAX_CHARS] chars) for the
 * voice agent's System[1] message.
 */
object CarPassportBuilder {

    const val MAX_CHARS = 350
    private const val MAX_PLACES = 6
    private const val MAX_AUTOMATIONS = 6
    private const val MAX_MISSING_OPTIONS = 5
    private const val MIN_CLIP_TAIL = 8

    fun build(input: CarPassportInput): String {
        val parts = mutableListOf<String>()
        val powertrain = if (input.isHybrid) "hybrid" else "EV"
        val motorText = when (input.motorCount) {
            1 -> "1 motor"
            2 -> "2 motors"
            null -> null
            else -> "${input.motorCount} motors"
        }
        val spec = listOfNotNull(powertrain, motorText).joinToString(", ")
        val model = input.modelName?.trim()?.takeIf { it.isNotEmpty() }
        parts += if (model != null) "CAR: $model ($spec)" else "CAR: BYD ($spec)"

        val missing = input.missingOptions.map(String::trim).filter(String::isNotEmpty)
            .distinct().take(MAX_MISSING_OPTIONS)
        if (missing.isNotEmpty()) parts += "missing: ${missing.joinToString(", ")}"

        val units = listOf(input.distanceUnit, input.pressureUnit, input.currency)
            .map(String::trim).filter(String::isNotEmpty)
        if (units.isNotEmpty()) parts += "units: ${units.joinToString(", ")}"

        val places = input.placeNames.map(String::trim).filter(String::isNotEmpty).distinct()
        if (places.isNotEmpty()) parts += formatList("places", places, MAX_PLACES)

        val rules = input.enabledAutomationNames.map(String::trim).filter(String::isNotEmpty).distinct()
        if (rules.isNotEmpty()) parts += formatList("rules", rules, MAX_AUTOMATIONS)

        val joined = parts.joinToString("; ") + "."
        return if (joined.length <= MAX_CHARS) joined else clipToBudget(parts)
    }

    private fun formatList(label: String, items: List<String>, cap: Int): String {
        val shown = items.take(cap)
        val extra = items.size - shown.size
        val suffix = if (extra > 0) " (+$extra)" else ""
        return "$label: ${shown.joinToString(", ")}$suffix"
    }

    private fun clipToBudget(parts: List<String>): String {
        val sb = StringBuilder()
        for (part in parts) {
            val sep = if (sb.isEmpty()) "" else "; "
            if (sb.length + sep.length + part.length + 1 <= MAX_CHARS) {
                sb.append(sep).append(part)
            } else {
                val remaining = MAX_CHARS - sb.length - sep.length - 2
                if (remaining > MIN_CLIP_TAIL) {
                    sb.append(sep).append(part.take(remaining).trimEnd(',', ' ')).append("…")
                }
                break
            }
        }
        return sb.toString().trimEnd('.') + "."
    }
}

/**
 * Non-blocking cache of slow-changing passport inputs observed from Room/Settings,
 * so the assistant reads a fresh deterministic Car Passport synchronously with zero I/O.
 */
@Singleton
class CarPassportStore @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val placeRepository: PlaceRepository,
    private val ruleDao: RuleDao,
    private val vehicleKindMonitor: VehicleKindMonitor,
    private val gate: VoiceGate,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var modelName: String? = null
    @Volatile private var distanceUnit: String = "km"
    @Volatile private var pressureUnit: String = "bar"
    @Volatile private var currency: String = "BYN"
    @Volatile private var placeNames: List<String> = emptyList()
    @Volatile private var enabledRuleNames: List<String> = emptyList()
    @Volatile private var stickyMotorCount: Int? = null

    init {
        startObservers()
    }

    private fun startObservers() {
        scope.launch {
            placeRepository.getAll()
                .catch { /* keep last known list */ }
                .collect { list -> placeNames = list.map { it.name }.sorted() }
        }
        scope.launch {
            ruleDao.getAll()
                .catch { /* keep last known list */ }
                .collect { rules -> enabledRuleNames = rules.filter { it.enabled }.map { it.name }.sorted() }
        }
        scope.launch {
            settingsRepository.observeString(SettingsRepository.KEY_UNITS)
                .catch { /* keep default */ }
                .collect { v -> distanceUnit = if (v == "miles") "miles" else "km" }
        }
        scope.launch {
            settingsRepository.observeString(SettingsRepository.KEY_PRESSURE_UNIT)
                .catch { /* keep default */ }
                .collect { v -> pressureUnit = if (v == "psi") "psi" else "bar" }
        }
        scope.launch {
            combine(
                settingsRepository.observeString(SettingsRepository.KEY_CURRENCY),
                settingsRepository.observeString(SettingsRepository.KEY_CURRENCY_CUSTOM),
            ) { code, custom ->
                SettingsRepository.resolveCurrency(
                    code ?: SettingsRepository.DEFAULT_CURRENCY,
                    custom.orEmpty(),
                ).symbol
            }.catch { /* keep default */ }
                .collect { symbol -> currency = symbol }
        }
        scope.launch {
            settingsRepository.observeString(SettingsRepository.KEY_ABRP_CAR_MODEL)
                .catch { /* keep null */ }
                .collect { v -> modelName = v?.trim()?.takeIf { it.isNotEmpty() } }
        }
    }

    /** The current deterministic Car Passport, including saved places and enabled automations. */
    fun current(): String {
        val snap = gate.vehicleSnapshot()
        if (stickyMotorCount == null && snap != null) {
            val count = listOfNotNull(snap.motorCurrentFront, snap.motorCurrentRear).size
            if (count > 0) stickyMotorCount = count
        }
        return CarPassportBuilder.build(
            CarPassportInput(
                modelName = modelName,
                isHybrid = vehicleKindMonitor.kind.value == VehicleKind.HYBRID,
                motorCount = stickyMotorCount,
                distanceUnit = distanceUnit,
                pressureUnit = pressureUnit,
                currency = currency,
                placeNames = placeNames,
                enabledAutomationNames = enabledRuleNames,
            ),
        )
    }
}
