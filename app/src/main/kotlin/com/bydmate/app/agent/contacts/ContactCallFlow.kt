package com.bydmate.app.agent.contacts

import android.util.Log
import com.bydmate.app.R
import com.bydmate.app.agent.AgentTurnGate
import com.bydmate.app.agent.call.CallToolContributor
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.ContactDialOutcome
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.CardEmissionGate
import com.bydmate.app.agent.cards.CardPayloads
import com.bydmate.app.agent.cards.CardPresenter
import com.bydmate.app.agent.cards.CardSurfaceHints
import com.bydmate.app.agent.cards.ContactCardData
import com.bydmate.app.agent.cards.ContactCardPhone
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.util.AppStrings
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject

/**
 * Executes `call_contact{contact, phone_index?, number?}`: resolves one phone-book contact,
 * shows its rich Contact card, and enforces the two-step calling contract.
 *
 * Every stored number and the spoken 1-based phone index come from
 * [ContactsProvider.details] — never from the mobile-first, three-capped pick list that
 * [ContactsProvider.search] returns. Resolution order: (1) a pending confirmation matching the
 * contact (or verified number) created in a strictly earlier turn consumes once and dials; (2) an
 * explicit `number` is verified against the resolved contact's complete stored phone list (a
 * model-invented number is refused as `not_a_contact`); (3) a name/query lookup resolves one
 * contact directly and presents the existing contact choice overlay when several match, narrowing
 * a picked label that carries a stored number when possible. An ambiguous name's `phone_index`
 * is range-checked against the offered candidates before the overlay and carried to the selected
 * contact's next-turn resolution.
 *
 * A `phone_index` outside the stored list, or one that conflicts with an explicit verified
 * `number` or with a number embedded in a picked label, is refused as `invalid_phone_index`.
 * The first step never dials: it shows the Contact card (name, optional photo, every stored phone
 * with a Call button on each dialable row, addresses, emails and note — only the fields that
 * exist) and returns `confirmation_requested` with a turn-stamped pending record. A later turn's
 * confirmation, spoken `phone_index`/verified number, or the card's per-number Call tap consumes
 * that record exactly once and dials through [ContactCallDispatcher]. A contact with several
 * dialable numbers and no chosen index asks which number instead of guessing; a contact without
 * any dialable number shows its card without Call buttons and answers `no_number`. Card data is
 * side-channel only and never enters the tool result or the conversation history; automation
 * turns never resolve, present or dial. Card results carry the additive `surface` disposition
 * (`shown`, `deferred`, `queued`, `failed` or `unavailable`) with an English hint; a deferred
 * card is held until the turn's speech starts and is not yet on screen. Existing status values
 * and result keys stay unchanged.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one contact-call flow: dependencies, resolve/card/pending branches
@Singleton
class ContactCallFlow @Inject constructor(
    private val provider: ContactsProvider,
    private val aliases: DriverMemoryAliasResolver,
    private val choices: ChoiceSessionManager,
    private val dispatcher: ContactCallDispatcher,
    private val gate: CardEmissionGate,
    private val turnGate: AgentTurnGate,
    private val strings: AppStrings,
) {

    /** Test seam for call/pending and card timestamps. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private var cardPresenter: CardPresenter? = null
    private val continuationLock = Any()

    /** `phone_index` requested with an ambiguous choice, carried to the selected contact's turn. */
    private var choiceContinuation: ChoiceContinuation? = null

    init {
        choices.addChoiceEndedListener(::onChoiceEnded)
    }

    /** Called by Hilt after construction; call manually in unit tests that show a Contact card. */
    @Inject
    internal fun injectCardPresenter(presenter: CardPresenter) {
        cardPresenter = presenter
    }

    /**
     * Runs one `call_contact` tool invocation and returns the complete JSON result. Automation
     * turns (`CardEmissionGate.allows() == false`) never resolve contacts, publish a card, create
     * a pending record or dial.
     */
    internal suspend fun execute(args: JSONObject): String {
        if (!gate.allows()) return failure("automation_unavailable", AUTOMATION_HINT)
        val contactQuery = args.optString("contact").trim()
        val numberArg = args.optString("number").trim()
        if (contactQuery.isEmpty() && numberArg.isEmpty()) {
            return failure("missing_contact", MISSING_CONTACT_HINT)
        }
        val phoneIndexArg: Int? = when (val parsed = parsePhoneIndex(args)) {
            is IndexArg.Value -> parsed.index
            IndexArg.None -> null
            IndexArg.Invalid -> return failure("invalid_phone_index", INVALID_INDEX_HINT)
        }
        val step = CallStep(phoneIndexArg, turnGate.currentTurnId(), nowMs())
        dispatcher.matchPending(contactQuery, numberArg, step.turnId, step.atMs)?.let { match ->
            if (!match.canDial) {
                return confirmationJson(
                    match.pending.name,
                    contactQuery,
                    match.pending.normalizedPhones.size,
                    HINT_SAME_TURN,
                )
            }
            return handlePending(match, contactQuery, numberArg, step)
        }
        dispatcher.clearPending()
        return if (numberArg.isNotEmpty()) {
            resolveByNumber(contactQuery, numberArg, step)
        } else {
            resolveByQuery(contactQuery, step)
        }
    }

    /** Reads the optional 1-based `phone_index`; anything but a positive whole number is invalid. */
    private fun parsePhoneIndex(args: JSONObject): IndexArg {
        if (!args.has("phone_index") || args.isNull("phone_index")) return IndexArg.None
        val value = when (val raw = args.opt("phone_index")) {
            is Number -> integralIndex(raw)
            is String -> raw.trim().toIntOrNull()
            else -> null
        } ?: return IndexArg.Invalid
        return if (value >= 1) IndexArg.Value(value) else IndexArg.Invalid
    }

    /** Returns [raw] as an `Int` only when it is a finite whole number (`2.7` is rejected), else null. */
    private fun integralIndex(raw: Number): Int? {
        val asDouble = raw.toDouble()
        if (!asDouble.isFinite()) return null
        val asInt = raw.toInt()
        return asInt.takeIf { asDouble == it.toDouble() }
    }

    /** A matching pending record dials only when created in a strictly earlier turn. */
    private suspend fun handlePending(
        match: ContactCallDispatcher.PendingMatch,
        query: String,
        numberArg: String,
        step: CallStep,
    ): String {
        val pending = match.pending
        return when (val chosen = choosePendingIndex(pending, numberArg, step.phoneIndexArg)) {
            IndexChoice.NotOwned -> notAContact()
            IndexChoice.OutOfRange -> failure("invalid_phone_index", INVALID_INDEX_HINT)
            IndexChoice.Conflict -> failure("invalid_phone_index", INDEX_CONFLICT_HINT)
            IndexChoice.AskWhich -> confirmationJson(
                pending.name,
                query,
                pending.normalizedPhones.size,
                HINT_ASK_WHICH,
            )
            is IndexChoice.Selected -> {
                val outcome = dispatcher.confirmPending(pending, chosen.index + 1, step.atMs)
                dialJson(outcome, pending.name)
            }
        }
    }

    /**
     * Picks the 0-based phone row a later-turn confirmation targets: `phone_index` is validated
     * against the pending contact's full stored list first, an explicit verified `number` must be
     * one of that contact's stored numbers, and contradicting `number`/`phone_index` values are
     * refused as a conflict. Without either, the first step's choice (or a single stored number)
     * is used; several numbers with no choice ask which one instead of guessing.
     */
    private fun choosePendingIndex(
        pending: ContactCallDispatcher.PendingContactCall,
        numberArg: String,
        phoneIndexArg: Int?,
    ): IndexChoice {
        if (phoneIndexArg != null && phoneIndexArg - 1 !in pending.normalizedPhones.indices) {
            return IndexChoice.OutOfRange
        }
        if (numberArg.isNotEmpty()) {
            val wanted = ContactNormalizer.normalizeNumber(numberArg)
            if (wanted.isEmpty()) return IndexChoice.NotOwned
            val index = pending.normalizedPhones.indexOf(wanted)
            if (index < 0) return IndexChoice.NotOwned
            if (phoneIndexArg != null && phoneIndexArg - 1 != index) return IndexChoice.Conflict
            return IndexChoice.Selected(index)
        }
        if (phoneIndexArg != null) return IndexChoice.Selected(phoneIndexArg - 1)
        val remembered = pending.selectedIndex
        if (remembered != null) {
            return if (remembered in pending.normalizedPhones.indices) {
                IndexChoice.Selected(remembered)
            } else {
                IndexChoice.OutOfRange
            }
        }
        return if (pending.normalizedPhones.size == 1) IndexChoice.Selected(0) else IndexChoice.AskWhich
    }

    /**
     * Number-first resolution: the contact that owns [numberArg] wins, whatever name the model
     * gave. Ownership is verified against each candidate's complete stored phone list from
     * [ContactsProvider.details]; a number no contact owns is refused with `not_a_contact`.
     */
    private suspend fun resolveByNumber(
        contactQuery: String,
        numberArg: String,
        step: CallStep,
    ): String {
        val wanted = ContactNormalizer.normalizeNumber(numberArg)
        if (wanted.isEmpty()) return notAContact()
        return when (val owner = findOwner(contactQuery, numberArg, wanted)) {
            is Owner.Failed -> owner.json
            Owner.NotOwned -> notAContact()
            is Owner.Found -> handleContact(
                contact = owner.contact,
                query = contactQuery.ifEmpty { numberArg },
                numberIndex = owner.index,
                step = step,
            )
        }
    }

    /** Name/query resolution: one contact shows its card, several present the contact choice overlay. */
    private suspend fun resolveByQuery(contactQuery: String, step: CallStep): String {
        return when (val found = lookup(contactQuery)) {
            is Lookup.Failed -> found.json
            is Lookup.Found -> {
                val contacts = found.contacts
                when {
                    contacts.isEmpty() -> failure("not_found", NOT_FOUND_HINT)
                    contacts.size == 1 -> withDetails(contacts.first(), contactQuery, step)
                    else -> resolveAmbiguous(contacts, contactQuery, step)
                }
            }
        }
    }

    /**
     * Several contacts matched the name. A picked label that carries a stored number narrows to
     * the owning contact (verified against complete details, never trusted as a dial target);
     * otherwise the existing contact choice overlay asks the driver to pick one after validating
     * any requested `phone_index` against the offered candidates and carrying it to the picked
     * contact.
     */
    private suspend fun resolveAmbiguous(
        contacts: List<Contact>,
        contactQuery: String,
        step: CallStep,
    ): String {
        val digits = phoneDigits(contactQuery)
        if (digits.length >= MIN_PHONE_DIGITS) {
            val wanted = ContactNormalizer.normalizeNumber(digits)
            when (val owner = findOwnerIn(contacts, wanted, HashSet())) {
                is Owner.Failed -> return owner.json
                is Owner.Found -> return handleContact(
                    contact = owner.contact,
                    query = contactQuery,
                    numberIndex = null,
                    step = step,
                )
                null, Owner.NotOwned -> Unit
            }
        }
        return presentChoices(contacts, step)
    }

    /** Loads complete details for [contact] and builds its Contact card + pending record. */
    private suspend fun withDetails(contact: Contact, query: String, step: CallStep): String {
        return when (val loaded = loadDetails(contact.id)) {
            is Details.Failed -> loaded.json
            is Details.Loaded -> {
                val rich = loaded.contact ?: return failure("not_found", NOT_FOUND_HINT)
                handleContact(
                    contact = rich,
                    query = query,
                    numberIndex = null,
                    step = step,
                )
            }
        }
    }

    /**
     * Emits the Contact card for [contact] and creates its turn-stamped pending record. Never
     * dials. A phone-less contact still shows what exists and answers `no_number` honestly; the
     * same holds when no stored row is dialable, and only dialable rows get Call buttons. The
     * spoken `phone_index` is range-checked against the complete stored list before anything is
     * promised; a `phone_index` contradicting an explicit verified `number` ([numberIndex]) or a
     * number embedded in a picked label is refused as a conflict. The choice continuation is
     * consumed for every resolved contact, including a phone-less one.
     */
    private suspend fun handleContact(
        contact: Contact,
        query: String,
        numberIndex: Int?,
        step: CallStep,
    ): String {
        val requested = requestedPhone(contact.id, step)
        if (contact.phones.isEmpty()) {
            val disposition = publishCard(contact, callRef = null)
            return failure("no_number", noNumberHint(disposition), disposition)
        }
        val requestedZero = requested.indexArg?.minus(1)
        if (requestedZero != null && requestedZero !in contact.phones.indices) {
            return failure("invalid_phone_index", INVALID_INDEX_HINT)
        }
        val dialableIndexes = contact.phones.indices.filter { contact.phones[it].normalized.isNotEmpty() }
        if (dialableIndexes.isEmpty()) {
            val disposition = publishCard(contact, callRef = null)
            return failure("no_number", noNumberHint(disposition), disposition)
        }
        return when (val selection = selectPhoneIndex(contact, query, numberIndex, requested, dialableIndexes)) {
            is PhoneSelection.Rejected -> failure(selection.status, selection.hint)
            is PhoneSelection.Selected -> requestConfirmation(contact, query, selection.index, step)
        }
    }

    /**
     * Resolves the 0-based row this first step targets. An explicit verified `number` or a number
     * embedded in a picked label is checked against the spoken `phone_index`: when both name a row
     * they must agree, otherwise the request is refused as a conflict. A choice continuation
     * ignores the picked label's embedded number. Without an explicit row, a single dialable number
     * is auto-selected; several leave [PhoneSelection.Selected.index] null so confirmation asks
     * which one, and a selected undialable row is refused as `no_number`.
     */
    private fun selectPhoneIndex(
        contact: Contact,
        query: String,
        numberIndex: Int?,
        requested: RequestedPhone,
        dialableIndexes: List<Int>,
    ): PhoneSelection {
        val embedded = if (requested.fromChoiceContinuation) null else embeddedIndex(contact, query)
        val explicitSelected = numberIndex ?: embedded
        val requestedZero = requested.indexArg?.minus(1)
        if (requestedZero != null && explicitSelected != null && explicitSelected != requestedZero) {
            return PhoneSelection.Rejected("invalid_phone_index", INDEX_CONFLICT_HINT)
        }
        val selected = when {
            explicitSelected != null -> explicitSelected
            requestedZero != null -> requestedZero
            dialableIndexes.size == 1 -> dialableIndexes.single()
            else -> null
        }
        if (selected != null && contact.phones[selected].normalized.isEmpty()) {
            return PhoneSelection.Rejected("no_number", NO_NUMBER_HINT)
        }
        return PhoneSelection.Selected(selected)
    }

    /**
     * The 1-based phone index for this invocation: the explicit `phone_index`, or the index
     * carried from an earlier ambiguous choice for [contactId] (consumed once). An expired,
     * foreign or overridden continuation is dropped. [RequestedPhone.fromChoiceContinuation]
     * tells the caller to ignore a number embedded in the picked label.
     */
    private fun requestedPhone(contactId: Long, step: CallStep): RequestedPhone = synchronized(continuationLock) {
        val current = choiceContinuation
        if (current == null) {
            RequestedPhone(step.phoneIndexArg, fromChoiceContinuation = false)
        } else {
            val expired = step.atMs - current.createdAtMs >= CHOICE_TTL_MS
            val sameRequest = step.phoneIndexArg == null || step.phoneIndexArg == current.phoneIndex
            if (expired || contactId !in current.candidateIds || !sameRequest) {
                choiceContinuation = null
                RequestedPhone(step.phoneIndexArg, fromChoiceContinuation = false)
            } else {
                choiceContinuation = null
                RequestedPhone(current.phoneIndex, fromChoiceContinuation = true)
            }
        }
    }

    /**
     * First step of a direct contact call: creates the turn-stamped pending confirmation before
     * publishing the Contact card with a Call action per dialable stored number, then reports
     * `confirmation_requested`. Never dials in this turn.
     */
    private suspend fun requestConfirmation(
        contact: Contact,
        query: String,
        selectedIndex: Int?,
        step: CallStep,
    ): String {
        val callRef = dispatcher.registerVerified(contact, step.atMs)
        if (callRef == null) {
            val disposition = publishCard(contact, callRef = null)
            return failure("no_number", noNumberHint(disposition), disposition)
        }
        val pending = dispatcher.createPending(
            ContactCallDispatcher.PendingRequest(
                contactId = contact.id,
                name = contact.name,
                normalizedPhones = contact.phones.map { it.normalized },
                keys = pendingKeys(contact, query),
                selectedIndex = selectedIndex,
                turnId = step.turnId,
                ref = callRef,
            ),
            atMs = step.atMs,
        )
        if (pending == null) {
            // The phone list was verified when the ref was registered; null means the freshly
            // registered ref was rejected as no longer live.
            return failure("expired", EXPIRED_HINT)
        }
        val disposition = publishCard(contact, callRef)

        val asksWhich = selectedIndex == null
        return confirmationJson(
            contact.name,
            query,
            contact.phones.size,
            hintFor(disposition, asksWhich),
            disposition,
        )
    }

    /**
     * Side-channel card payload: every populated field; each dialable stored number gets a Call
     * action behind the opaque ref (an undialable row keeps its stored text with no button).
     */
    private fun publishCard(contact: Contact, callRef: String?): CardDisposition {
        val phones = contact.phones.mapIndexed { index, phone ->
            val callAction = if (callRef != null && phone.normalized.isNotEmpty()) {
                CardAction.CallContact(callRef, index + 1)
            } else {
                null
            }
            ContactCardPhone(
                label = contactPhoneCardLabel(phone, strings),
                number = phone.number,
                callAction = callAction,
            )
        }
        val addresses = contact.addresses.filter { it.isNotBlank() }
            .ifEmpty { listOfNotNull(contact.address?.takeIf { it.isNotBlank() }) }
        val data = ContactCardData(
            name = contact.name,
            photoUri = contact.photoUri?.takeIf { it.isNotBlank() },
            phones = phones,
            addresses = addresses,
            emails = contact.emails.filter { it.isNotBlank() },
            note = contact.note?.trim()?.takeIf { it.isNotEmpty() },
        )
        return gate.publish(CallToolContributor.TOOL_CALL_CONTACT, cardPresenter, CardPayloads.contact(data))
    }

    /**
     * Presents the existing `contact` choice overlay for several matching contacts. A requested
     * `phone_index` is validated against complete details for the offered candidates first (so
     * an index no candidate can satisfy is refused before the overlay appears) and remembered for
     * the picked contact's next turn.
     */
    private suspend fun presentChoices(contacts: List<Contact>, step: CallStep): String {
        val shown = contacts.take(MAX_CHOICES)
        val requestedIndex = step.phoneIndexArg
        if (requestedIndex != null) {
            validateChoiceIndex(shown, requestedIndex)?.let { json ->
                clearChoiceContinuation()
                return json
            }
        }
        val options = shown.mapIndexed { index, contact ->
            ChoiceOption(
                id = "c${index + 1}",
                label = contactOptionLabel(contact),
                detail = contact.phones.firstOrNull()?.let(::phoneTypeLabel),
            )
        }
        val presented = choices.present(
            kind = ContactsToolContributor.CHOICE_KIND,
            title = strings.get(R.string.contact_call_choice_title),
            options = options,
            onSessionCreated = { session ->
                // Guard the tiny window between session creation and this callback: if the
                // choice was cancelled/expired already, never install a continuation for it.
                if (choices.current()?.id == session.id) {
                    rememberChoiceContinuation(shown, requestedIndex, step.atMs, session.id)
                } else {
                    clearChoiceContinuation()
                }
            },
        )
        val hint = choiceHint(
            shownOnScreen = presented.shownOnScreen,
            truncated = contacts.size > shown.size,
            phoneIndex = requestedIndex,
        )
        val surface = if (presented.shownOnScreen) {
            CardDisposition.SHOWN.wire
        } else {
            CardDisposition.UNAVAILABLE.wire
        }
        return JSONObject()
            .put("ok", true)
            .put("status", if (presented.shownOnScreen) "awaiting_selection" else "spoken_only")
            .put("surface", surface)
            .put("options", JSONArray(options.map { it.label }))
            .put("hint", hint)
            .toString()
    }

    /**
     * Refuses a `phone_index` no offered candidate can satisfy before the choice overlay appears:
     * loads complete details for the candidates and returns failure JSON when every candidate has
     * fewer stored numbers than [phoneIndex], or null when at least one candidate reaches it.
     */
    private suspend fun validateChoiceIndex(candidates: List<Contact>, phoneIndex: Int): String? {
        for (candidate in candidates) {
            when (val loaded = loadDetails(candidate.id)) {
                is Details.Failed -> return loaded.json
                is Details.Loaded -> {
                    if (loaded.contact?.phones.orEmpty().size >= phoneIndex) return null
                }
            }
        }
        return failure("invalid_phone_index", INVALID_INDEX_HINT)
    }

    /**
     * Remembers the requested 1-based [phoneIndex] for the offered candidates, keyed to
     * [choiceId] so [onChoiceEnded] clears it when that choice session ends without a selection;
     * a null [phoneIndex] clears any prior continuation.
     */
    private fun rememberChoiceContinuation(
        shown: List<Contact>,
        phoneIndex: Int?,
        atMs: Long,
        choiceId: String,
    ) {
        synchronized(continuationLock) {
            choiceContinuation = phoneIndex
                ?.takeIf { shown.isNotEmpty() }
                ?.let { ChoiceContinuation(shown.map { it.id }.toSet(), it, atMs, choiceId) }
        }
    }

    private fun onChoiceEnded(choiceId: String) {
        synchronized(continuationLock) {
            if (choiceContinuation?.choiceId == choiceId) choiceContinuation = null
        }
    }

    private fun clearChoiceContinuation() {
        synchronized(continuationLock) { choiceContinuation = null }
    }

    /** Choice hint; a requested `phone_index` is named so the repeat call keeps the same args. */
    private fun choiceHint(shownOnScreen: Boolean, truncated: Boolean, phoneIndex: Int?): String = when {
        !shownOnScreen -> phoneIndex
            ?.let { HINT_CHOICE_SPOKEN_INDEX.format(Locale.ROOT, it) }
            ?: HINT_CHOICE_SPOKEN
        truncated -> phoneIndex
            ?.let { HINT_CHOICE_MANY_INDEX.format(Locale.ROOT, it) }
            ?: HINT_CHOICE_MANY
        else -> phoneIndex
            ?.let { HINT_CHOICE_INDEX.format(Locale.ROOT, it) }
            ?: HINT_CHOICE
    }

    /** Finds the candidate contact whose complete stored phones own [wanted]. */
    private suspend fun findOwner(contactQuery: String, numberArg: String, wanted: String): Owner {
        val tried = HashSet<Long>()
        if (contactQuery.isNotEmpty()) {
            when (val found = lookup(contactQuery)) {
                is Lookup.Failed -> return Owner.Failed(found.json)
                is Lookup.Found -> findOwnerIn(found.contacts, wanted, tried)?.let { return it }
            }
        }
        when (val found = lookup(numberArg)) {
            is Lookup.Failed -> return Owner.Failed(found.json)
            is Lookup.Found -> findOwnerIn(found.contacts, wanted, tried)?.let { return it }
        }
        return Owner.NotOwned
    }

    /** Verifies ownership of [wanted] against complete details; null means no candidate owns it. */
    private suspend fun findOwnerIn(
        candidates: List<Contact>,
        wanted: String,
        tried: MutableSet<Long>,
    ): Owner? {
        for (candidate in candidates) {
            if (!tried.add(candidate.id)) continue
            when (val loaded = loadDetails(candidate.id)) {
                is Details.Failed -> return Owner.Failed(loaded.json)
                is Details.Loaded -> {
                    val contact = loaded.contact
                    val index = contact?.phones?.indexOfFirst { it.normalized == wanted } ?: -1
                    if (contact != null && index >= 0) return Owner.Found(contact, index)
                }
            }
        }
        return null
    }

    private suspend fun lookup(query: String): Lookup {
        val effective = aliases.resolve() ?: query
        val found = provider.search(effective)
        if (found.isSuccess) return Lookup.Found(found.getOrDefault(emptyList()))
        val denied = found.exceptionOrNull() is ContactsAccessDenied
        Log.w(TAG, "contact call lookup failed: denied=$denied")
        return Lookup.Failed(
            if (denied) {
                failure("permission_denied", PERMISSION_HINTS)
            } else {
                failure("search_failed", SEARCH_FAILED_HINT)
            },
        )
    }

    private suspend fun loadDetails(contactId: Long): Details {
        val loaded = provider.details(contactId)
        if (loaded.isSuccess) return Details.Loaded(loaded.getOrNull())
        val denied = loaded.exceptionOrNull() is ContactsAccessDenied
        Log.w(TAG, "contact call details failed: denied=$denied")
        return Details.Failed(
            if (denied) {
                failure("permission_denied", PERMISSION_HINTS)
            } else {
                failure("search_failed", SEARCH_FAILED_HINT)
            },
        )
    }

    /** A stored phone index matching a number embedded in a picked label, if any. */
    private fun embeddedIndex(contact: Contact, query: String): Int? {
        val digits = phoneDigits(query)
        if (digits.length < MIN_PHONE_DIGITS) return null
        val wanted = ContactNormalizer.normalizeNumber(digits)
        if (wanted.isEmpty()) return null
        return contact.phones.indexOfFirst { it.normalized == wanted }.takeIf { it >= 0 }
    }

    /**
     * Phone digits of a query: for a picked contact label (`"<name>, <phone>"`) only the phone
     * segment after the last comma counts, so digits in the contact's name never join the number.
     */
    private fun phoneDigits(query: String): String {
        val segment = if (query.contains(',')) query.substringAfterLast(',') else query
        return segment.filter { it.isDigit() }
    }

    private fun pendingKeys(contact: Contact, query: String): Set<String> = buildSet {
        add(normalizeKey(query))
        add(normalizeKey(contact.name))
        remove("")
    }

    private fun normalizeKey(value: String): String =
        value.trim().lowercase(Locale.ROOT).replace('ё', 'е').replace(WHITESPACE, " ")

    private fun hintFor(disposition: CardDisposition, asksWhich: Boolean): String = when (disposition) {
        CardDisposition.SHOWN -> if (asksWhich) HINT_ASK_CARD else HINT_CONFIRM_CARD
        CardDisposition.QUEUED -> CardSurfaceHints.QUEUED
        CardDisposition.DEFERRED -> CardSurfaceHints.DEFERRED
        CardDisposition.FAILED -> CardSurfaceHints.FAILED
        CardDisposition.UNAVAILABLE -> if (asksWhich) HINT_ASK_SPOKEN else HINT_CONFIRM_SPOKEN
    }

    private fun confirmationJson(
        name: String,
        query: String,
        phoneCount: Int,
        hint: String,
        disposition: CardDisposition? = null,
    ): String {
        val json = JSONObject()
            .put("ok", true)
            .put("status", "confirmation_requested")
            .put("name", name)
            .put("phone_count", phoneCount)
            .put("query", query)
            .put("hint", hint)
        disposition?.let { json.put("surface", it.wire) }
        return json.toString()
    }

    private fun dialJson(outcome: ContactDialOutcome, name: String): String = when (outcome) {
        ContactDialOutcome.Started -> JSONObject()
            .put("ok", true)
            .put("status", "calling")
            .put("name", name)
            .toString()
        ContactDialOutcome.NeedsUserTap -> JSONObject()
            .put("ok", true)
            .put("status", "dial_opened")
            .put("name", name)
            .put("message", TAP_GREEN_BUTTON)
            .toString()
        ContactDialOutcome.PermissionDenied -> failure("permission_denied", PERMISSION_CALL_HINT)
        ContactDialOutcome.Failed -> failure("call_failed", CALL_FAILED_HINT)
        ContactDialOutcome.NoPhone -> failure("no_number", NO_NUMBER_HINT)
        ContactDialOutcome.Expired -> failure("expired", EXPIRED_HINT)
        ContactDialOutcome.AlreadyConsumed -> failure("already_consumed", CONSUMED_HINT)
    }

    private fun notAContact(): String {
        Log.w(TAG, "contact call refused: number not owned")
        return failure("not_a_contact", NOT_A_CONTACT_HINT)
    }

    private fun failure(
        status: String,
        hint: String,
        disposition: CardDisposition? = null,
    ): String {
        val json = JSONObject()
            .put("ok", false)
            .put("status", status)
            .put("hint", hint)
            .put("message", hint)
        disposition?.let { json.put("surface", it.wire) }
        return json.toString()
    }

    private fun noNumberHint(disposition: CardDisposition): String = when (disposition) {
        CardDisposition.SHOWN -> NO_NUMBER_HINT
        CardDisposition.QUEUED -> "$NO_NUMBER_HINT ${CardSurfaceHints.QUEUED}"
        CardDisposition.DEFERRED -> "$NO_NUMBER_HINT ${CardSurfaceHints.DEFERRED}"
        CardDisposition.FAILED -> "$NO_NUMBER_HINT ${CardSurfaceHints.FAILED}"
        CardDisposition.UNAVAILABLE -> "$NO_NUMBER_HINT ${CardSurfaceHints.UNAVAILABLE}"
    }

    /** Per-invocation values shared by the resolution and card branches. */
    private data class CallStep(
        val phoneIndexArg: Int?,
        val turnId: Long,
        val atMs: Long,
    )

    /** The effective 1-based phone index and whether it was carried from a choice overlay turn. */
    private data class RequestedPhone(
        val indexArg: Int?,
        val fromChoiceContinuation: Boolean,
    )

    /**
     * A `phone_index` requested with an ambiguous choice, keyed to the offered candidate ids and
     * the choice session [choiceId] (cleared on that choice's cancel/expire/replacement, kept on
     * selection until consumed or expired by [CHOICE_TTL_MS]).
     */
    private data class ChoiceContinuation(
        val candidateIds: Set<Long>,
        val phoneIndex: Int,
        val createdAtMs: Long,
        val choiceId: String,
    )

    /** Outcome of resolving the first-step phone row: a nullable selected index or honest refusal. */
    private sealed interface PhoneSelection {
        data class Selected(val index: Int?) : PhoneSelection
        data class Rejected(val status: String, val hint: String) : PhoneSelection
    }

    private sealed interface IndexArg {
        data object None : IndexArg
        data object Invalid : IndexArg
        data class Value(val index: Int) : IndexArg
    }

    private sealed interface IndexChoice {
        data object NotOwned : IndexChoice
        data object OutOfRange : IndexChoice
        data object Conflict : IndexChoice
        data object AskWhich : IndexChoice
        data class Selected(val index: Int) : IndexChoice
    }

    private sealed interface Lookup {
        data class Found(val contacts: List<Contact>) : Lookup
        data class Failed(val json: String) : Lookup
    }

    private sealed interface Details {
        data class Loaded(val contact: Contact?) : Details
        data class Failed(val json: String) : Details
    }

    private sealed interface Owner {
        data class Found(val contact: Contact, val index: Int) : Owner
        data class Failed(val json: String) : Owner
        data object NotOwned : Owner
    }

    private companion object {
        const val TAG = "ContactCallFlow"

        /** Overlay design limit (matches the other choice producers); not text clipping. */
        const val MAX_CHOICES = 5
        const val MIN_PHONE_DIGITS = 4

        /** Same 60 s TTL as the choice session and pending call records. */
        const val CHOICE_TTL_MS = 60_000L

        const val TAP_GREEN_BUTTON = "Tap the green button"
        const val AUTOMATION_HINT = "Calling is unavailable in an automatic scenario."
        const val MISSING_CONTACT_HINT = "I did not hear a name — repeat who we are calling."
        const val NOT_FOUND_HINT = "There is no such contact in the phone book."
        const val NO_NUMBER_HINT = "The contact has no number."
        const val NOT_A_CONTACT_HINT = "The contact has no such number — will not call."
        const val INVALID_INDEX_HINT =
            "The contact has no number with that ordinal — ask which number to call."
        const val INDEX_CONFLICT_HINT =
            "The number and phone_index point to different contact numbers — clarify which one is needed."
        const val PERMISSION_HINTS = "No access to contacts — grant access and try again."
        const val SEARCH_FAILED_HINT = "Could not open contacts — try again."
        const val PERMISSION_CALL_HINT = "No call permission — grant it and try again."
        const val CALL_FAILED_HINT = "Could not call — try again."
        const val EXPIRED_HINT = "The call confirmation expired — ask the driver to call the contact again."
        const val CONSUMED_HINT = "The confirmation was already used or cancelled — do not repeat."
        const val HINT_SAME_TURN =
            "The confirmation was requested in this turn; wait for the driver's confirmation and do not call in the same turn."
        const val HINT_CONFIRM_CARD =
            "The contact card with a \"Call\" button is on screen. Ask for confirmation; after \"yes\" call call_contact again with the same contact — the call will start."
        const val HINT_CONFIRM_SPOKEN =
            "Screen unavailable: name the contact and ask for confirmation; after \"yes\" call call_contact again with the same contact — the call will start."
        const val HINT_ASK_CARD =
            "The contact card with all numbers is on screen. Ask which number to call; after the answer call call_contact with contact and phone_index (e.g. 2 — the second number) — the call will start."
        const val HINT_ASK_SPOKEN =
            "Screen unavailable: ask which number in order to call; after the answer call call_contact with contact and phone_index — the call will start."
        const val HINT_ASK_WHICH =
            "The contact has several numbers — ask which number in order to call, and call call_contact with phone_index."
        const val HINT_CHOICE =
            "Contact list on screen: ask which to choose, and repeat call_contact with the chosen contact."
        const val HINT_CHOICE_MANY =
            "Showing the first contacts — clarify if it is not the right one, and repeat call_contact with the chosen contact."
        const val HINT_CHOICE_SPOKEN =
            "Screen unavailable: list the contacts and ask which to choose, then repeat call_contact with the chosen contact."
        const val HINT_CHOICE_INDEX =
            "Contact list on screen: ask which to choose, and repeat call_contact with the chosen contact and phone_index=%d."
        const val HINT_CHOICE_MANY_INDEX =
            "Showing the first contacts — clarify if it is not the right one, and repeat call_contact with the chosen contact and phone_index=%d."
        const val HINT_CHOICE_SPOKEN_INDEX =
            "Screen unavailable: list the contacts and ask which to choose, then repeat call_contact with the chosen contact and phone_index=%d."
        val WHITESPACE = Regex("\\s+")
    }
}
