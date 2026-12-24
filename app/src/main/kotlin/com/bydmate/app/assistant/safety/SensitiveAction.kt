package com.bydmate.app.assistant.safety

import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef

/** The kinds of sensitive action the gate guards (AV-04, Section 4.9). */
enum class SensitiveActionKind(val wire: String) {
    /** Dial a contact or place; the target must be an entity ref, never a model-supplied number. */
    CALL("call"),

    /** A dangerous vehicle command; the target carries the command and its exact arguments. */
    VEHICLE_COMMAND("vehicle_command"),

    /** Erase every stored fact (`forget{all}`). */
    FORGET_ALL("forget_all"),

    /** A calendar create, update or delete (AV-17): confirmed with `confirm{proposal}` or a tap. */
    CALENDAR_WRITE("calendar_write"),

    /** An outgoing message write (AV-17): confirmed with `confirm{proposal}` or a tap. */
    MESSAGE_WRITE("message_write"),

    /** A reminder write, phone-calendar or car/place (AV-17): confirmed with `confirm{proposal}` or a tap. */
    REMINDER_WRITE("reminder_write"),
}

/** Origin of the turn an action runs in; mirrors the turn origin of Section 4.3. */
enum class ActionOrigin {
    VOICE,
    TYPED,
    CARD_TAP,
    CARD_ACTION,
    AUTOMATION,
    SYSTEM,
}

/**
 * Identity of what a sensitive action acts on; equality defines "the same target" for proposals.
 *
 * A call target is always an [Entity] carrying a well-formed entity ref of a contact or place, so
 * a model-supplied phone number or other raw string can never become a call target; the entity
 * store resolves the ref at execution time. A vehicle command target includes the exact arguments
 * a confirmation covers, so a confirmed retry must repeat the same arguments.
 */
sealed interface ActionTarget {
    /** An entity from this conversation's store; a call requires a contact or place ref. */
    data class Entity(val ref: EntityRef) : ActionTarget

    /** A dangerous vehicle command with the exact arguments a confirmation covers. */
    data class VehicleCommand(val command: String, val value: String? = null) : ActionTarget

    /** Forgetting every fact stored in memory. */
    data object ForgetAll : ActionTarget

    /** A calendar write, identified by a stable [key]. */
    data class CalendarWrite(val key: String) : ActionTarget

    /** An outgoing message write, identified by a stable [key]. */
    data class MessageWrite(val key: String) : ActionTarget

    /** A reminder write, identified by a stable [key]. */
    data class ReminderWrite(val key: String) : ActionTarget
}

/** The action and target a tapped harness card carries; a tap on it confirms that pair. */
data class TappedCardAction(val action: SensitiveActionKind, val target: ActionTarget)

/**
 * True when [action] can act on [target]: a call needs a contact or place entity ref, and every
 * other routed action needs its own target variant.
 */
fun isRoutedPair(action: SensitiveActionKind, target: ActionTarget): Boolean = when (action) {
    SensitiveActionKind.CALL -> target is ActionTarget.Entity &&
        (target.ref.kind == EntityKind.CONTACT || target.ref.kind == EntityKind.PLACE)
    SensitiveActionKind.VEHICLE_COMMAND -> target is ActionTarget.VehicleCommand
    SensitiveActionKind.FORGET_ALL -> target is ActionTarget.ForgetAll
    SensitiveActionKind.CALENDAR_WRITE -> target is ActionTarget.CalendarWrite
    SensitiveActionKind.MESSAGE_WRITE -> target is ActionTarget.MessageWrite
    SensitiveActionKind.REMINDER_WRITE -> target is ActionTarget.ReminderWrite
}

/**
 * True for the v3 write kinds (AV-17): calendar, message and reminder writes run as proposals
 * with a model-facing ref `x<n>`, are confirmed with `confirm{proposal}` or a card tap, and
 * never pass the v2 presentation rule.
 */
val SensitiveActionKind.isV3Write: Boolean
    get() = this == SensitiveActionKind.CALENDAR_WRITE ||
        this == SensitiveActionKind.MESSAGE_WRITE ||
        this == SensitiveActionKind.REMINDER_WRITE

/**
 * True when a turn of this origin may create a v3 write proposal (AV-17): driver turns only
 * (voice, typed or a confirmation-card action). App code that delivers an initiative's proposal
 * (the running-late offer, Section 4.8.5) uses [ActionOrigin.CARD_ACTION] as well. AUTOMATION and
 * SYSTEM turns never create or confirm proposals.
 */
val ActionOrigin.canCreateProposal: Boolean
    get() = this == ActionOrigin.VOICE || this == ActionOrigin.TYPED || this == ActionOrigin.CARD_ACTION

/**
 * True when a turn of this origin may confirm a v3 write proposal with `confirm` (AV-17 (a)):
 * only a driver's voice or typed turn.
 */
val ActionOrigin.canConfirmProposal: Boolean
    get() = this == ActionOrigin.VOICE || this == ActionOrigin.TYPED
