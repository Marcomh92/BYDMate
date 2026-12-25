package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.ports.CalendarReadPort
import com.bydmate.app.assistant.ports.LinkClockSync
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import java.util.Locale

/** Wire statuses of `calendar_change` (Appendix A). */
enum class CalendarChangeStatus {
    /** A proposal was staged (`x<n>`) with its summary and conflicts; ask, then confirm. */
    NEEDS_CONFIRMATION,

    /** No default calendar: the agent asks which of the writable `options` to use. */
    CHOOSE_CALENDAR,

    /** The phone isn't connected, or answered `unavailable`. */
    PHONE_UNAVAILABLE,

    /** The phone needs a calendar permission. */
    PERMISSION_MISSING,

    /** The event is organized by someone else; it can only be changed on the phone. */
    NOT_ORGANIZER,

    /** The event has other attendees; it can only be changed on the phone. */
    HAS_ATTENDEES,

    /** The event's calendar is read-only on the phone. */
    READ_ONLY_CALENDAR,

    /** The start, end or duration is invalid, or a repeating series would move to another day. */
    INVALID_TIME,

    /** The car's and the phone's clocks differ by more than five minutes; writes are refused. */
    CLOCK_MISMATCH,

    /** The event no longer exists on the phone (or its ref is unknown). */
    NOT_FOUND,

    /** Any other failure, including rate limiting (the hint gives the wait). */
    FAILED,
}

/**
 * `calendar_change`: creates, moves or cancels an event in the driver's calendar (Section 4.4.5,
 * Appendix A).
 *
 * The tool never writes: it plans the change and stages a v3 proposal through the gate
 * ([SensitiveActionKind.CALENDAR_WRITE], target [ActionTarget.CalendarWrite]), answering
 * `needs_confirmation` with the proposal ref, its summary, any overlapping events and the hint
 * to ask the driver; after a clear yes the agent calls `confirm`, and the
 * [CalendarWriteHandler] runs the write and speaks the app confirmation. Without a default
 * calendar a create answers `choose_calendar` with the writable calendar names. Times resolve in
 * the phone's time zone; writes are refused with `clock_mismatch` when the clock offset exceeds
 * five minutes.
 *
 * The tool is SENSITIVE and EXCLUSIVE with a 6-second budget, denied in automation and SYSTEM
 * turns, and offered only when the persisted calendar capability is available (AV-08, AV-22).
 */
class CalendarChangeTool internal constructor(
    private val port: CalendarPort,
    private val settings: AssistantSettings,
    private val clockSync: LinkClockSync,
    private val service: CalendarReadPort,
    private val store: CalendarWriteStore,
) : Tool {

    override val name: String = "calendar_change"

    override val description: String =
        "Add, move or cancel an event in the driver's calendar. create: title and start " +
            "(YYYY-MM-DDTHH:MM, or a date with all_day), plus duration_min or end, location, repeat, " +
            "calendar (name). update: ref plus the fields to change. delete: ref. scope: this or all " +
            "for repeating events. Events with other attendees can't be changed. Returns " +
            "needs_confirmation with a proposal and any conflicts (ask the question from the hint; " +
            "after the driver's yes call confirm), or choose_calendar (ask which calendar)."

    override val schema: ToolSchema = ToolSchema {
        enumString("action", listOf("create", "update", "delete"))
        string("ref")
        string("title", maxLength = 80)
        string("start", maxLength = 16)
        string("end", maxLength = 16)
        integer("duration_min", minimum = 0, maximum = 1440)
        boolean("all_day")
        string("location", maxLength = 160)
        enumString("repeat", listOf("none", "daily", "weekdays", "weekly", "monthly", "yearly"))
        enumString("scope", listOf("this", "all"))
        string("calendar", maxLength = 40)
        required("action")
        requiredWhen("title", "action", "create")
        requiredWhen("start", "action", "create")
        requiredWhen("ref", "action", "update")
        requiredWhen("ref", "action", "delete")
        atMostOneOf("end", "duration_min")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.SENSITIVE,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = TOOL_TIMEOUT_MS,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.calendarAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val action = args.enumValue("action")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (action != ACTION_CREATE && action != ACTION_UPDATE && action != ACTION_DELETE) {
            return ToolResult.invalidArgs(ACTION_HINT)
        }
        if (clockSync.isClockMismatch()) {
            return ToolResult.fail(CalendarChangeStatus.CLOCK_MISMATCH, hint = CalendarLinkHints.CLOCK_MISMATCH_HINT)
        }
        val planner = CalendarWritePlanner(port, settings, clockSync, service)
        val outcome = when (action) {
            ACTION_CREATE -> planner.planCreate(args, scope)
            ACTION_UPDATE -> planner.planUpdate(args, scope)
            else -> planner.planDelete(args, scope)
        }
        return when (outcome) {
            is PlanOutcome.InvalidArgs -> ToolResult.invalidArgs(outcome.hint)
            is PlanOutcome.Rejected -> ToolResult.fail(outcome.status, hint = outcome.hint)
            is PlanOutcome.ChooseCalendar -> ToolResult.ok(
                CalendarChangeStatus.CHOOSE_CALENDAR,
                "options" to outcome.options,
                hint = outcome.hint,
            )
            is PlanOutcome.Ready -> propose(outcome, scope, ctx)
        }
    }

    private fun propose(outcome: PlanOutcome.Ready, scope: CapabilityScope, ctx: ToolContext): ToolResult {
        val meta = outcome.write.meta
        val gateContext = GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = scope.confirmAllCalls,
            tappedCard = scope.tappedCard,
        )
        val decision = scope.gate.check(
            SensitiveActionKind.CALENDAR_WRITE,
            ActionTarget.CalendarWrite(meta.proposalKey),
            gateContext,
        )
        val staged = when (decision) {
            is GateDecision.ConfirmationRequired -> decision.proposal
            GateDecision.Allowed -> return ToolResult.fail(
                CalendarChangeStatus.FAILED,
                hint = CalendarLinkHints.PROPOSAL_NEEDS_CONFIRM_HINT,
            )
            is GateDecision.Denied -> return ToolResult.fail(
                CalendarChangeStatus.FAILED,
                hint = CalendarLinkHints.PROPOSAL_NOT_ALLOWED_HINT,
            )
        }
        val registered = scope.gate.registry.register(staged, meta.summary, meta.normalizedArguments)
            ?: return ToolResult.fail(CalendarChangeStatus.FAILED, hint = CalendarLinkHints.PROPOSAL_FAILED_HINT)
        val opKey = registered.opKey
        val ref = registered.ref
        if (opKey == null || ref == null) {
            // Never leave a half-registered proposal open (confirmable without a staged write).
            scope.gate.registry.abandon(registered.id)
            return ToolResult.fail(CalendarChangeStatus.FAILED, hint = CalendarLinkHints.PROPOSAL_FAILED_HINT)
        }
        store.put(opKey, outcome.write)
        return ToolResult.ok(
            CalendarChangeStatus.NEEDS_CONFIRMATION,
            "proposal" to ref,
            "summary" to meta.summary,
            "conflicts" to meta.conflicts.entries.takeIf { it.isNotEmpty() },
            hint = outcome.hint,
            untrusted = meta.conflicts.hasThirdPartyText,
        )
    }

    companion object {
        private const val TOOL_TIMEOUT_MS = 6_000L

        private const val ACTION_HINT = "Parameter \"action\" must be create, update or delete."
    }
}
