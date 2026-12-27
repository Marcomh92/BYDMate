package com.bydmate.app.assistant.capabilities.phone

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.places.toEntity
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.CONTACTS_LOADING_HINT
import com.bydmate.app.assistant.ports.CONTACTS_UNAVAILABLE_HINT
import com.bydmate.app.assistant.ports.ContactDetailsOutcome
import com.bydmate.app.assistant.ports.ContactDetailsRecord
import com.bydmate.app.assistant.ports.ContactMatch
import com.bydmate.app.assistant.ports.ContactSearchOutcome
import com.bydmate.app.assistant.ports.ContactsPort
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.ports.PlaceDetailsOutcome
import com.bydmate.app.assistant.ports.PlaceDetailsRequest
import com.bydmate.app.assistant.ports.PlaceNear
import com.bydmate.app.assistant.ports.PlaceRecord
import com.bydmate.app.assistant.ports.PlaceSearchOutcome
import com.bydmate.app.assistant.ports.PlaceSearchPort
import com.bydmate.app.assistant.ports.PlaceSearchRequest
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.contactMissHint
import com.bydmate.app.assistant.ports.namesHeardAs
import com.bydmate.app.assistant.ports.notFoundHint
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.ConfirmationStatus
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolJson
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import javax.inject.Inject
import kotlinx.coroutines.withTimeoutOrNull

/** Wire statuses of `call` (Section 4.7, Appendix A). */
enum class CallStatus {
    CALLING,
    DIAL_OPENED,
    NEEDS_CONFIRMATION,
    CHOOSE_NUMBER,
    MULTIPLE,
    NOT_FOUND,
    ALREADY_CALLED,
    NO_NUMBER,
    UNKNOWN_REF,
    PERMISSION_DENIED,
    CALL_FAILED,
    NO_LOCATION,
    KEY_MISSING,
    NOT_IN_AUTOMATION,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,

    /** The phonebook was still loading over Bluetooth at the search deadline (D1.4). */
    CONTACTS_LOADING,
}

/**
 * `call`: phones a contact or place by ref or by name (Section 4.7, Section 4.9, Appendix A).
 *
 * The tool never dials. Every call passes the [SensitiveActionGate] with the target entity ref:
 * a confirmation returns `needs_confirmation` or `choose_number` with outcome-specific guidance.
 * When the gate allows a dial, the tool runs [DialerPort.preflight] so `permission_denied` and
 * `call_failed` keep the turn alive, claims the turn's single call slot on the turn's
 * [CapabilityScope] and returns `calling` or `dial_opened` with `endsTurn = true`. The claimed
 * [DialRequest] is the harness side channel: the app speaks "Calling {name}" and then places the
 * call through [DialerPort.dial], reporting a post-announcement failure as an event. A second
 * `call` in the same turn fails with `already_called` instead of placing another call.
 *
 * Every hop to [DialerPort] hands over the stored number exactly as the contact or place carries
 * it: dialability is checked with `PhoneNumbers.dialString`, and what is dialed is the stored
 * string, never a matching normal form (D6.2).
 *
 * Outcome hints follow the turn's `cardsEnabled`: with cards on they may mention the confirmation
 * card and a tap; with cards off they offer the voice answer only (no `show_list`, no tap).
 * `choose_number` carries the tap promise only when the gate staged a confirmation proposal and
 * cards are on; on the gate's presentation shortcut (the gate allowed the target before staging)
 * or with cards off, no number-picker card exists on that path.
 *
 * Resolution by `name` searches contacts first (unless `kind` is `place`), then places near the
 * car. Several contact matches are always answered with `multiple`, even when one has exactly the
 * asked name: the model decides from its context who is meant, and the gate applies to that pick
 * as to any other. The contacts search passes an epoch-ms deadline of the remaining tool budget minus
 * [AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS]; a phonebook still loading at that deadline is
 * answered with `contacts_loading` and the loading hint, without a place fallthrough (D1.2,
 * D1.4). On an open lookup (no `kind: contact`), a contacts failure for any reason other than a
 * denied permission falls through to places; a denied permission stays an honest
 * `permission_denied`. The discarded contacts failure is recorded in the agent trace
 * (`call-contacts-fallthrough`, with its lookup stage and reason) before the place search runs.
 * When the phone's contacts were unavailable, a place search that matches nothing or fails answers
 * `unavailable` with the contacts hint, never `not_found`.
 * A name that matched no contact but is a saved misheard form ([NameHintsPort]) is answered with
 * `not_found` naming the saved names instead of a place search; `kind: place` still searches places.
 * Any other place answer after a contact miss says that no contact matched, so the model can still
 * recognise a misheard person.
 * Repeated lookups for the same contact lookup key or place provider id
 * reuse the stored entity and its ref, so a confirmation retry by name targets the ref the
 * question staged. A contact summary upgrades its numbers within
 * [AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS] before dialing or asking; a place summary without
 * a phone upgrades its details within the same budget and otherwise fails with `no_number`.
 * Places have one phone, so `number` is rejected when the target is a place.
 */
