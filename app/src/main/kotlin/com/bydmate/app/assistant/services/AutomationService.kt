package com.bydmate.app.assistant.services

import android.content.Context
import android.util.Log
import com.bydmate.app.agent.AgentCommandCatalog
import com.bydmate.app.assistant.ports.AutomationGuideOutcome
import com.bydmate.app.assistant.ports.AutomationListOutcome
import com.bydmate.app.assistant.ports.AutomationOutcome
import com.bydmate.app.assistant.ports.AutomationPort
import com.bydmate.app.assistant.ports.AutomationRuleSummary
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.PowerStateRuleMigration
import com.bydmate.app.data.automation.RuleDraftValidator
import com.bydmate.app.data.automation.RuleInserts
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.VoiceFireResult
import com.bydmate.app.data.automation.hhmmToMinute
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.ui.automation.OPERATORS
import com.bydmate.app.ui.automation.TRIGGER_PARAMS
import com.bydmate.app.ui.automation.TriggerParamOption
import com.bydmate.app.ui.automation.localizedEnumLabel
import com.bydmate.app.voice.VoiceGate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persisted display names of built-in rule triggers and actions.
 *
 * Rules store `displayName` as a label string, so rules created by the assistant must carry the
 * same labels the editor and the v1 assistant stored; the later list and journal read them back
 * verbatim. The Russian labels are unicode-escaped because assistant sources must not contain
 * Cyrillic literals (AV-11) — these are stored rule-format values, not UI copy rendered from here.
 */
internal object RuleDisplayLabels {
    const val SERVICE_START = "\u0417\u0430\u043f\u0443\u0441\u043a \u043f\u0440\u0438\u043b\u043e\u0436\u0435\u043d\u0438\u044f"
    const val NETWORK_AVAILABLE = "\u0415\u0441\u0442\u044c \u0441\u0435\u0442\u044c"
    const val POWER_GEAR_DRIVE = "Gear == D"
    const val PLACE_ENTER_VERB = "\u0412\u044a\u0435\u0437\u0434 \u0432"
    const val PLACE_EXIT_VERB = "\u0412\u044b\u0435\u0437\u0434 \u0438\u0437"
    const val BUTTON = "\u041a\u043d\u043e\u043f\u043a\u0430"
    const val DELAY = "\u041f\u0430\u0443\u0437\u0430"
    const val DELAY_UNIT = "\u043c\u0441"
    const val VOLUME = "\u0413\u0440\u043e\u043c\u043a\u043e\u0441\u0442\u044c"
    const val NOTIFICATION = "\u0423\u0432\u0435\u0434\u043e\u043c\u043b\u0435\u043d\u0438\u0435"
    const val CALL = "\u0417\u0432\u043e\u043d\u043e\u043a"
    const val ROUTE = "\u041c\u0430\u0440\u0448\u0440\u0443\u0442"
    const val LINK = "\u0421\u0441\u044b\u043b\u043a\u0430"
    const val YANDEX_MUSIC = "\u042f.\u041c\u0443\u0437\u044b\u043a\u0430"
    const val GO_HOME = "\u0414\u043e\u043c\u043e\u0439"
    const val GO_BACK = "\u041d\u0430\u0437\u0430\u0434"
    const val SENTRY_ON = "\u0412\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u043e\u0445\u0440\u0430\u043d\u0443"
    const val SENTRY_OFF = "\u0412\u044b\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u043e\u0445\u0440\u0430\u043d\u0443"
    const val HOTSPOT_ON = "\u0412\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u0442\u043e\u0447\u043a\u0443 \u0434\u043e\u0441\u0442\u0443\u043f\u0430"
    const val HOTSPOT_OFF = "\u0412\u044b\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u0442\u043e\u0447\u043a\u0443 \u0434\u043e\u0441\u0442\u0443\u043f\u0430"
    const val SCREEN_ON = "\u0412\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u044d\u043a\u0440\u0430\u043d"
    const val SCREEN_OFF = "\u0412\u044b\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u044d\u043a\u0440\u0430\u043d"
    const val CLUSTER_PROJECTION = "\u0412\u044b\u0432\u043e\u0434 \u043d\u0430 \u043f\u0440\u0438\u0431\u043e\u0440\u043a\u0443"
    const val APP_LAUNCH = "\u0417\u0430\u043f\u0443\u0441\u043a"
    const val APP_CLOSE = "\u0417\u0430\u043a\u0440\u044b\u0442\u044c"
    const val MEDIA_PLAY = "\u041c\u0435\u0434\u0438\u0430: \u0438\u0433\u0440\u0430\u0442\u044c"
    const val MEDIA_PAUSE = "\u041c\u0435\u0434\u0438\u0430: \u043f\u0430\u0443\u0437\u0430"
    const val SPEAK = "\u041e\u0437\u0432\u0443\u0447\u0438\u0442\u044c \u0442\u0435\u043a\u0441\u0442"
    const val AGENT_QUERY = "\u0417\u0430\u043f\u0440\u043e\u0441 \u0430\u0433\u0435\u043d\u0442\u0443"
    const val SPLIT = "\u0421\u043f\u043b\u0438\u0442"
    const val SPLIT_CLOSE = "\u0417\u0430\u043a\u0440\u044b\u0442\u044c \u0440\u0430\u0437\u0434\u0435\u043b\u0451\u043d\u043d\u044b\u0439 \u044d\u043a\u0440\u0430\u043d"
    const val SPLIT_TOGGLE = "\u041f\u0435\u0440\u0435\u043a\u043b\u044e\u0447\u0438\u0442\u044c \u0440\u0430\u0437\u0434\u0435\u043b\u0451\u043d\u043d\u044b\u0439 \u044d\u043a\u0440\u0430\u043d"

