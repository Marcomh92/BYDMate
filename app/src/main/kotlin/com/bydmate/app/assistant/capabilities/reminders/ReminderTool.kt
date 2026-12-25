package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.ports.LinkStatus
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.ReminderCancelResult
import com.bydmate.app.assistant.ports.ReminderFailure
import com.bydmate.app.assistant.ports.ReminderHints
import com.bydmate.app.assistant.ports.ReminderPort
import com.bydmate.app.assistant.ports.ReminderSaveResult
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.MemoryWriteDecision
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.enumItem
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.CalendarChoice
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderCalendarGateway
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.ReminderTextFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import javax.inject.Inject
import javax.inject.Singleton

/** Wire statuses of `reminders` (Section 4.11, Appendix A, plus the Done/Later card actions). */
enum class RemindersStatus {
    SAVED,
    NEEDS_CONFIRMATION,
    REMINDERS,
    CANCELLED,
    DONE,
    POSTPONED,
    PLACE_NOT_FOUND,
    PHONE_UNAVAILABLE,
    INVALID_TIME,
    PERMISSION_MISSING,
    CALENDAR_UNAVAILABLE,
    NOT_FOUND,
    OUTCOME_UNKNOWN,
    FAILED,
}

/**
 * `reminders`: create, list and cancel reminders, and answer a fired reminder card with Done or
 * Later (Section 4.5, Section 4.11, Appendix A).
 *
 * The tool is always offered: car and place reminders need no phone. Its actions have different
 * policies (Section 4.10 item 14): `list` is READ and allowed in automation turns; `create` is
 * SENSITIVE and becomes a `REMINDER_WRITE` proposal (`needs_confirmation`), or saves directly
 * when `reminders_confirm` is off and the turn is untainted; `cancel`, `done` and `later` are ACT
 * and denied in automation turns. The static policy is the most restrictive action, with
 * automation allowed so the registry still offers the tool in automation turns; the executor
 * denies the non-list actions per [policyFor].
 *
 * Time reminders go in the phone calendar; when the phone is disconnected, `create` fails with
 * `phone_unavailable` and the model offers a car-only reminder (`car_only: true`), which is
 * stored with `pending_calendar` and pushed when the link reconnects. The card actions `done`
 * and `later` are sent by the reminder card buttons as
 * `{"action":"done|later","ref":"r1","row_id":42}`; `row_id` is the stored row the card was
 * built for, so a tap resolves the right reminder even after the conversation expired (REM-04).
 */
