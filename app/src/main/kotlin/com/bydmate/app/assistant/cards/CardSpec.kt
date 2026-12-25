package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.ToolJson
import java.util.Locale

/** Which entity kind an [EntityCard] renders (Section 4.11, Section 4.12). */
enum class EntityCardSubject {
    PLACE,
    CHARGER,
    CONTACT,
    WEATHER,
    ROUTE,

    /** A calendar event instance (`e<n>`): title, date and time, place or Online, leave-by. */
    EVENT,

    /** A reminder (`r<n>`): "Reminder", its text and its trigger line. */
    REMINDER,
}

/** Tone of an [InfoMetric] tile (Appendix A `show_info.metrics[].tone`). */
enum class MetricTone(val wire: String) {
    GOOD("good"),
    WARN("warn"),
    BAD("bad"),
    NEUTRAL("neutral");

    companion object {
        /** The wire values in schema order for the `show_info` schema enum. */
        val wireValues: List<String>
            get() = entries.map { it.wire }

        /** Maps a wire value to a tone; an absent or unknown value becomes [NEUTRAL]. */
        fun fromWire(value: String?): MetricTone =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase(Locale.ROOT) } ?: NEUTRAL
    }
}

/** A contact number a call button targets: its 1-based [index] in the contact and its stored [label]. */
data class CallNumber(val index: Int, val label: String? = null)

/**
 * The action an entity-card button runs through `ToolExecutor` with origin `CARD_ACTION`
 * (Section 4.11). [toolName] and [argumentsJson] form the tool call the harness executes; a
 * sensitive action also carries the gate pair ([sensitiveAction], [target]) the tap confirms.
 */
sealed interface CardAction {
    /** Tool name of the harness call. */
    val toolName: String

    /** Tool arguments JSON of the harness call. */
    val argumentsJson: String

    /** Gate action the tap confirms, or null when the action is not sensitive. */
    val sensitiveAction: SensitiveActionKind?

    /** Gate target matching [sensitiveAction], or null. */
    val target: ActionTarget?

    /** `navigate`: starts a route to [ref], or adds it as a stop when [addStop] is set. */
    data class Navigate(val ref: EntityRef, val addStop: Boolean = false) : CardAction {
        override val toolName: String = "navigate"
        override val argumentsJson: String =
            ToolJson.encode(ToolJson.obj("to" to ref.value, "mode" to if (addStop) ADD_STOP_MODE else null))
        override val sensitiveAction: SensitiveActionKind? = null
        override val target: ActionTarget? = null
    }

    /** `call`: calls the place phone or, with [number], the selected contact number. */
    data class Call(val ref: EntityRef, val number: CallNumber? = null) : CardAction {
        override val toolName: String = "call"
        override val argumentsJson: String =
            ToolJson.encode(ToolJson.obj("ref" to ref.value, "number" to number?.index?.toString()))
        override val sensitiveAction: SensitiveActionKind? = SensitiveActionKind.CALL
        override val target: ActionTarget? = ActionTarget.Entity(ref)
    }

    /**
     * `reminders`: the reminder card's action on a fired reminder ([ReminderAction.DONE],
     * [ReminderAction.LATER]) or a listed one ([ReminderAction.CANCEL]) (Section 4.12). The
     * reminders tool runs it with origin `CARD_ACTION` and `{"action":"done|later|cancel",
     * "ref":"r1","row_id":42}`; it is not a sensitive action. [rowId] is the stored row id the
     * card carries so a tap still reaches its own reminder after the conversation that made the
     * `ref` has expired (REM-04). The tool contract (P10-U3) accepts these card-origin actions
     * with their `ref` (and optional `row_id`) in addition to its model-facing `create`/`list`/
     * `cancel` actions and returns an `ok` result whose `status` names the outcome.
     */
    data class Reminder(val ref: EntityRef, val action: ReminderAction, val rowId: Long? = null) : CardAction {
        override val toolName: String = "reminders"
        override val argumentsJson: String =
            ToolJson.encode(
                ToolJson.obj("action" to action.wire, "ref" to ref.value, "row_id" to rowId),
            )
        override val sensitiveAction: SensitiveActionKind? = null
        override val target: ActionTarget? = null
    }
}

/** What a reminder-card button does through the `reminders` tool (Section 4.12). */
enum class ReminderAction(val wire: String) {
    /** Marks a fired reminder done. */
    DONE("done"),

    /** Postpones a fired reminder ("Later"). */
    LATER("later"),

    /** Removes a reminder from its list. */
    CANCEL("cancel"),
}