@Suppress("TooManyFunctions") // one decision tree: resolve -> gate -> preflight -> claim
class CallTool @Inject constructor(
    private val contacts: ContactsPort,
    private val places: PlaceSearchPort,
    private val dialer: DialerPort,
    private val names: NameHintsPort = NameHintsPort.None,
) : Tool {
    override val name: String = "call"

    override val description: String =
        "Phone a contact or place. Give one of ref or name, never both. With ref, pass ONLY ref " +
            "(kind only with name). \"Call them/him/her/it\" about a place or contact: use its " +
            "ref; name only when no ref exists. By name: contacts first, then nearby places. " +
            "number is a label or index string (\"mobile\", \"1\"), never JSON. Results: calling " +
            "(app announces and dials; say nothing), needs_confirmation (ask \"Call <name>?\" and " +
            "wait), choose_number (which number; never show_list), multiple (which one), " +
            "not_found, contacts_loading (still loading; retry shortly). After a yes, pick or " +
            "number, call again with the ref."

    override val schema: ToolSchema = ToolSchema {
        string("ref")
        string("name", maxLength = 80)
        enumString("kind", listOf("contact", "place"), "Only search this kind")
        string("number", "Number label as in the result (e.g. mobile) or its index", maxLength = 20)
        exactlyOneOf("ref", "name")
        onlyWith("kind", "name")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.SENSITIVE,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = AssistantBudgets.TOOL_TIMEOUT_MS,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val ref = args.string("ref")?.trim()
        val name = args.string("name")?.trim()
        val kind = args.enumValue("kind")
        val number = args.string("number")?.trim()?.takeIf { it.isNotEmpty() }
        if (ref != null) return callByRef(ref, number, scope, ctx)
        if (name == null) return ToolResult.invalidArgs("Provide exactly one of \"ref\" or \"name\".")
        if (name.isEmpty()) return ToolResult.invalidArgs("Parameter \"name\" must not be blank.")
        if (kind == KIND_PLACE && number != null) return ToolResult.invalidArgs(NUMBER_ON_PLACE_HINT)
        return callByName(name, kind, number, scope, ctx)
    }

    private suspend fun callByRef(
        rawRef: String,
        number: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        val ref = EntityRef.parseOrNull(rawRef)
            ?: return ToolResult.fail(CallStatus.UNKNOWN_REF, hint = UNKNOWN_REF_HINT)
        return when (val entity = scope.entities.get(ref)) {
            is Entity.Contact -> callContact(entity, number, scope, ctx)
            is Entity.Place -> if (number != null) {
                ToolResult.invalidArgs(NUMBER_ON_PLACE_HINT)
            } else {
                callPlace(entity, scope, ctx)
            }
            is Entity.Address, is Entity.Weather, is Entity.Event, is Entity.Reminder, is Entity.Thread, null ->
                ToolResult.fail(CallStatus.UNKNOWN_REF, hint = UNKNOWN_REF_HINT)
        }
    }

    private suspend fun callByName(
        name: String,
        kind: String?,
        number: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        if (kind != KIND_PLACE) {
            val contactResult = searchContacts(name, kind, number, scope, ctx)
            if (contactResult != null) return contactResult
            if (kind == KIND_CONTACT) return notFound(name)
            if (names.namesHeardAs(name).isNotEmpty()) return notFound(name, MISHEARD_OR_PLACE_HINT)
        }
        val result = searchPlaces(name, scope, ctx)
        // A miss already carries the name hint; every other place answer may hide a misheard person.
        val missed = result.status == ToolJson.wireName(CallStatus.NOT_FOUND)
        return if (kind == KIND_PLACE || missed || result.endsTurn) result else result.withExtraHint(names.contactMissHint())
    }

    /**
     * Searches contacts for [name]. Returns null when the caller may fall through to places: no
     * contact matched, or an open lookup (`kind == null`) failed for a reason other than a denied
     * permission. A denied permission is always `permission_denied`, and a contact-only lookup
     * (`kind == contact`) reports every failure with its outcome-specific hint. A phonebook that
     * was still loading at the search deadline is always `contacts_loading` with the loading
     * hint, never a place fallthrough. An open lookup with unavailable phone contacts runs the
     * place search here, so that a miss there still reports the contacts.
     */
    private suspend fun searchContacts(
        name: String,
        kind: String?,
        number: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult? {
        val budgetMs = minOf(ctx.remainingBudgetMs(), policy.timeoutMs)
        val deadlineMs = System.currentTimeMillis() +
            (budgetMs - AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS).coerceAtLeast(1L)
        return when (val outcome = contacts.search(name, MAX_MATCHES, deadlineMs)) {
            is ContactSearchOutcome.Failure -> {
                val failure = contactFailureOrFallThrough(outcome.reason, kind, CONTACT_STAGE_SEARCH)
                if (failure == null && outcome.reason == PortFailure.UNAVAILABLE) {
                    searchPlaces(name, scope, ctx, onNoPlace = contactFailure(outcome.reason))
                } else {
                    failure
                }
            }
            is ContactSearchOutcome.Matches -> contactsMatched(outcome, kind, number, scope, ctx)
            ContactSearchOutcome.Loading ->
                ToolResult.fail(CallStatus.CONTACTS_LOADING, hint = CONTACTS_LOADING_HINT)
        }
    }

    /**
     * Returns the contacts failure result, or null when an open lookup may fall through to
     * places. A denied permission stays `permission_denied`; any other failure falls through only
     * when [kind] is not `contact`, since a contact-only lookup has no place fallback. The
     * fallthrough records the failure [reason] and lookup [stage] in the agent trace instead of
     * discarding the cause.
     */
    private fun contactFailureOrFallThrough(reason: PortFailure, kind: String?, stage: String): ToolResult? = when {
        reason == PortFailure.PERMISSION_DENIED -> contactFailure(reason)
        kind == KIND_CONTACT -> contactFailure(reason)
        else -> {
            Trace.event(
                TraceArea.AGENT,
                "call-contacts-fallthrough",
                "stage" to stage,
                "reason" to reason.name,
            )
            null
        }
    }

    private suspend fun contactsMatched(
        outcome: ContactSearchOutcome.Matches,
        kind: String?,
        number: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult? {
        val matches = outcome.matches.take(MAX_MATCHES)
        if (matches.isEmpty()) return null
        if (matches.size > 1) return multipleContacts(matches, outcome, scope, ctx.cardsEnabled)
        val match = matches.single()
        return when (val details = contacts.details(match.providerId)) {
            is ContactDetailsOutcome.Failure ->
                contactFailureOrFallThrough(details.reason, kind, CONTACT_STAGE_DETAILS)
            is ContactDetailsOutcome.Found -> {
                val entity = registerContact(details.contact, details.backend, scope)
                callContact(entity, number, scope, ctx)
            }
        }
    }

    private fun multipleContacts(
        matches: List<ContactMatch>,
        outcome: ContactSearchOutcome.Matches,
        scope: CapabilityScope,
        cardsEnabled: Boolean,
    ): ToolResult {
        val entities = matches.map { match -> contactSummary(match, outcome.backend, scope) }
        return ToolResult.ok(
            CallStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.contactSummary(it).toPayload() },
            "total_found" to maxOf(outcome.totalFound, entities.size),
            hint = contactMultipleHint(cardsEnabled),
        )
    }

    /** Reuses the contact stored for [match]'s provider id, or registers a new summary for it. */
    private fun contactSummary(match: ContactMatch, backend: String, scope: CapabilityScope): Entity.Contact {
        scope.entities.contactByLookupKey(match.providerId)?.let { return it }
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        val entity = Entity.Contact(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(name, backend, scope.turnId),
            name = match.name,
            lookupKey = match.providerId,
            addresses = listOfNotNull(match.address),
        )
        scope.entities.put(entity)
        return entity
    }

    /** Calls the place matching [name]; [onNoPlace] replaces the miss or failure answer when given. */
    private suspend fun searchPlaces(
        name: String,
        scope: CapabilityScope,
        ctx: ToolContext,
        onNoPlace: ToolResult? = null,
    ): ToolResult {
        val request = PlaceSearchRequest(query = name, near = PlaceNear.HERE, limit = MAX_MATCHES)
        return when (val outcome = places.search(request)) {
            is PlaceSearchOutcome.Failure -> onNoPlace ?: placeFailure(outcome.reason)
            is PlaceSearchOutcome.Matches -> if (outcome.places.isEmpty()) {
                onNoPlace ?: notFound(name)
            } else {
                placesMatched(outcome, scope, ctx)
            }
        }
    }

    private suspend fun placesMatched(
        outcome: PlaceSearchOutcome.Matches,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        val records = outcome.places.take(MAX_MATCHES)
        if (records.size > 1) {
            val entities = records.map { record -> registerPlace(record, EntityLevel.SUMMARY, outcome.backend, scope) }
            return ToolResult.ok(
                CallStatus.MULTIPLE,
                "matches" to entities.map { ModelViews.placeSummary(it).toPayload() },
                "total_found" to maxOf(outcome.totalFound, entities.size),
                hint = multipleHint(ctx.cardsEnabled),
            )
        }
        // Registered as a summary so a missing phone still triggers the detail upgrade seam.
        val entity = registerPlace(records.single(), EntityLevel.SUMMARY, outcome.backend, scope)
        return callPlace(entity, scope, ctx)
    }

    /**
     * Registers [record] as a place entity, reusing the entity already stored for its provider id
     * when one exists (a stored detail is never downgraded), so repeated by-name lookups keep one
     * ref.
     */
    private fun registerPlace(
        record: PlaceRecord,
        level: EntityLevel,
        backend: String,
        scope: CapabilityScope,
    ): Entity.Place {
        val existing = record.providerId?.let { scope.entities.placeByProviderId(it) }
        if (existing != null) return existing
        val ref = scope.entities.allocate(EntityKind.PLACE)
        val entity = record.toEntity(ref, level, name, backend, scope.turnId)
        scope.entities.put(entity)
        return entity
    }

    /**
     * Registers [record] as a detail contact, reusing the entity already stored for its provider
     * id (its lookup key) and upgrading it in place so its ref stays stable.
     */
    private fun registerContact(record: ContactDetailsRecord, backend: String, scope: CapabilityScope): Entity.Contact {
        val existing = scope.entities.contactByLookupKey(record.providerId)
        if (existing != null) {
            val detail = contactDetail(existing.ref, record, backend, scope)
            return scope.entities.upgrade(detail) as Entity.Contact
        }
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        val entity = contactDetail(ref, record, backend, scope)
        scope.entities.put(entity)
        return entity
    }

    private fun contactDetail(
        ref: EntityRef,
        record: ContactDetailsRecord,
        backend: String,
        scope: CapabilityScope,
    ): Entity.Contact = Entity.Contact(
        ref = ref,
        level = EntityLevel.DETAIL,
        provenance = Provenance(name, backend, scope.turnId),
        name = record.name,
        lookupKey = record.providerId,
        numbers = record.numbers,
        addresses = record.addresses,
        photoUri = record.photoUri,
    )

    private suspend fun callContact(
        entity: Entity.Contact,
        numberArg: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        val contact = withNumbers(entity, scope)
        val numbers = contact.numbers
        if (numbers.isEmpty()) return ToolResult.fail(CallStatus.NO_NUMBER, hint = NO_NUMBER_HINT)
        val chosen = chooseNumber(numbers, numberArg)
        if (numberArg != null && chosen == null) {
            return ToolResult.fail(CallStatus.NO_NUMBER, hint = UNKNOWN_NUMBER_HINT)
        }
        val gateCtx = gateContext(ctx, scope, chooseNumber = chosen == null)
        return when (val decision = scope.gate.check(SensitiveActionKind.CALL, ActionTarget.Entity(contact.ref), gateCtx)) {
            is GateDecision.Denied -> denied(decision.reason)
            is GateDecision.ConfirmationRequired -> {
                val status = if (decision.status == ConfirmationStatus.CHOOSE_NUMBER) {
                    CallStatus.CHOOSE_NUMBER
                } else {
                    CallStatus.NEEDS_CONFIRMATION
                }
                confirmation(status, contact.ref, contact.name, numbers, ctx.cardsEnabled)
            }
            GateDecision.Allowed -> {
                // The gate took the presentation shortcut, so no number-picker card was staged.
                val index = chosen ?: return chooseNumberVoiceOnly(contact.ref, contact.name, numbers)
                val selected = numbers[index]
                placeCall(contact.name, selected.number, selected.label?.takeIf { it.isNotBlank() }, scope)
            }
        }
    }

    private suspend fun callPlace(entity: Entity.Place, scope: CapabilityScope, ctx: ToolContext): ToolResult {
        val place = withPhone(entity, scope)
        val phone = place.phone?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.fail(CallStatus.NO_NUMBER, hint = NO_NUMBER_HINT)
        val gateCtx = gateContext(ctx, scope, chooseNumber = false)
        return when (val decision = scope.gate.check(SensitiveActionKind.CALL, ActionTarget.Entity(place.ref), gateCtx)) {
            is GateDecision.Denied -> denied(decision.reason)
            is GateDecision.ConfirmationRequired ->
                confirmation(CallStatus.NEEDS_CONFIRMATION, place.ref, place.name, emptyList(), ctx.cardsEnabled)
            GateDecision.Allowed -> placeCall(place.name, phone, label = null, scope)
        }
    }

    /** Upgrades a contact summary to its numbers within the detail budget; on failure keeps the summary. */
    private suspend fun withNumbers(contact: Entity.Contact, scope: CapabilityScope): Entity.Contact {
        val lookupKey = contact.lookupKey
        if (contact.level == EntityLevel.DETAIL || lookupKey == null) return contact
        val outcome = withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) { contacts.details(lookupKey) }
        if (outcome !is ContactDetailsOutcome.Found) return contact
        val detail = contactDetail(contact.ref, outcome.contact, outcome.backend, scope)
        return scope.entities.upgrade(detail) as? Entity.Contact ?: contact
    }

    /** Upgrades a place summary to its phone within the detail budget; on timeout or failure keeps the summary. */
    private suspend fun withPhone(place: Entity.Place, scope: CapabilityScope): Entity.Place {
        val providerId = place.providerId
        if (place.level == EntityLevel.DETAIL || place.phone != null || providerId == null) return place
        val outcome = withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) {
            places.details(PlaceDetailsRequest(providerId, place.name, place.address, place.lat, place.lon))
        }
        if (outcome !is PlaceDetailsOutcome.Found) return place
        val detail = outcome.place.toEntity(place.ref, EntityLevel.DETAIL, name, outcome.backend, scope.turnId)
        return scope.entities.upgrade(detail) as? Entity.Place ?: place
    }

    /** Returns the 0-based index of the number [numberArg] selects, or null when it selects none. */
    private fun chooseNumber(numbers: List<Entity.ContactNumber>, numberArg: String?): Int? {
        if (numberArg == null) return if (numbers.size == 1) 0 else null
        numberArg.toIntOrNull()?.let { index -> return (index - 1).takeIf { it in numbers.indices } }
        return numbers.indexOfFirst { it.label?.trim().equals(numberArg, ignoreCase = true) }.takeIf { it >= 0 }
    }

    private fun gateContext(ctx: ToolContext, scope: CapabilityScope, chooseNumber: Boolean): GateContext =
        GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = scope.confirmAllCalls,
            tappedCard = scope.tappedCard,
            chooseNumber = chooseNumber,
        )

    private fun confirmation(
        status: CallStatus,
        ref: EntityRef,
        name: String,
        numbers: List<Entity.ContactNumber>,
        cardsEnabled: Boolean,
    ): ToolResult = if (status == CallStatus.CHOOSE_NUMBER) {
        chooseNumberResult(
            ref,
            name,
            numbers,
            hint = if (cardsEnabled) CHOOSE_NUMBER_HINT else CHOOSE_NUMBER_VOICE_HINT,
        )
    } else {
        ToolResult.ok(
            CallStatus.NEEDS_CONFIRMATION,
            "ref" to ref.value,
            "name" to name,
            hint = confirmationHint(name, cardsEnabled),
        )
    }

    /** `needs_confirmation` hint: with cards on it names the card tap; with cards off only the voice answer. */
    private fun confirmationHint(name: String, cardsEnabled: Boolean): String = if (cardsEnabled) {
        "Ask \"Call $name?\" and wait; a yes or a tap confirms."
    } else {
        "Ask \"Call $name?\" and wait; a yes confirms."
    }

    /** `multiple` hint: with cards on it offers `show_list`; with cards off it asks aloud only. */
    private fun multipleHint(cardsEnabled: Boolean): String = if (cardsEnabled) MULTIPLE_HINT else MULTIPLE_HINT_VOICE

    /** `multiple` hint for contacts: lets the model pick the clearly meant person before it asks. */
    private fun contactMultipleHint(cardsEnabled: Boolean): String =
        "$CLEAR_CONTACT_RULE ${multipleHint(cardsEnabled)}"

    /** `choose_number` when a choose-number confirmation card was staged and cards are on: a tap confirms. */
    private fun chooseNumberResult(
        ref: EntityRef,
        name: String,
        numbers: List<Entity.ContactNumber>,
        hint: String,
    ): ToolResult = ToolResult.ok(
        CallStatus.CHOOSE_NUMBER,
        "ref" to ref.value,
        "name" to name,
        "numbers" to ModelViews.contactNumbers(numbers).toPayload(),
        hint = hint,
    )

    /** `choose_number` on the gate's presentation shortcut: no card was staged, so only the voice answer confirms. */
    private fun chooseNumberVoiceOnly(
        ref: EntityRef,
        name: String,
        numbers: List<Entity.ContactNumber>,
    ): ToolResult = chooseNumberResult(ref, name, numbers, hint = CHOOSE_NUMBER_VOICE_HINT)

    /**
     * Checks dialability, claims the turn's single call slot and hands the harness a [DialRequest].
     * The harness announces and then dials (Section 4.9); the tool itself never dials. The stored
     * [rawNumber] is passed unchanged to [DialerPort]; the dialer applies the dial rule (D6.2).
     * A claimed dial closes the card on screen.
     */
    private suspend fun placeCall(name: String, rawNumber: String, label: String?, scope: CapabilityScope): ToolResult {
        if (dialString(rawNumber) == null) {
            return ToolResult.fail(CallStatus.NO_NUMBER, hint = NO_NUMBER_HINT)
        }
        val mode = when (dialer.preflight(rawNumber)) {
            DialPreflight.DirectCall -> DialMode.CALL
            DialPreflight.DialScreenOnly -> DialMode.DIAL_SCREEN
            DialPreflight.PermissionDenied -> return ToolResult.fail(CallStatus.PERMISSION_DENIED, hint = DIAL_PERMISSION_HINT)
            DialPreflight.Failed -> return ToolResult.fail(CallStatus.CALL_FAILED, hint = CALL_FAILED_HINT)
        }
        val request = DialRequest(number = rawNumber, name = name, label = label, mode = mode)
        if (!scope.claimDial(request)) {
            return ToolResult.fail(CallStatus.ALREADY_CALLED, hint = ALREADY_CALLED_HINT)
        }
        scope.screenCards.closeForAction()
        val status = if (mode == DialMode.DIAL_SCREEN) CallStatus.DIAL_OPENED else CallStatus.CALLING
        return ToolResult.ok(status, "name" to name, "number" to label, endsTurn = true)
    }

    private fun denied(reason: GateDenyReason): ToolResult = when (reason) {
        GateDenyReason.NOT_IN_AUTOMATION -> ToolResult.fail(CallStatus.NOT_IN_AUTOMATION, hint = AUTOMATION_HINT)
        GateDenyReason.INVALID_TARGET -> ToolResult.fail(CallStatus.FAILED)
        GateDenyReason.CONFIRMATION_VISIBLE -> ToolResult.fail(
            CallStatus.FAILED,
            hint = "Another confirmation is already open. Ask the driver to answer it first; nothing was dialed.",
        )
    }

    private fun notFound(): ToolResult = ToolResult.ok(CallStatus.NOT_FOUND, hint = NOT_FOUND_HINT)

    private fun notFound(asked: String, askHint: String = NOT_FOUND_HINT): ToolResult =
        ToolResult.ok(CallStatus.NOT_FOUND, hint = names.notFoundHint(asked, askHint))

    private fun contactFailure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> notFound()
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(CallStatus.PERMISSION_DENIED, hint = CONTACTS_PERMISSION_HINT)
        PortFailure.TIMEOUT -> ToolResult.fail(CallStatus.TIMEOUT, hint = CONTACTS_UNREADABLE_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(CallStatus.UNAVAILABLE, hint = CONTACTS_UNAVAILABLE_HINT)
        else -> ToolResult.fail(CallStatus.FAILED, hint = CONTACTS_UNREADABLE_HINT)
    }

    private fun placeFailure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> notFound()
        PortFailure.NO_LOCATION -> ToolResult.fail(CallStatus.NO_LOCATION, hint = PLACE_NO_LOCATION_HINT)
        PortFailure.KEY_MISSING -> ToolResult.fail(CallStatus.KEY_MISSING, hint = PLACE_KEY_MISSING_HINT)
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(CallStatus.PERMISSION_DENIED, hint = PLACE_PERMISSION_HINT)
        PortFailure.TIMEOUT -> ToolResult.fail(CallStatus.TIMEOUT, hint = PLACE_UNAVAILABLE_HINT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(CallStatus.UNAVAILABLE, hint = PLACE_UNAVAILABLE_HINT)
        else -> ToolResult.fail(CallStatus.FAILED, hint = PLACE_UNAVAILABLE_HINT)
    }

    private companion object {
        const val MAX_MATCHES = 5
        const val KIND_CONTACT = "contact"
        const val KIND_PLACE = "place"
        const val CONTACT_STAGE_SEARCH = "search"
        const val CONTACT_STAGE_DETAILS = "details"
        const val NOT_FOUND_HINT = "No contact or place matched. Ask the driver which one they mean."
        const val MISHEARD_OR_PLACE_HINT =
            "if the driver means a place with this name, call again with kind \"place\"; else ask who they mean."
        const val MULTIPLE_HINT =
            "Ask which one and name the differences in one question, or show_list with these refs; " +
                "then call again with the chosen ref."
        const val MULTIPLE_HINT_VOICE =
            "Ask which one aloud and name the differences in one question, then call again with the chosen ref."
        const val CLEAR_CONTACT_RULE =
            "Judge who is meant from all you know: the driver's words, this conversation, what you " +
                "remember about their people. If clear, call again with that ref right away without asking. " +
                "A contact named exactly as asked is usually meant over one only mentioning that word, " +
                "unless context points elsewhere. If the driver then says it is someone else, use another " +
                "of these refs. If unclear:"
        const val ALREADY_CALLED_HINT = "A call was already started in this turn; this second call was not placed."
        const val NO_NUMBER_HINT = "No dialable phone number is available for this target. Tell the driver briefly."
        const val UNKNOWN_NUMBER_HINT = "No number matches that label or index. Use a label from the result or its 1-based index."
        const val UNKNOWN_REF_HINT = "The ref is not a contact or place from an earlier result. Search or call with a name."
        const val NUMBER_ON_PLACE_HINT = "Parameter \"number\" applies only to contacts; a place has one phone number."
        const val CHOOSE_NUMBER_HINT =
            "Ask which number aloud; the card already shows the number buttons. Do not call " +
                "show_list for phone numbers; after the answer, call again with the ref and the " +
                "number as a string."
        const val CHOOSE_NUMBER_VOICE_HINT =
            "Ask which number aloud; do not call show_list for phone numbers. After the answer, " +
                "call again with the ref and the number as a string."
        const val CONTACTS_PERMISSION_HINT = "Contacts permission is not granted. Tell the driver contacts cannot be searched."
        const val CONTACTS_UNREADABLE_HINT = "Contacts could not be read. Ask for the place's name or use a ref."
        const val DIAL_PERMISSION_HINT = "Phone permission is not granted. Tell the driver the call cannot be placed."
        const val CALL_FAILED_HINT = "The call did not start. Tell the driver briefly."
        const val PLACE_NO_LOCATION_HINT = "The car's location is unknown. Ask for the place's town or use a ref."
        const val PLACE_KEY_MISSING_HINT = "Place search needs a maps API key that is not configured. Ask for a ref or tell the driver briefly."
        const val PLACE_PERMISSION_HINT = "Place search is not permitted right now. Ask for a ref or the place's name."
        const val PLACE_UNAVAILABLE_HINT = "The place search failed. Ask for a ref or tell the driver briefly."
        const val AUTOMATION_HINT = "Calls are not available in automation turns."
    }
}