    val powerLabels: PowerStateRuleMigration.Labels = PowerStateRuleMigration.Labels(SERVICE_START, POWER_GEAR_DRIVE)
}

/**
 * [AutomationPort] over the automation rule store, the on-demand rule engine and the rule
 * builder (Section 4.7 `automations` and `create_automation`; DPP-002/003 unchanged).
 *
 * - `list` returns every rule with an `if <triggers>, then <actions>` description plus its last
 *   run outcome from the automation log.
 * - `run` fires one enabled rule through [AutomationEngine.fireVoiceRule]; a rule that needs the
 *   car parked fails with [PortFailure.PERMISSION_DENIED]. A rule with a dangerous action is not
 *   fired directly: it returns `Done("confirmation_required")`, the token the `automations` tool
 *   reports as its `confirmation_required` status, while the legacy confirm overlay waits on
 *   screen.
 * - `setEnabled` flips one rule by id.
 * - `builderGuide` renders the trigger/action reference and the saved place names a place
 *   trigger can refer to; an unreadable store fails with [PortFailure.UNAVAILABLE].
 * - `create` parses one `spec_json` document (`name`, `trigger`, `actions`, optional
 *   `cooldown_seconds` and `play_sound`), runs it through [RuleDraftValidator] and inserts the
 *   rule with [RuleInserts] so the 50-rule limit holds under races. Any rejected or invalid
 *   spec collapses to [PortFailure.FAILED] — the port carries a reason, not a message — and
 *   [PortFailure.NOT_FOUND] when a place trigger names an unknown place; a store failure
 *   (rule list, place list or insert) is [PortFailure.UNAVAILABLE], not a rejected spec.
 */