private const val ADD_STOP_MODE = "add_stop"

/** One button of an [EntityCard]; [primary] marks the highlighted main action. */
data class EntityCardButton(val label: String, val action: CardAction, val primary: Boolean = false)

/** One button of an [InfoCard]: a tap sends [say] to the model as the driver's words. */
data class InfoCardButton(val label: String, val say: String)

/** What a confirmation-card button does: confirm the action (optionally with a number) or cancel it. */
sealed interface ConfirmationAction {
    /** Confirms the action; [numberIndex] is the 1-based contact number when the card asks which number. */
    data class Confirm(val numberIndex: Int? = null) : ConfirmationAction

    /** Cancels the proposal. */
    data object Cancel : ConfirmationAction
}

/** One button of a [ConfirmationCard]. */
data class ConfirmationCardButton(val label: String, val action: ConfirmationAction)

/** One metric tile of an [InfoCard]; [unit] is optional and [tone] defaults to [MetricTone.NEUTRAL]. */
data class InfoMetric(
    val label: String,
    val value: String,
    val unit: String? = null,
    val tone: MetricTone = MetricTone.NEUTRAL,
)

/** One label/value row of an [InfoCard]. */
data class InfoRow(val label: String, val value: String)

/** One row of a [ListCard] with its 1-based [ordinal]; [label] is the row's main line. */
sealed interface ListCardRow {
    val ordinal: Int
    val label: String

    /** A row rendered from an entity ref; a tap sends `<driver_pick ... ref>`. */
    data class Ref(
        override val ordinal: Int,
        val ref: EntityRef,
        val name: String,
        val secondary: String? = null,
    ) : ListCardRow {
        override val label: String get() = name
    }

    /** A row rendered from a plain option text; a tap sends `<driver_pick>` with [text]. */
    data class Option(override val ordinal: Int, val text: String) : ListCardRow {
        override val label: String get() = text
    }
}

/**
 * One card the Stage can show (Section 4.11).
 *
 * [id] is the harness card id `k<n>` allocated monotonically per conversation by [CardStager]; it
 * names the card in events and `<context screen>` and is never an entity ref (Section 4.8).
 */
sealed interface CardSpec {
    val id: String

    /** The card template that renders this card. */
    val kind: VisibleCardKind
}

/** A place, charger, contact, weather or route card with harness buttons (Section 4.11). */
data class EntityCard(
    override val id: String,
    val subject: EntityCardSubject,
    val ref: EntityRef,
    val title: String,
    /** The single primary line under the title, or null when the entity has no such fact. */
    val primaryLine: String? = null,
    /** At most [CardValidator.MAX_SECONDARY_LINES] secondary lines. */
    val secondaryLines: List<String> = emptyList(),
    val buttons: List<EntityCardButton> = emptyList(),
    /**
     * Opaque ref of one image from `ImageRefStore` for the card's fixed image slot, or null
     * when the card shows no image. [CardValidator] rejects unknown or URL-shaped values.
     */
    val imageRef: String? = null,
) : CardSpec {
    override val kind: VisibleCardKind get() = VisibleCardKind.ENTITY
}

/** A numbered list of 2-4 ref rows or option rows with the question the driver answers (Section 4.11). */
data class ListCard(
    override val id: String,
    val title: String,
    val rows: List<ListCardRow>,
) : CardSpec {
    override val kind: VisibleCardKind get() = VisibleCardKind.LIST
}

/** A composed info card: metric tiles or label/value rows with say-buttons (Section 4.11). */
data class InfoCard(
    override val id: String,
    val title: String,
    val metrics: List<InfoMetric> = emptyList(),
    val rows: List<InfoRow> = emptyList(),
    val buttons: List<InfoCardButton> = emptyList(),
    /**
     * Opaque ref of one image from `ImageRefStore` for the card's fixed image slot, or null
     * when the card shows no image. [CardValidator] rejects unknown or URL-shaped values.
     */
    val imageRef: String? = null,
) : CardSpec {
    override val kind: VisibleCardKind get() = VisibleCardKind.INFO
}

/** A system confirmation card staged by the sensitive-action gate (Section 4.9); the agent cannot compose one. */
data class ConfirmationCard(
    override val id: String,
    val title: String,
    val targetLine: String? = null,
    val buttons: List<ConfirmationCardButton> = emptyList(),
    /** The gate action the card confirms. */
    val action: SensitiveActionKind,
    /** The gate target the card confirms. */
    val target: ActionTarget,
) : CardSpec {
    override val kind: VisibleCardKind get() = VisibleCardKind.CONFIRMATION
}