@Singleton
@Suppress("TooManyFunctions")
class ReminderTool @Inject constructor(
    private val service: ReminderPort,
    private val placeResolver: ReminderPlaceResolver,
    private val gateway: ReminderCalendarGateway,
    private val settings: AssistantSettings,
) : Tool {

    override val name: String = "reminders"

    override val description: String =
        "Reminders. create: text plus a time (at YYYY-MM-DDTHH:MM, or in_min) or on: arrive, leave " +
            "(with place: home, work, a saved place, an address or a ref), car_start, park, " +
            "battery_below (value %), odometer (value km). repeat: once (default), daily, weekdays, " +
            "weekly, monthly, yearly, every_time; days limits weekdays. Time reminders go in the " +
            "phone calendar, the others stay in the car. create returns needs_confirmation with a " +
            "proposal unless turned off; list gives refs (r1...); cancel removes one; done and " +
            "later answer a fired reminder card."

    override val schema: ToolSchema = ToolSchema {
        enumString("action", listOf(ACTION_CREATE, ACTION_LIST, ACTION_CANCEL, ACTION_DONE, ACTION_LATER))
        string("text", maxLength = MAX_TEXT_CHARS)
        string("at", maxLength = MAX_AT_CHARS)
        integer("in_min", minimum = MIN_IN_MIN, maximum = MAX_IN_MIN)
        enumString("on", ReminderKind.entries.filter { it != ReminderKind.TIME }.map { it.wire })
        string("place", maxLength = MAX_PLACE_CHARS)
        integer("value", minimum = MIN_VALUE, maximum = MAX_VALUE)
        enumString("repeat", ReminderRepeat.entries.map { it.wire })
        array("days", enumItem(DAYS), maxItems = DAYS.size)
        string("ref")
        integer("row_id", minimum = 1, maximum = Int.MAX_VALUE.toLong())
        boolean("car_only")
        required("action")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.SENSITIVE,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = SENSITIVE_TIMEOUT_MS,
        automation = ToolAutomation.ALLOWED,
    )

    override fun policyFor(args: ValidatedArgs): ToolPolicy = when (args.enumValue("action")) {
        ACTION_LIST -> ToolPolicy(
            risk = ToolRisk.READ,
            concurrency = ToolConcurrency.READ_ONLY,
            timeoutMs = READ_TIMEOUT_MS,
            automation = ToolAutomation.ALLOWED,
        )
        ACTION_CREATE -> ToolPolicy(
            risk = ToolRisk.SENSITIVE,
            concurrency = ToolConcurrency.EXCLUSIVE,
            timeoutMs = SENSITIVE_TIMEOUT_MS,
            automation = ToolAutomation.DENIED,
        )
        else -> ToolPolicy(
            risk = ToolRisk.ACT,
            concurrency = ToolConcurrency.EXCLUSIVE,
            timeoutMs = READ_TIMEOUT_MS,
            automation = ToolAutomation.DENIED,
        )
    }

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        return when (args.enumValue("action")) {
            ACTION_CREATE -> create(args, ctx, scope)
            ACTION_LIST -> list(scope)
            ACTION_CANCEL -> cancel(args, ctx, scope)
            ACTION_DONE -> done(args, ctx, scope)
            ACTION_LATER -> later(args, ctx, scope)
            else -> ToolResult.invalidArgs("Parameter \"action\" must be create, list, cancel, done or later.")
        }
    }

    private suspend fun create(args: ValidatedArgs, ctx: ToolContext, scope: CapabilityScope): ToolResult =
        when (val parsed = parseDraft(args, scope)) {
            is DraftParse.Invalid -> parsed.result
            is DraftParse.Ready -> saveOrPropose(parsed.draft, ctx, scope)
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private suspend fun parseDraft(args: ValidatedArgs, scope: CapabilityScope): DraftParse {
        val text = args.string("text")?.trim().orEmpty()
        if (text.isEmpty()) {
            return DraftParse.Invalid(ToolResult.invalidArgs("Parameter \"text\" is required: the reminder in the driver's words."))
        }
        val at = args.string("at")?.trim()?.takeIf { it.isNotEmpty() }
        val inMin = args.int("in_min")
        val on = args.enumValue("on")
        val fieldCount = listOf(at != null, inMin != null, on != null).count { it }
        if (fieldCount != 1) {
            return DraftParse.Invalid(ToolResult.invalidArgs("Give exactly one of \"at\", \"in_min\" or \"on\"."))
        }
        val repeatRaw = args.enumValue("repeat")
        val repeat = when {
            repeatRaw == null -> ReminderRepeat.ONCE
            else -> ReminderRepeat.fromWire(repeatRaw)
                ?: return DraftParse.Invalid(ToolResult.invalidArgs(REPEAT_HINT))
        }
        val days = args.strings("days")
        val daysMask = if (days == null) {
            0
        } else {
            RecurrenceEvaluator.weekdayMaskFromWire(days)
                ?: return DraftParse.Invalid(ToolResult.invalidArgs(DAYS_HINT))
        }
        val zone = gateway.phoneZone()
        val source = scope.driverSource.trim().ifEmpty { text }
        val carOnly = args.boolean("car_only") == true
        val base = DraftBase(text, source, repeat, daysMask, zone, carOnly)
        return if (on != null) {
            parseCarOrPlace(base, on, args, scope)
        } else {
            parseTime(base, at, inMin, hasDays = days != null)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private suspend fun parseCarOrPlace(
        base: DraftBase,
        on: String,
        args: ValidatedArgs,
        scope: CapabilityScope,
    ): DraftParse {
        val text = base.text
        val source = base.source
        val repeat = base.repeat
        val daysMask = base.daysMask
        val zone = base.zone
        val carOnly = base.carOnly
        val kind = ReminderKind.fromWire(on)
            ?: return DraftParse.Invalid(ToolResult.invalidArgs(ON_HINT))
        if (repeat != ReminderRepeat.ONCE && repeat != ReminderRepeat.EVERY_TIME) {
            return DraftParse.Invalid(
                ToolResult.invalidArgs("Repeat for a car or place reminder is once or every_time; use days for weekdays."),
            )
        }
        if (carOnly) {
            return DraftParse.Invalid(ToolResult.invalidArgs("\"car_only\" is only for a time reminder when the phone isn't connected."))
        }
        var place: ResolvedPlace? = null
        var value: Int? = null
        when (kind) {
            ReminderKind.ARRIVE, ReminderKind.LEAVE -> {
                val query = args.string("place")?.trim().orEmpty()
                if (query.isEmpty()) {
                    return DraftParse.Invalid(
                        ToolResult.invalidArgs("An arrive or leave reminder needs \"place\": home, work, a saved place, an address or a ref."),
                    )
                }
                when (val resolved = placeResolver.resolve(query, scope.entities)) {
                    is PlaceResolution.Found -> place = resolved.place
                    PlaceResolution.NotFound -> return DraftParse.Invalid(
                        ToolResult.fail(RemindersStatus.PLACE_NOT_FOUND, hint = PLACE_NOT_FOUND_HINT),
                    )
                }
            }
            ReminderKind.BATTERY_BELOW -> {
                val raw = args.int("value")
                    ?: return DraftParse.Invalid(ToolResult.invalidArgs("A battery_below reminder needs \"value\" (the battery percentage)."))
                if (raw !in MIN_BATTERY_PERCENT..MAX_BATTERY_PERCENT) {
                    return DraftParse.Invalid(ToolResult.invalidArgs("Parameter \"value\" for battery_below is a battery percentage from 1 to 100."))
                }
                value = raw
            }
            ReminderKind.ODOMETER -> {
                value = args.int("value")
                    ?: return DraftParse.Invalid(ToolResult.invalidArgs("An odometer reminder needs \"value\" (kilometres)."))
            }
            else -> Unit
        }
        val trigger = ReminderTextFormat.trigger(
            ReminderTextFormat.TriggerFields(kind = kind, value = value, label = place?.label, zone = zone),
        )
        val draft = ReminderDraft(
            text = text,
            source = source,
            kind = kind,
            trigger = ReminderTextFormat.capitalized(trigger),
            where = ReminderTextFormat.proposalWhere(kind, place?.label),
            repeat = repeat,
            daysMask = daysMask,
            placeId = place?.placeId,
            lat = place?.lat,
            lon = place?.lon,
            label = place?.label,
            value = value,
        )
        return DraftParse.Ready(draft)
    }

    private fun parseTime(
        base: DraftBase,
        at: String?,
        inMin: Int?,
        hasDays: Boolean,
    ): DraftParse {
        val text = base.text
        val source = base.source
        val repeat = base.repeat
        val daysMask = base.daysMask
        val zone = base.zone
        // With phone calendar use off (D-1) every time reminder is a car reminder.
        val carOnly = base.carOnly || !settings.linkUseCalendar()
        if (repeat == ReminderRepeat.EVERY_TIME) {
            return DraftParse.Invalid(
                ToolResult.invalidArgs("Repeat every_time is only for car and place reminders; for time reminders use once, daily, weekdays, weekly, monthly or yearly."),
            )
        }
        if (hasDays && repeat != ReminderRepeat.WEEKLY) {
            return DraftParse.Invalid(
                ToolResult.invalidArgs("Parameter \"days\" is only for a car or place reminder (on) or a weekly time reminder."),
            )
        }
        val now = gateway.nowMs()
        val atMs = resolveAtMs(at, inMin, now, zone) ?: return DraftParse.Invalid(
            if (at != null) {
                ToolResult.fail(RemindersStatus.INVALID_TIME, hint = AT_HINT)
            } else {
                ToolResult.invalidArgs("Parameter \"in_min\" must be from 1 to 10080 minutes.")
            },
        )
        if (at != null && atMs <= now) {
            return DraftParse.Invalid(ToolResult.fail(RemindersStatus.INVALID_TIME, hint = PAST_HINT))
        }
        weekdayTimeFailure(atMs, base, hasDays)?.let { return it }
        val rrule = RecurrenceEvaluator.rruleFor(repeat, daysMask, atMs, zone)
        val trigger = ReminderTextFormat.trigger(
            ReminderTextFormat.TriggerFields(kind = ReminderKind.TIME, atMs = atMs, rrule = rrule, zone = zone, nowMs = now),
        )
        val draft = ReminderDraft(
            text = text,
            source = source,
            kind = ReminderKind.TIME,
            trigger = ReminderTextFormat.capitalized(trigger),
            where = ReminderTextFormat.proposalWhere(ReminderKind.TIME, null, carOnly),
            repeat = repeat,
            atMs = atMs,
            rrule = rrule,
            carOnly = carOnly,
        )
        return DraftParse.Ready(draft)
    }

    /**
     * Checks the repeat against the resolved start weekday: `weekdays` must start on Mon-Fri (the
     * phone requires BYDAY to include the start day), and a weekly `days` mask must include it.
     */
    private fun weekdayTimeFailure(atMs: Long, base: DraftBase, hasDays: Boolean): DraftParse.Invalid? {
        val startDay = Instant.ofEpochMilli(atMs).atZone(base.zone).dayOfWeek
        if (base.repeat == ReminderRepeat.WEEKDAYS &&
            (startDay == DayOfWeek.SATURDAY || startDay == DayOfWeek.SUNDAY)
        ) {
            return DraftParse.Invalid(
                ToolResult.fail(
                    RemindersStatus.INVALID_TIME,
                    hint = "Weekdays repeats Monday to Friday; the start must be a weekday. Ask for the next weekday (Monday).",
                ),
            )
        }
        if (base.repeat == ReminderRepeat.WEEKLY && hasDays &&
            base.daysMask and RecurrenceEvaluator.weekdayBit(startDay) == 0
        ) {
            return DraftParse.Invalid(
                ToolResult.invalidArgs("For a weekly reminder, \"days\" must include the start day."),
            )
        }
        return null
    }

    private fun resolveAtMs(at: String?, inMin: Int?, now: Long, zone: ZoneId): Long? {
        if (at != null) {
            val local = parseLocalMinute(at) ?: return null
            return ZonedDateTime.of(local, zone).toInstant().toEpochMilli()
        }
        val minutes = inMin ?: return null
        if (minutes !in MIN_IN_MIN.toInt()..MAX_IN_MIN.toInt()) return null
        return now + minutes * 60_000L
    }

    private fun parseLocalMinute(raw: String): LocalDateTime? {
        if (!AT_PATTERN.matches(raw)) return null
        return try {
            LocalDateTime.parse(raw, AT_FORMATTER)
        } catch (error: DateTimeParseException) {
            null
        }
    }

    @Suppress("ReturnCount") // precondition failure, direct save, then the gate decision
    private suspend fun saveOrPropose(draft: ReminderDraft, ctx: ToolContext, scope: CapabilityScope): ToolResult {
        // A linked time reminder needs the phone's calendar now, before a question is asked.
        if (draft.kind == ReminderKind.TIME && !draft.carOnly) {
            timePreconditionFailure()?.let { return it }
        }
        // The write guard also remembers untrusted content of the previous turn.
        val memoryDecision = scope.memoryGuard.check(ctx.origin.toActionOrigin())
        val trusted = !ctx.isTainted && memoryDecision == MemoryWriteDecision.ALLOWED
        if (!settings.remindersConfirm() && trusted) return directSave(draft, scope)
        val key = targetKey(draft)
        val decision = scope.gate.check(
            SensitiveActionKind.REMINDER_WRITE,
            ActionTarget.ReminderWrite(key),
            GateContext(
                origin = ctx.origin.toActionOrigin(),
                turnId = scope.turnId,
                tappedCard = scope.tappedCard,
            ),
        )
        return when (decision) {
            is GateDecision.Denied -> denied(decision.reason)
            GateDecision.Allowed -> directSave(draft, scope)
            is GateDecision.ConfirmationRequired -> propose(draft, decision.proposal, scope)
        }
    }

    /**
     * Returns the failure result for a linked time reminder when the phone calendar cannot be
     * used now (link down, no calendar, permission missing); null when it can.
     */
    private suspend fun timePreconditionFailure(): ToolResult? {
        if (!gateway.isConnected()) {
            return ToolResult.fail(RemindersStatus.PHONE_UNAVAILABLE, hint = ReminderHints.PHONE_UNAVAILABLE)
        }
        return when (val choice = gateway.resolveCalendarId()) {
            is CalendarChoice.Selected -> null
            CalendarChoice.NoCalendar ->
                ToolResult.fail(RemindersStatus.CALENDAR_UNAVAILABLE, hint = ReminderHints.CALENDAR_MISSING)
            is CalendarChoice.Unavailable -> when (choice.status) {
                LinkStatus.PHONE_UNAVAILABLE ->
                    ToolResult.fail(RemindersStatus.PHONE_UNAVAILABLE, hint = ReminderHints.PHONE_UNAVAILABLE)
                LinkStatus.PERMISSION_MISSING ->
                    ToolResult.fail(RemindersStatus.PERMISSION_MISSING, hint = ReminderHints.PERMISSION_MISSING)
                else ->
                    ToolResult.fail(RemindersStatus.CALENDAR_UNAVAILABLE, hint = ReminderHints.saveFailureHint(choice.status))
            }
        }
    }

    private fun denied(reason: GateDenyReason): ToolResult = when (reason) {
        GateDenyReason.NOT_IN_AUTOMATION ->
            ToolResult.notAllowed("Reminders can only be created in a driver turn, not in an automation.")
        GateDenyReason.CONFIRMATION_VISIBLE ->
            ToolResult.notAllowed("A confirmation is already on screen; finish it before saving another reminder.")
        GateDenyReason.INVALID_TARGET ->
            ToolResult.notAllowed("This reminder can't be saved in this turn.")
    }

    private fun propose(draft: ReminderDraft, proposal: Proposal, scope: CapabilityScope): ToolResult {
        val summary = summaryOf(draft)
        val arguments = ReminderProposalCodec.encode(draft)
        val registered = scope.gate.registry.register(proposal, summary, arguments)
            ?: return ToolResult.fail(RemindersStatus.FAILED, hint = "The reminder couldn't be staged. Ask the driver again.")
        val ref = registered.ref
            ?: return ToolResult.fail(RemindersStatus.FAILED, hint = "The reminder couldn't be staged. Ask the driver again.")
        return ToolResult.ok(
            RemindersStatus.NEEDS_CONFIRMATION,
            "proposal" to ref,
            "summary" to summary,
            hint = askHint(draft),
        )
    }

    private suspend fun directSave(draft: ReminderDraft, scope: CapabilityScope): ToolResult {
        val opKey = PhoneLinkContract.newOpKey()
        val result = if (draft.kind == ReminderKind.TIME) {
            saveTime(draft, opKey)
        } else {
            ReminderSaveResult.Saved(service.saveCarOrPlace(draft.toRow(opKey)), pendingCalendar = false)
        }
        return when (result) {
            is ReminderSaveResult.Saved -> savedResult(result.row, scope)
            is ReminderSaveResult.Failed -> failureResult(result.failure, result.hint)
        }
    }

    private suspend fun saveTime(draft: ReminderDraft, opKey: String): ReminderSaveResult {
        val atMs = draft.atMs
            ?: return ReminderSaveResult.Failed(ReminderFailure.FAILED, ReminderHints.SAVE_FAILED)
        return service.saveTimeReminder(
            text = draft.text,
            source = draft.source,
            atMs = atMs,
            repeat = draft.repeat,
            rrule = draft.rrule,
            opKey = opKey,
            carOnly = draft.carOnly,
        )
    }

    private fun savedResult(row: ReminderEntity, scope: CapabilityScope): ToolResult {
        val entity = service.view(scope.entities, row, scope.turnId)
        val view = ModelViews.reminderView(entity).toPayload()
        return ToolResult.ok(RemindersStatus.SAVED, "ref" to entity.ref.value, "reminder" to view)
    }

    private suspend fun list(scope: CapabilityScope): ToolResult {
        val rows = service.active()
        val items = rows.map { row ->
            val entity = service.view(scope.entities, row, scope.turnId)
            ModelViews.reminderView(entity).toPayload()
        }
        return ToolResult.ok(RemindersStatus.REMINDERS, "reminders" to items)
    }

    private suspend fun cancel(args: ValidatedArgs, ctx: ToolContext, scope: CapabilityScope): ToolResult =
        when (val lookup = resolveRow(args, ctx, scope)) {
            is RowLookup.Invalid -> lookup.result
            is RowLookup.Found -> when (val result = service.cancel(lookup.row)) {
                ReminderCancelResult.Cancelled -> {
                    service.forget(scope.entities, lookup.row.id)
                    val keptOnPhone = lookup.row.calendarEventId != null && !settings.linkUseCalendar()
                    ToolResult.ok(
                        RemindersStatus.CANCELLED,
                        "ref" to lookup.ref.value,
                        hint = KEPT_ON_PHONE_HINT.takeIf { keptOnPhone },
                    )
                }
                is ReminderCancelResult.Failed -> failureResult(result.failure, result.hint)
            }
        }

    private suspend fun done(args: ValidatedArgs, ctx: ToolContext, scope: CapabilityScope): ToolResult =
        when (val lookup = resolveRow(args, ctx, scope)) {
            is RowLookup.Invalid -> lookup.result
            is RowLookup.Found -> requireFired(lookup.row) ?: markDone(lookup, scope)
        }

    private suspend fun markDone(lookup: RowLookup.Found, scope: CapabilityScope): ToolResult {
        val updated = service.markDone(lookup.row.id)
            ?: return ToolResult.fail(RemindersStatus.NOT_FOUND, hint = "That reminder isn't there any more.")
        service.view(scope.entities, updated, scope.turnId)
        service.recordDone(lookup.ref)
        return ToolResult.ok(RemindersStatus.DONE, "ref" to lookup.ref.value)
    }

    private suspend fun later(args: ValidatedArgs, ctx: ToolContext, scope: CapabilityScope): ToolResult =
        when (val lookup = resolveRow(args, ctx, scope)) {
            is RowLookup.Invalid -> lookup.result
            is RowLookup.Found -> requireFired(lookup.row) ?: postpone(lookup, scope)
        }

    private suspend fun postpone(lookup: RowLookup.Found, scope: CapabilityScope): ToolResult {
        val updated = service.postpone(lookup.row.id)
            ?: return ToolResult.fail(RemindersStatus.NOT_FOUND, hint = "That reminder isn't there any more.")
        service.view(scope.entities, updated, scope.turnId)
        service.recordPostponed(lookup.ref)
        return ToolResult.ok(RemindersStatus.POSTPONED, "ref" to lookup.ref.value)
    }

    /** Done and Later answer a fired reminder card, so they are rejected for a row never announced. */
    private fun requireFired(row: ReminderEntity): ToolResult? =
        if (row.firedCount <= 0 || row.lastFiredAt == null) {
            ToolResult.invalidArgs("That reminder hasn't been announced yet; use cancel to remove it.")
        } else {
            null
        }

    private suspend fun resolveRow(args: ValidatedArgs, ctx: ToolContext, scope: CapabilityScope): RowLookup {
        // Only card buttons send `row_id`; the model names a reminder by its ref.
        val rowId = args.int("row_id")?.toLong()?.takeIf { ctx.origin == ToolOrigin.CARD_ACTION }
        if (rowId != null) {
            val row = service.byId(rowId)
                ?: return RowLookup.Invalid(
                    ToolResult.fail(RemindersStatus.NOT_FOUND, hint = "That reminder isn't there any more. Call reminders{list} again."),
                )
            val ref = service.view(scope.entities, row, scope.turnId).ref
            return RowLookup.Found(ref, row)
        }
        val ref = EntityRef.parseOrNull(args.string("ref")?.trim())
        if (ref == null || ref.kind != EntityKind.REMINDER) {
            return RowLookup.Invalid(ToolResult.invalidArgs("Parameter \"ref\" must be a reminder ref like \"r1\"."))
        }
        val mappedRowId = service.rowIdFor(scope.entities, ref)
            ?: return RowLookup.Invalid(
                ToolResult.fail(RemindersStatus.NOT_FOUND, hint = "That reminder isn't in this conversation any more. Call reminders{list} again."),
            )
        val row = service.byId(mappedRowId)
            ?: return RowLookup.Invalid(
                ToolResult.fail(RemindersStatus.NOT_FOUND, hint = "That reminder isn't there any more. Call reminders{list} again."),
            )
        return RowLookup.Found(ref, row)
    }

    private fun failureResult(failure: ReminderFailure, hint: String): ToolResult {
        val status = when (failure) {
            ReminderFailure.PHONE_UNAVAILABLE -> RemindersStatus.PHONE_UNAVAILABLE
            ReminderFailure.PERMISSION_MISSING -> RemindersStatus.PERMISSION_MISSING
            ReminderFailure.CALENDAR_UNAVAILABLE -> RemindersStatus.CALENDAR_UNAVAILABLE
            ReminderFailure.OUTCOME_UNKNOWN -> RemindersStatus.OUTCOME_UNKNOWN
            ReminderFailure.FAILED -> RemindersStatus.FAILED
        }
        return ToolResult.fail(status, hint = hint)
    }

    private fun summaryOf(draft: ReminderDraft): String {
        val trigger = draft.trigger.replaceFirstChar { it.lowercase() }
        return if (draft.kind == ReminderKind.TIME && !draft.carOnly) {
            "Reminder '${draft.text}' $trigger in the phone calendar"
        } else {
            "Reminder '${draft.text}' $trigger"
        }
    }

    private fun askHint(draft: ReminderDraft): String =
        "Ask: \"Save the reminder '${draft.text}' (${draft.trigger.lowercase()})?\""

    private fun targetKey(draft: ReminderDraft): String = buildString {
        append(draft.kind.wire)
        append('|').append(draft.text)
        append('|').append(draft.repeat.wire)
        draft.atMs?.let { append('|').append(it) }
        draft.rrule?.let { append('|').append(it) }
        draft.label?.let { append('|').append(it) }
        draft.value?.let { append('|').append(it) }
        append('|').append(draft.daysMask)
    }

    private fun ReminderDraft.toRow(opKey: String): ReminderEntity = ReminderEntity(
        text = text,
        source = source,
        kind = kind.wire,
        placeId = placeId,
        lat = lat,
        lon = lon,
        label = label,
        radiusM = radiusM,
        value = value,
        daysMask = daysMask,
        repeat = repeat.wire,
        state = ReminderState.ACTIVE.wire,
        createdAt = 0L,
        updatedAt = 0L,
        pendingOpKey = opKey,
    )

    /** Trigger-independent fields every parsed reminder draft is built from. */
    private data class DraftBase(
        val text: String,
        val source: String,
        val repeat: ReminderRepeat,
        val daysMask: Int,
        val zone: ZoneId,
        val carOnly: Boolean,
    )

    private sealed interface DraftParse {
        data class Ready(val draft: ReminderDraft) : DraftParse
        data class Invalid(val result: ToolResult) : DraftParse
    }

    private sealed interface RowLookup {
        data class Found(val ref: EntityRef, val row: ReminderEntity) : RowLookup
        data class Invalid(val result: ToolResult) : RowLookup
    }

    companion object {
        const val MAX_TEXT_CHARS = 120
        const val MAX_AT_CHARS = 16
        const val MIN_IN_MIN = 1L
        const val MAX_IN_MIN = 10080L
        const val MAX_PLACE_CHARS = 120
        const val MIN_VALUE = 1L
        const val MAX_VALUE = 2_000_000L
        const val READ_TIMEOUT_MS = 6_000L
        const val SENSITIVE_TIMEOUT_MS = 10_000L

        /** Action names of the tool, including the Done and Later reminder-card buttons. */
        const val ACTION_CREATE = "create"
        const val ACTION_LIST = "list"
        const val ACTION_CANCEL = "cancel"
        const val ACTION_DONE = "done"
        const val ACTION_LATER = "later"

        private const val MIN_BATTERY_PERCENT = 1
        private const val MAX_BATTERY_PERCENT = 100

        private val DAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

        private val AT_PATTERN = Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")
        private val AT_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm").withResolverStyle(ResolverStyle.STRICT)

        private const val AT_HINT = "Parameter \"at\" must be a time like 2026-12-23T17:00."
        private const val PAST_HINT = "That time is in the past. Ask the driver for the reminder time."
        private const val REPEAT_HINT = "Parameter \"repeat\" must be once, every_time, daily, weekdays, weekly, monthly or yearly."
        private const val DAYS_HINT = "Parameter \"days\" accepts mon, tue, wed, thu, fri, sat and sun."
        private const val ON_HINT = "Parameter \"on\" must be arrive, leave, car_start, park, battery_below or odometer."
        private const val KEPT_ON_PHONE_HINT =
            "Removed from the car. Phone calendar use is off, so the item is still in the phone calendar; tell the driver."
        private const val PLACE_NOT_FOUND_HINT =
            "Couldn't find that place. Ask for a full address, a saved place, or Home/Work."
    }
}
