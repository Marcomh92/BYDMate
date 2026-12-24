package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.assistant.tools.ToolJson
import org.json.JSONObject

/**
 * The normalized arguments of a `REMINDER_WRITE` proposal, shared between the `reminders` tool
 * (which encodes them when it registers the proposal), the confirmation card (which reads
 * [ProposalArguments.TEXT], [ProposalArguments.TRIGGER] and [ProposalArguments.WHERE]) and the
 * reminder proposal handler (which executes the confirmed write from them).
 *
 * The card keys come first so the object is stable; the internal keys carry everything the
 * handler needs to recreate the row without re-asking the model.
 */
internal data class ReminderDraft(
    val text: String,
    val source: String,
    val kind: ReminderKind,
    val trigger: String,
    val where: String?,
    val repeat: ReminderRepeat,
    val atMs: Long? = null,
    val rrule: String? = null,
    val daysMask: Int = 0,
    val placeId: Long? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val label: String? = null,
    val radiusM: Int? = null,
    val value: Int? = null,
    val carOnly: Boolean = false,
)

internal object ReminderProposalCodec {
    private const val KIND = "kind"
    private const val SOURCE = "source"
    private const val REPEAT = "repeat"
    private const val AT_MS = "at_ms"
    private const val RRULE = "rrule"
    private const val DAYS_MASK = "days_mask"
    private const val PLACE_ID = "place_id"
    private const val LAT = "lat"
    private const val LON = "lon"
    private const val LABEL = "label"
    private const val RADIUS_M = "radius_m"
    private const val VALUE = "value"
    private const val CAR_ONLY = "car_only"

    /** Encodes [draft] as a deterministic JSON object; null fields are omitted. */
    fun encode(draft: ReminderDraft): String {
        val fields = LinkedHashMap<String, Any?>()
        fields[ProposalArguments.TEXT] = draft.text
        fields[ProposalArguments.TRIGGER] = draft.trigger
        if (draft.where != null) fields[ProposalArguments.WHERE] = draft.where
        fields[KIND] = draft.kind.wire
        fields[SOURCE] = draft.source
        fields[REPEAT] = draft.repeat.wire
        if (draft.atMs != null) fields[AT_MS] = draft.atMs
        if (draft.rrule != null) fields[RRULE] = draft.rrule
        if (draft.daysMask != 0) fields[DAYS_MASK] = draft.daysMask
        if (draft.placeId != null) fields[PLACE_ID] = draft.placeId
        if (draft.lat != null) fields[LAT] = draft.lat
        if (draft.lon != null) fields[LON] = draft.lon
        if (draft.label != null) fields[LABEL] = draft.label
        if (draft.radiusM != null) fields[RADIUS_M] = draft.radiusM
        if (draft.value != null) fields[VALUE] = draft.value
        fields[CAR_ONLY] = draft.carOnly
        return ToolJson.encode(fields)
    }

    /** Decodes [json] back to a draft, or null when it is missing required facts. */
    @Suppress("CyclomaticComplexMethod")
    fun decode(json: String?): ReminderDraft? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val text = obj.optString(ProposalArguments.TEXT).trim()
        val kind = ReminderKind.fromWire(obj.optString(KIND)) ?: return null
        if (text.isEmpty()) return null
        if (kind == ReminderKind.ARRIVE || kind == ReminderKind.LEAVE) {
            if (obj.optDouble(LAT, Double.NaN).isNaN() || obj.optDouble(LON, Double.NaN).isNaN()) return null
        }
        return ReminderDraft(
            text = text,
            source = obj.optString(SOURCE).trim().ifEmpty { text },
            kind = kind,
            trigger = obj.optString(ProposalArguments.TRIGGER).trim(),
            where = obj.optString(ProposalArguments.WHERE).trim().takeIf { it.isNotEmpty() },
            repeat = ReminderRepeat.fromWire(obj.optString(REPEAT)) ?: ReminderRepeat.ONCE,
            atMs = optionalLong(obj, AT_MS),
            rrule = obj.optString(RRULE).trim().takeIf { it.isNotEmpty() },
            daysMask = obj.optInt(DAYS_MASK, 0),
            placeId = optionalLong(obj, PLACE_ID),
            lat = optionalDouble(obj, LAT),
            lon = optionalDouble(obj, LON),
            label = obj.optString(LABEL).trim().takeIf { it.isNotEmpty() },
            radiusM = optionalInt(obj, RADIUS_M),
            value = optionalInt(obj, VALUE),
            carOnly = obj.optBoolean(CAR_ONLY, false),
        )
    }

    private fun optionalLong(obj: JSONObject, key: String): Long? =
        if (obj.has(key) && !obj.isNull(key)) obj.optLong(key) else null

    private fun optionalDouble(obj: JSONObject, key: String): Double? =
        if (obj.has(key) && !obj.isNull(key)) obj.optDouble(key) else null

    private fun optionalInt(obj: JSONObject, key: String): Int? =
        if (obj.has(key) && !obj.isNull(key)) obj.optInt(key) else null
}