@Singleton
@Suppress(
    "TooManyFunctions", // one small function per rule kind plus the rule-spec builders
    "LongParameterList", // 7 injected dependencies (the detekt constructor threshold is 7), each a fixed collaborator of the port/service split
)
class AutomationService @Inject constructor(
    private val ruleDao: RuleDao,
    private val ruleLogDao: RuleLogDao,
    private val automationEngine: AutomationEngine,
    private val placeRepository: PlaceRepository,
    private val gate: VoiceGate,
    private val apps: InstalledAppResolver,
    @ApplicationContext private val context: Context,
) : AutomationPort {

    override suspend fun list(): AutomationListOutcome {
        val rules = runCatchingCancellable { ruleDao.getAllList() }.getOrElse {
            Log.w(TAG, "rule list failed: ${it.javaClass.simpleName}")
            return AutomationListOutcome.Failure(PortFailure.FAILED)
        }
        val lastLogs = lastLogsByRule()
        return AutomationListOutcome.Rules(
            rules.map { rule ->
                AutomationRuleSummary(
                    id = rule.id.toString(),
                    name = rule.name,
                    enabled = rule.enabled,
                    description = describe(rule, lastLogs[rule.id]),
                )
            },
        )
    }

    override suspend fun run(id: String): AutomationOutcome {
        val ruleId = id.trim().toLongOrNull() ?: return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        val rule = runCatchingCancellable { ruleDao.getEnabled() }.getOrElse {
            Log.w(TAG, "enabled rule lookup failed: ${it.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }.firstOrNull { it.id == ruleId } ?: return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        val snapshot = runCatchingCancellable { gate.vehicleSnapshot() }.getOrNull()
        return when (automationEngine.fireVoiceRule(rule.id, snapshot)) {
            VoiceFireResult.Fired -> AutomationOutcome.Done()
            // Not run yet: the confirm overlay waits on screen. The token is the wire status the
            // automations tool reports (its CONFIRMATION_REQUIRED status).
            VoiceFireResult.Confirming -> AutomationOutcome.Done(DETAIL_CONFIRMATION_REQUIRED)
            VoiceFireResult.ParkRequired -> AutomationOutcome.Failure(PortFailure.PERMISSION_DENIED)
            VoiceFireResult.SpeedUnknown -> AutomationOutcome.Failure(PortFailure.FAILED)
            VoiceFireResult.NotFound -> AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        }
    }

    override suspend fun setEnabled(id: String, enabled: Boolean): AutomationOutcome {
        val ruleId = id.trim().toLongOrNull() ?: return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        val rule = runCatchingCancellable { ruleDao.getById(ruleId) }.getOrElse {
            Log.w(TAG, "rule lookup failed: ${it.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        } ?: return AutomationOutcome.Failure(PortFailure.NOT_FOUND)
        runCatchingCancellable { ruleDao.setEnabled(rule.id, enabled) }.getOrElse {
            Log.w(TAG, "rule update failed: ${it.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }
        return AutomationOutcome.Done(if (enabled) "enabled" else "disabled")
    }

    override suspend fun builderGuide(): AutomationGuideOutcome {
        val places = runCatchingCancellable { placeRepository.getAllSnapshot() }.getOrElse {
            Log.w(TAG, "saved place list failed: ${it.javaClass.simpleName}")
            return AutomationGuideOutcome.Failure(PortFailure.UNAVAILABLE)
        }
        return AutomationGuideOutcome.Guide(guideJson(), places.map { it.name })
    }

    @Suppress("TooGenericExceptionCaught") // malformed spec_json is a rejected spec, not a crash
    override suspend fun create(specJson: String): AutomationOutcome {
        val spec = try {
            JSONObject(specJson)
        } catch (error: Exception) {
            Log.w(TAG, "spec_json is not an object: ${error.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }
        return createFromSpec(spec)
    }

    private suspend fun lastLogsByRule(): Map<Long, RuleLogEntity> = runCatchingCancellable {
        ruleLogDao.getLastPerRule().first()
    }.getOrNull()?.associateBy { it.ruleId }.orEmpty()

    private fun describe(rule: RuleEntity, lastLog: RuleLogEntity?): String {
        val triggers = TriggerDef.listFromJson(rule.triggers).joinToString(", ") { it.displayName }
        val actions = ActionDef.listFromJson(rule.actions).joinToString(", ") { it.displayName }
        val summary = "if $triggers, then $actions"
        if (lastLog == null) return summary
        val outcome = if (lastLog.success) "ok" else "error"
        val reason = lastLog.actionsResult.trim().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        return "$summary; last run: $outcome$reason"
    }

    // --- builder guide ---

    /**
     * Builder reference JSON. Unlike other tool results it deliberately carries labels in the
     * app's language (`context.getString`, `localizedEnumLabel`), as the v1 guide did: the model
     * matches the driver's own words against them while emitting the language-neutral param names
     * and enum codes.
     */
    private fun guideJson(): String {
        val triggers = JSONArray().apply {
            TRIGGER_PARAMS.forEach { option ->
                put(JSONObject().put("param", option.param).apply {
                    runCatching { context.getString(option.nameRes) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { put("label", it) }
                    option.unitRes?.let { res ->
                        runCatching { context.getString(res) }.getOrNull()
                            ?.takeIf { it.isNotBlank() }?.let { put("unit", it) }
                    }
                })
            }
        }
        val actions = JSONObject()
            .put("kinds", JSONArray(AUTOMATION_ACTION_KINDS))
            .put("command_ids", JSONArray(AgentCommandCatalog.ALL.map { it.id }))
            .put("fields", ACTION_FIELDS_NOTE)
        return JSONObject()
            .put("trigger_kinds", JSONArray(AUTOMATION_TRIGGER_KINDS))
            .put("triggers", triggers)
            .put("operators", JSONArray(OPERATORS))
            .put("actions", actions)
            .put("enum_values", enumValueGuide())
            .put("notes", TRIGGER_NOTES)
            .toString()
    }

    /** "Param:label(code)/..." across every enum trigger param, so the model emits codes. */
    private fun enumValueGuide(): String =
        TRIGGER_PARAMS.filter { it.enumValues != null }.joinToString("; ") { option ->
            option.param + ":" + option.enumValues.orEmpty().joinToString("/") {
                "${option.localizedEnumLabel(it.first, context)}(${it.first})"
            }
        }

    // --- create ---

    @Suppress("CyclomaticComplexMethod", "LongMethod") // one linear spec-validation pass; each rule check returns on rejection
    private suspend fun createFromSpec(spec: JSONObject): AutomationOutcome {
        val name = spec.optString("name").trim()
        if (name.isEmpty()) return AutomationOutcome.Failure(PortFailure.FAILED)
        val triggerArg = spec.optJSONObject("trigger") ?: return AutomationOutcome.Failure(PortFailure.FAILED)
        val actionsArg = spec.optJSONArray("actions")
        if (actionsArg == null || actionsArg.length() == 0) return AutomationOutcome.Failure(PortFailure.FAILED)

        val existing = runCatchingCancellable { ruleDao.getAllList() }.getOrElse {
            Log.w(TAG, "rule list failed: ${it.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.UNAVAILABLE)
        }
        if (existing.size >= MAX_AUTOMATIONS) return AutomationOutcome.Failure(PortFailure.FAILED)
        if (existing.any { it.name.trim().equals(name, ignoreCase = true) }) {
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }

        val trigger = when (val built = buildTrigger(triggerArg)) {
            is Built.Error -> return AutomationOutcome.Failure(built.reason)
            is Built.Value -> built.value
        }
        // Voice-phrase collisions are validated across existing rules; editingId 0 = a new rule.
        val triggerError = RuleDraftValidator.validateTriggers(
            listOf(trigger),
            editingId = 0L,
            existingRules = existing,
        )
        if (triggerError != null) {
            Log.w(TAG, "trigger rejected: $triggerError")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }

        val actions = mutableListOf<ActionDef>()
        for (index in 0 until actionsArg.length()) {
            val obj = actionsArg.optJSONObject(index) ?: return AutomationOutcome.Failure(PortFailure.FAILED)
            when (val built = buildAction(obj)) {
                is Built.Error -> return AutomationOutcome.Failure(built.reason)
                is Built.Value -> actions += built.value
            }
        }
        val actionError = RuleDraftValidator.validateActions(actions)
        if (actionError != null) {
            Log.w(TAG, "actions rejected: $actionError")
            return AutomationOutcome.Failure(PortFailure.FAILED)
        }

        val cooldown = spec.optInt("cooldown_seconds", DEFAULT_COOLDOWN_SECONDS).coerceAtLeast(1)
        val playSound = spec.optBoolean("play_sound", false)
        val rule = RuleEntity(
            name = name,
            enabled = true,
            triggers = TriggerDef.listToJson(listOf(trigger)),
            actions = ActionDef.listToJson(actions),
            cooldownSeconds = cooldown,
            playSound = playSound,
            confirmBeforeExecute = actions.any { ActionDispatcher.isDangerousAction(it) },
        )
        val inserted = runCatchingCancellable {
            RuleInserts.insertWithinLimit(ruleDao, rule, MAX_AUTOMATIONS)
        }.getOrElse {
            Log.w(TAG, "rule insert failed: ${it.javaClass.simpleName}")
            return AutomationOutcome.Failure(PortFailure.UNAVAILABLE)
        } ?: return AutomationOutcome.Failure(PortFailure.FAILED)
        Log.i(TAG, "created automation rule $inserted")
        return AutomationOutcome.Done(ruleSummary(name, trigger, actions))
    }

    /** One line describing the created rule so the model can read it back to the driver. */
    private fun ruleSummary(name: String, trigger: TriggerDef, actions: List<ActionDef>): String =
        "\"$name\": if ${trigger.displayName}, then " + actions.joinToString(", ") { it.displayName }

    /** A parsed trigger or action draft, or the port reason it was rejected. */
    private sealed interface Built<out T> {
        data class Value<T>(val value: T) : Built<T>
        data class Error(val reason: PortFailure) : Built<Nothing>
    }

    private suspend fun buildTrigger(trigger: JSONObject): Built<TriggerDef> {
        val kind = trigger.optString("kind")
        return when (kind) {
            "param" -> buildParamTrigger(trigger)
            "place_enter", "place_exit" -> buildPlaceTrigger(kind, trigger)
            "time_of_day" -> buildTimeOfDayTrigger(trigger)
            "time_range" -> buildTimeRangeTrigger(trigger)
            "service_start" -> Built.Value(
                TriggerDef(
                    param = "ServiceStart", chineseName = "服务启动", operator = "==", value = "true",
                    displayName = RuleDisplayLabels.SERVICE_START, kind = "service_start",
                ),
            )
            "network_available" -> Built.Value(
                TriggerDef(
                    param = "NetworkAvailable", chineseName = "网络可用", operator = "==", value = "true",
                    displayName = RuleDisplayLabels.NETWORK_AVAILABLE, kind = "network_available",
                ),
            )
            // Mirrors the editor's voice trigger: the phrase is stored as value and displayName.
            "voice" -> buildVoiceTrigger(trigger)
            "button_press" -> buildButtonTrigger(trigger)
            else -> Built.Error(PortFailure.FAILED)
        }
    }

    private fun buildParamTrigger(trigger: JSONObject): Built<TriggerDef> {
        val paramArg = trigger.optString("param").trim()
        if (paramArg.equals(PowerStateRuleMigration.PARAM, ignoreCase = true)) return powerStateTrigger(trigger)
        val option = TRIGGER_PARAMS.firstOrNull { it.param.equals(paramArg, ignoreCase = true) }
            ?: return Built.Error(PortFailure.FAILED)
        val operator = trigger.optString("operator").trim()
        if (operator !in OPERATORS) return Built.Error(PortFailure.FAILED)
        val rawValue = trigger.optString("value").trim()
        if (rawValue.isEmpty()) return Built.Error(PortFailure.FAILED)
        // Enum params persist a numeric code; the model may pass the code or the human label it
        // saw in vehicle_status. A raw unknown label would persist a rule that never fires.
        val value = if (option.enumValues != null) {
            resolveEnumCode(option, rawValue) ?: return Built.Error(PortFailure.FAILED)
        } else {
            rawValue
        }
        val displayValue = option.localizedEnumLabel(value, context)
        return Built.Value(
            TriggerDef(
                param = option.param,
                chineseName = option.chineseName,
                operator = operator,
                value = value,
                displayName = "${option.param} $operator $displayValue",
            ),
        )
    }

    private fun resolveEnumCode(option: TriggerParamOption, raw: String): String? {
        val enums = option.enumValues ?: return raw
        enums.firstOrNull { it.first == raw }?.let { return it.first }
        return enums.firstOrNull {
            option.localizedEnumLabel(it.first, context).equals(raw, ignoreCase = true)
        }?.first
    }

    /** The removed PowerState condition, converted the way a saved rule is. */
    private fun powerStateTrigger(trigger: JSONObject): Built<TriggerDef> {
        val value = when (val raw = trigger.optString("value").trim().uppercase(Locale.ROOT)) {
            "ON" -> "1"
            "DRIVE" -> "2"
            "OFF" -> "0"
            else -> raw
        }
        val legacy = TriggerDef(
            param = PowerStateRuleMigration.PARAM,
            chineseName = "",
            operator = trigger.optString("operator").trim(),
            value = value,
            displayName = "",
        )
        val converted = PowerStateRuleMigration.convert(
            "AND",
            listOf(legacy),
            RuleDisplayLabels.powerLabels,
            driveIsGear = false,
        ) ?: return Built.Error(PortFailure.FAILED)
        return Built.Value(converted.single())
    }

    private suspend fun buildPlaceTrigger(kind: String, trigger: JSONObject): Built<TriggerDef> {
        val placeName = trigger.optString("place_name").trim()
        if (placeName.isEmpty()) return Built.Error(PortFailure.FAILED)
        val places = runCatchingCancellable { placeRepository.getAllSnapshot() }
            .getOrElse { return Built.Error(PortFailure.UNAVAILABLE) }
        val matches = places.filter { it.name.trim().equals(placeName, ignoreCase = true) }
        if (matches.size != 1) {
            return Built.Error(if (matches.isEmpty()) PortFailure.NOT_FOUND else PortFailure.FAILED)
        }
        val place = matches.single()
        val verb = if (kind == "place_enter") RuleDisplayLabels.PLACE_ENTER_VERB else RuleDisplayLabels.PLACE_EXIT_VERB
        return Built.Value(
            TriggerDef(
                param = "Place", chineseName = "位置", operator = "==", value = "enter",
                displayName = "$verb «${place.name}»",
                kind = kind, placeId = place.id, placeName = place.name,
            ),
        )
    }

    private fun buildTimeOfDayTrigger(trigger: JSONObject): Built<TriggerDef> {
        val value = trigger.optString("value").trim().lowercase(Locale.ROOT)
        if (value !in TIME_OF_DAY_VALUES) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            TriggerDef(
                param = "TimeOfDay", chineseName = "时间段", operator = "==",
                value = value.uppercase(Locale.ROOT), displayName = value, kind = "time_of_day",
            ),
        )
    }

    private fun buildTimeRangeTrigger(trigger: JSONObject): Built<TriggerDef> {
        val raw = trigger.optString("value").trim()
        val parts = raw.split("-")
        val from = parts.getOrNull(0)?.let { hhmmToMinute(it.trim()) }
        val to = parts.getOrNull(1)?.let { hhmmToMinute(it.trim()) }
        if (parts.size != 2 || from == null || to == null) return Built.Error(PortFailure.FAILED)
        val days = mutableSetOf<Int>()
        trigger.optJSONArray("weekdays")?.let { array ->
            for (index in 0 until array.length()) {
                val day = array.optInt(index, -1)
                if (day !in 1..7) return Built.Error(PortFailure.FAILED)
                days += day
            }
        }
        val spec = ScheduleSpec(from, to, days)
        return Built.Value(
            TriggerDef(
                param = "Schedule", chineseName = "时间表", operator = "==",
                value = spec.toJson(), displayName = raw, kind = "time_range",
            ),
        )
    }

    private fun buildVoiceTrigger(trigger: JSONObject): Built<TriggerDef> {
        val phrase = trigger.optString("phrase").trim()
        if (phrase.isEmpty()) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            TriggerDef(
                param = "Voice", chineseName = "语音", operator = "==",
                value = phrase, displayName = phrase, kind = "voice",
            ),
        )
    }

    private fun buildButtonTrigger(trigger: JSONObject): Built<TriggerDef> {
        val button = trigger.optInt("button", -1)
        if (button !in 1..4) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            TriggerDef(
                param = "button", chineseName = "", operator = "==",
                value = button.toString(), displayName = "${RuleDisplayLabels.BUTTON} $button",
                kind = "button_press",
            ),
        )
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // one branch per action kind of the rule format
    private suspend fun buildAction(action: JSONObject): Built<ActionDef> {
        val kind = action.optString("kind")
        return when (kind) {
            "param" -> buildParamAction(action)
            "delay" -> buildDelayAction(action)
            "media_volume" -> {
                val op = action.optString("op").trim()
                Built.Value(
                    ActionDef(
                        command = "media_volume", displayName = "${RuleDisplayLabels.VOLUME} $op",
                        kind = "media_volume", payload = op,
                    ),
                )
            }
            // Legacy kind names normalize to the canonical "notification".
            "notification", "notification_sound", "notification_silent" -> buildNotificationAction(action)
            "call" -> {
                val phone = action.optString("phone").trim()
                // The phone number stays in the payload, never in the display name: list results
                // serialize displayName straight back to the model (INV-311).
                val payload = JSONObject().put("phone", phone).put("autoDial", true).toString()
                Built.Value(ActionDef(command = "call", displayName = RuleDisplayLabels.CALL, kind = "call", payload = payload))
            }
            "navigate" -> buildNavigateAction(action)
            "url" -> {
                val url = action.optString("url").trim()
                Built.Value(
                    ActionDef(
                        command = "url", displayName = url.ifBlank { RuleDisplayLabels.LINK },
                        kind = "url", payload = JSONObject().put("url", url).toString(),
                    ),
                )
            }
            "yandex_music" -> buildYandexMusicAction(action)
            "youtube" -> buildYoutubeAction(action)
            "go_home" -> Built.Value(ActionDef(command = "", displayName = RuleDisplayLabels.GO_HOME, kind = "go_home"))
            "go_back" -> Built.Value(ActionDef(command = "", displayName = RuleDisplayLabels.GO_BACK, kind = "go_back"))
            "sentry" -> buildSwitchAction(action, "sentry", RuleDisplayLabels.SENTRY_ON, RuleDisplayLabels.SENTRY_OFF)
            "hotspot" -> buildSwitchAction(action, "hotspot", RuleDisplayLabels.HOTSPOT_ON, RuleDisplayLabels.HOTSPOT_OFF)
            "screen" -> buildSwitchAction(action, "screen", RuleDisplayLabels.SCREEN_ON, RuleDisplayLabels.SCREEN_OFF)
            "cluster_projection" -> buildSwitchAction(
                action, "cluster_projection", RuleDisplayLabels.CLUSTER_PROJECTION, RuleDisplayLabels.CLUSTER_PROJECTION,
            )
            "app_launch", "app_close" -> buildAppAction(kind, action)
            "media_key" -> buildMediaKeyAction(action)
            "speak" -> buildPromptAction(action, "speak", "text", RuleDisplayLabels.SPEAK)
            "agent_query" -> buildPromptAction(action, "agent_query", "prompt", RuleDisplayLabels.AGENT_QUERY)
            "split_screen" -> buildSplitAction(action)
            // Both target the running session, so they carry no payload.
            "split_screen_close" -> Built.Value(
                ActionDef(command = "", displayName = RuleDisplayLabels.SPLIT_CLOSE, kind = "split_screen_close", payload = null),
            )
            "split_screen_toggle" -> Built.Value(
                ActionDef(command = "", displayName = RuleDisplayLabels.SPLIT_TOGGLE, kind = "split_screen_toggle", payload = null),
            )
            else -> Built.Error(PortFailure.FAILED)
        }
    }

    private fun buildParamAction(action: JSONObject): Built<ActionDef> {
        val id = action.optString("command_id").trim()
        val command = AgentCommandCatalog.ALL.firstOrNull { it.id == id }
            ?: return Built.Error(PortFailure.FAILED)
        val value = if (action.has("value") && !action.isNull("value")) action.optInt("value") else null
        val chinese = AgentCommandCatalog.resolve(id, value) ?: return Built.Error(PortFailure.FAILED)
        return Built.Value(ActionDef(command = chinese, displayName = command.ru, kind = "param"))
    }

    private fun buildDelayAction(action: JSONObject): Built<ActionDef> {
        val hasMs = action.has("ms") && !action.isNull("ms")
        val ms = if (hasMs) action.optLong("ms", -1) else -1
        if (!hasMs || ms !in 0..ActionDispatcher.MAX_DELAY_MS) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            ActionDef(
                command = "delay",
                displayName = "${RuleDisplayLabels.DELAY} $ms ${RuleDisplayLabels.DELAY_UNIT}",
                kind = "delay",
                payload = ms.toString(),
            ),
        )
    }

    private fun buildNotificationAction(action: JSONObject): Built<ActionDef> {
        val title = action.optString("title").trim()
        val text = action.optString("text").trim()
        val payload = JSONObject().put("title", title).put("text", text).toString()
        return Built.Value(
            ActionDef(
                command = "notification",
                displayName = title.ifBlank { RuleDisplayLabels.NOTIFICATION },
                kind = "notification",
                payload = payload,
            ),
        )
    }

    private fun buildNavigateAction(action: JSONObject): Built<ActionDef> {
        val lat = if (action.has("lat") && !action.isNull("lat")) action.optDouble("lat", Double.NaN) else Double.NaN
        val lon = if (action.has("lon") && !action.isNull("lon")) action.optDouble("lon", Double.NaN) else Double.NaN
        if (!lat.isFinite() || !lon.isFinite()) return Built.Error(PortFailure.FAILED)
        val payload = JSONObject().put("lat", lat).put("lon", lon).put("go", action.optBoolean("go", false)).toString()
        return Built.Value(ActionDef(command = "navigate", displayName = RuleDisplayLabels.ROUTE, kind = "navigate", payload = payload))
    }

    private fun buildYandexMusicAction(action: JSONObject): Built<ActionDef> {
        val mode = action.optString("mode").trim()
        if (mode.isEmpty()) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            ActionDef(
                command = "yandex_music", displayName = RuleDisplayLabels.YANDEX_MUSIC,
                kind = "yandex_music", payload = JSONObject().put("mode", mode).toString(),
            ),
        )
    }

    private fun buildYoutubeAction(action: JSONObject): Built<ActionDef> {
        val query = action.optString("query").trim()
        if (query.isEmpty()) return Built.Error(PortFailure.FAILED)
        val mode = action.optString("mode").trim().takeIf { it == "search" } ?: "play"
        val payload = JSONObject().put("mode", mode).put("query", query).toString()
        return Built.Value(ActionDef(command = "", displayName = "YouTube: $query", kind = "youtube", payload = payload))
    }

    private fun buildSwitchAction(action: JSONObject, kind: String, onLabel: String, offLabel: String): Built<ActionDef> {
        val on = requireBoolArg(action, "on") ?: return Built.Error(PortFailure.FAILED)
        return Built.Value(
            ActionDef(
                command = kind,
                displayName = if (on) onLabel else offLabel,
                kind = kind,
                payload = if (on) "1" else "0",
            ),
        )
    }

    private suspend fun buildAppAction(kind: String, action: JSONObject): Built<ActionDef> {
        val name = action.optString("app").trim()
        if (name.isEmpty()) return Built.Error(PortFailure.FAILED)
        val app = when (val resolution = apps.resolve(name)) {
            is AppResolution.Found -> resolution.app
            is AppResolution.NotFound, is AppResolution.Ambiguous -> return Built.Error(PortFailure.FAILED)
        }
        val payload = JSONObject().put("packageName", app.packageName).put("appLabel", app.label)
        return Built.Value(
            if (kind == "app_launch") {
                ActionDef(
                    command = "", displayName = "${RuleDisplayLabels.APP_LAUNCH} ${app.label}",
                    kind = "app_launch", payload = payload.put("minimize", false).toString(),
                )
            } else {
                ActionDef(
                    command = "", displayName = "${RuleDisplayLabels.APP_CLOSE} ${app.label}",
                    kind = "app_close", payload = payload.toString(),
                )
            },
        )
    }

    private fun buildMediaKeyAction(action: JSONObject): Built<ActionDef> {
        val key = action.optString("key").trim()
        if (key != "play" && key != "pause") return Built.Error(PortFailure.FAILED)
        val label = if (key == "play") RuleDisplayLabels.MEDIA_PLAY else RuleDisplayLabels.MEDIA_PAUSE
        return Built.Value(ActionDef(command = "", displayName = label, kind = "media_key", payload = key))
    }

    private fun buildPromptAction(action: JSONObject, kind: String, field: String, label: String): Built<ActionDef> {
        val text = action.optString(field).trim()
        if (text.isEmpty()) return Built.Error(PortFailure.FAILED)
        return Built.Value(
            ActionDef(
                command = "", displayName = label, kind = kind,
                payload = JSONObject().put(field, text).toString(),
            ),
        )
    }

    private suspend fun buildSplitAction(action: JSONObject): Built<ActionDef> {
        val narrowName = action.optString("narrow_app").trim()
        val wideName = action.optString("wide_app").trim()
        if (narrowName.isEmpty() || wideName.isEmpty()) return Built.Error(PortFailure.FAILED)
        val narrow = when (val resolution = apps.resolve(narrowName)) {
            is AppResolution.Found -> resolution.app
            is AppResolution.NotFound, is AppResolution.Ambiguous -> return Built.Error(PortFailure.FAILED)
        }
        val wide = when (val resolution = apps.resolve(wideName)) {
            is AppResolution.Found -> resolution.app
            is AppResolution.NotFound, is AppResolution.Ambiguous -> return Built.Error(PortFailure.FAILED)
        }
        // Canonicalize the side name the way the editor's split action builder does.
        val side = if (action.optString("side").trim().equals("left", ignoreCase = true)) "left" else "right"
        val payload = JSONObject().put("narrow", narrow.packageName).put("wide", wide.packageName).put("side", side).toString()
        return Built.Value(
            ActionDef(
                command = "",
                displayName = "${RuleDisplayLabels.SPLIT}: ${narrow.label} + ${wide.label}",
                kind = "split_screen",
                payload = payload,
            ),
        )
    }

    /** Strict optional boolean: a JSON boolean or a `"true"`/`"false"` string; anything else is absent. */
    private fun requireBoolArg(obj: JSONObject, key: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return when (val raw = obj.get(key)) {
            is Boolean -> raw
            is String -> when (raw.trim().lowercase(Locale.ROOT)) {
                "true" -> true
                "false" -> false
                else -> null
            }
            else -> null
        }
    }

    @Suppress("TooGenericExceptionCaught") // keeps the failure in the Result so every call maps it to a typed outcome
    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private companion object {
        const val TAG = "AutomationService"

        /** `AutomationOutcome.Done` detail for a rule awaiting the on-screen confirmation. */
        const val DETAIL_CONFIRMATION_REQUIRED = "confirmation_required"
        const val MAX_AUTOMATIONS = 50
        const val DEFAULT_COOLDOWN_SECONDS = 60
        val AUTOMATION_TRIGGER_KINDS = listOf(
            "param", "place_enter", "place_exit", "time_of_day", "time_range",
            "service_start", "network_available", "voice", "button_press",
        )
        val AUTOMATION_ACTION_KINDS = listOf(
            "param", "delay", "media_volume", "notification", "call", "navigate", "url",
            "yandex_music", "sentry", "hotspot", "screen", "app_launch", "app_close", "media_key",
            "cluster_projection", "speak", "agent_query", "split_screen", "split_screen_close",
            "split_screen_toggle", "youtube", "go_home", "go_back",
        )
        val TIME_OF_DAY_VALUES = setOf("dawn", "day", "dusk", "night")
        const val ACTION_FIELDS_NOTE =
            "param: command_id(+value); delay: ms(0..86400000); media_volume: op; " +
                "notification: title+text; call: phone; navigate: lat+lon+go; url: url; yandex_music: mode; " +
                "youtube: query+mode; sentry/hotspot/screen/cluster_projection: on; app_launch/app_close: app; " +
                "media_key: key(play|pause); speak: text; agent_query: prompt; split_screen: narrow_app+wide_app+side"
        const val TRIGGER_NOTES =
            "time_range: value=\"HH:MM-HH:MM\", weekdays=[1..7]; time_of_day: dawn/day/dusk/night; " +
                "place_enter/place_exit: place_name; voice: phrase; button_press: button(1..4)"
    }
}
