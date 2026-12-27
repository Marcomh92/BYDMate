package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toActionOrigin
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.LinkContactsSource
import com.bydmate.app.assistant.ports.LinkFailure
import com.bydmate.app.assistant.ports.LinkMessagesSource
import com.bydmate.app.assistant.ports.LinkStatus
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.ports.PhoneContactNumber
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.PhoneNumberKind
import com.bydmate.app.assistant.ports.PhoneRoute
import com.bydmate.app.assistant.ports.PhoneRouteKind
import com.bydmate.app.assistant.ports.failureOrNull
import com.bydmate.app.assistant.ports.notFoundHint
import com.bydmate.app.assistant.ports.valueOrNull
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.GateContext
import com.bydmate.app.assistant.safety.GateDecision
import com.bydmate.app.assistant.safety.GateDenyReason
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
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import org.json.JSONObject

/** Keys of `send_message`'s normalized proposal arguments, read by [MessageProposalHandler]. */
object MessageProposalKeys {
    const val KIND = "kind"
    const val KIND_REPLY = "reply"
    const val KIND_NEW = "new"
    const val ROUTE = "route"
    const val ROUTE_SMS = "sms"
    const val REF = "ref"
    const val THREAD_ID = "thread_id"
    const val NUMBER = "number"
    const val NAME = "name"
    const val AGE_MIN = "age_min"
}

/** Wire statuses of `send_message` (Appendix A, Section 4.6.7). */
enum class SendMessageStatus {
    /** A proposal (`x<n>`) was staged; ask the question from the hint, then `confirm` on yes. */
    NEEDS_CONFIRMATION,

    /** Several contacts match the name; `matches` carries candidate contact refs. */
    MULTIPLE,

    /** The contact has several mobile numbers for SMS; ask which one (never show raw numbers). */
    CHOOSE_NUMBER,

    /** No chat app route and SMS fallback is off, or the chat has no reply action. */
    NO_ROUTE,

    /** The contact, thread or ref was not found. */
    NOT_FOUND,

    /** The phone isn't connected. */
    PHONE_UNAVAILABLE,

    /** The phone withheld a permission the capability needs. */
    PERMISSION_MISSING,

    /** The phone link failed. */
    FAILED,
}

/**
 * `send_message`: send a message for the driver (Section 4.6.6–4.6.8, Appendix A).
 *
 * `reply_to` names a message thread ref; the reply goes through that thread's reply action. `to`
 * names a contact ref or a name, resolved against local contacts and the phone's
 * `contacts.lookup`; several matches answer `multiple` with contact refs. Routes are tried in
 * order: the app the driver named, a one-to-one thread from `messages.routes` (saved link or
 * active notification, newest first), then SMS to the contact's mobile number when
 * `messages_sms_fallback` is on. Several mobile numbers answer `choose_number` with masked
 * options; no route answers `no_route`.
 *
 * Every send is a [SensitiveActionKind.MESSAGE_WRITE] proposal through the gate: the tool
 * returns `needs_confirmation` with the proposal ref, recipient, route, summary and the question
 * hint (including the read-back instruction when `messages_read_back` is on). Raw numbers never
 * enter a model-facing string (ADR-018); the SMS number lives only in the proposal's normalized
 * arguments for [MessageProposalHandler].
 */
@Suppress("TooManyFunctions") // tool contract + per-action policies + contact/route resolution helpers
class SendMessageTool @Inject constructor(
    private val messages: MessagesPort,
    private val linkMessages: LinkMessagesSource,
    private val linkContacts: LinkContactsSource,
    private val settings: AssistantSettings,
    private val names: NameHintsPort = NameHintsPort.None,
) : Tool {

    override val name: String = "send_message"

    override val description: String =
        "Send a message for the driver. reply_to: a message ref (same app and chat). to: a contact ref " +
            "or name for a new message; it goes through a one-to-one chat with a recent message when " +
            "possible, otherwise as SMS (route in the result). text: the driver's words in their " +
            "language, first person, nothing added. Returns needs_confirmation with a proposal: ask " +
            "\"Send it to <name>?\" (mention SMS or the group); after the driver's yes call confirm. " +
            "multiple: ask which person."

    override val schema: ToolSchema = ToolSchema {
        string("reply_to")
        string("to", maxLength = 80)
        string("number", maxLength = 20)
        string("text", maxLength = 500)
        enumString("app", listOf("whatsapp", "sms", "signal", "telegram", "other"))
        required("text")
        exactlyOneOf("reply_to", "to")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.SENSITIVE,
        concurrency = ToolConcurrency.EXCLUSIVE,
        timeoutMs = 6_000L,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.messagesAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val messageText = args.string("text")?.trim().orEmpty()
        if (messageText.isEmpty()) {
            return ToolResult.invalidArgs("Parameter \"text\" must contain the driver's message.")
        }
        val replyTo = args.string("reply_to")?.trim()
        val to = args.string("to")?.trim()
        val chosenNumber = args.string("number")?.trim()?.takeIf { it.isNotEmpty() }
        val hasReply = !replyTo.isNullOrEmpty()
        val hasTo = !to.isNullOrEmpty()
        if (hasReply == hasTo) {
            return if (hasReply) {
                ToolResult.invalidArgs("Give either \"reply_to\" or \"to\", not both.")
            } else {
                ToolResult.invalidArgs("Give either \"reply_to\" (a message ref) or \"to\" (a contact ref or name).")
            }
        }
        val requestedApp = args.enumValue("app")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        return if (hasReply) {
            reply(replyTo.orEmpty(), messageText, scope, ctx)
        } else {
            sendNew(to.orEmpty(), messageText, requestedApp, chosenNumber, scope, ctx)
        }
    }

    private fun reply(replyTo: String, text: String, scope: CapabilityScope, ctx: ToolContext): ToolResult {
        val ref = threadRef(replyTo)
            ?: return ToolResult.invalidArgs("Parameter \"reply_to\" must name a message thread like \"t1\".")
        val target = messages.replyTarget(ref)
            ?: return ToolResult.fail(SendMessageStatus.NOT_FOUND, hint = THREAD_NOT_FOUND_HINT)
        if (!target.canReply) {
            return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = REPLY_UNAVAILABLE_HINT)
        }
        val appLabel = ContextSanitizer.name(target.appLabel.ifBlank { target.app }).ifBlank { "SMS" }
        val sender = ContextSanitizer.name(target.sender).ifBlank { "?" }
        val groupTitle = target.groupTitle?.let { ContextSanitizer.title(it) }.orEmpty()
        val isGroup = target.group && groupTitle.isNotEmpty()
        val route = "${slug(appLabel).ifEmpty { "message" }}_reply"
        val toName = if (isGroup) groupTitle else sender
        val summary = if (isGroup) {
            "Reply to the group $groupTitle via $appLabel"
        } else {
            "Reply to $sender via $appLabel"
        }
        val question = if (isGroup) "Send it to the group $groupTitle?" else "Send it to $sender?"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_REPLY,
            MessageProposalKeys.REF to ref.value,
            MessageProposalKeys.THREAD_ID to target.threadId,
            MessageProposalKeys.ROUTE to route,
            MessageProposalKeys.NAME to toName,
            ProposalArguments.TEXT to text,
            ProposalArguments.APP to appLabel,
        )
        if (isGroup) {
            arguments[ProposalArguments.GROUP] = groupTitle
        } else {
            arguments[ProposalArguments.RECIPIENT] = sender
        }
        val hint = askHint(question, settings.messagesReadBack(), noRoutePrefix = false)
        return confirmProposal(
            scope = scope,
            ctx = ctx,
            targetKey = "reply:${target.threadId}",
            summary = summary,
            arguments = arguments,
            toName = toName,
            route = route,
            hint = hint,
        )
    }

    @Suppress("LongParameterList") // one recipient lookup: target, body, app/number request and turn scope
    private suspend fun sendNew(
        to: String,
        text: String,
        requestedApp: String?,
        chosenNumber: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult = when (val resolution = resolveContact(to, scope)) {
        is ContactResolution.Failed -> ToolResult.fail(resolution.status, hint = resolution.hint)
        is ContactResolution.Multiple -> multiple(resolution.contacts, to, scope)
        is ContactResolution.One -> routeAndPropose(resolution.contact, text, requestedApp, chosenNumber, scope, ctx)
    }

    private suspend fun resolveContact(to: String, scope: CapabilityScope): ContactResolution {
        val parsed = EntityRef.parseOrNull(to)
        if (parsed != null) {
            if (parsed.kind != EntityKind.CONTACT) {
                return ContactResolution.Failed(SendMessageStatus.NOT_FOUND, CONTACT_NOT_FOUND_HINT)
            }
            val entity = scope.entities.contact(parsed)
                ?: return ContactResolution.Failed(SendMessageStatus.NOT_FOUND, CONTACT_NOT_FOUND_HINT)
            var candidate = MessageContacts.fromEntity(entity)
            val contactId = entity.lookupKey?.let { PhoneLinkContract.contactIdOf(it) }
            if (contactId != null) {
                linkContacts.rememberedContact(contactId)?.let { remembered ->
                    candidate = MessageContacts.merge(candidate, MessageContacts.fromPhone(remembered))
                }
            }
            return ContactResolution.One(candidate)
        }
        val local = scope.entities.all()
            .filterIsInstance<Entity.Contact>()
            .filter { MessageContacts.matchesName(to, it.name) }
            .map { MessageContacts.fromEntity(it) }
        val result = linkContacts.lookupByName(to, CONTACT_LOOKUP_LIMIT)
        val lookupFailure = result.failureOrNull()
        val phone = when {
            lookupFailure == null -> result.valueOrNull().orEmpty().map { MessageContacts.fromPhone(it) }
            local.isEmpty() -> return ContactResolution.Failed(
                lookupFailureStatus(lookupFailure),
                lookupFailureHint(lookupFailure),
            )
            else -> emptyList()
        }
        val combined = MessageContacts.combine(local, phone)
        return when {
            combined.isEmpty() -> ContactResolution.Failed(
                SendMessageStatus.NOT_FOUND,
                names.notFoundHint(to, CONTACT_NOT_FOUND_HINT),
            )
            combined.size > 1 -> ContactResolution.Multiple(combined)
            else -> ContactResolution.One(combined.first())
        }
    }

    private fun multiple(
        contacts: List<SendContact>,
        query: String,
        scope: CapabilityScope,
    ): ToolResult {
        val registered = contacts.map { contact -> ensureContactEntity(contact, scope) }
        val matches = registered.mapNotNull { contact ->
            val ref = contact.ref ?: return@mapNotNull null
            mapOf("ref" to ref.ref.value, "name" to ContextSanitizer.name(contact.name).ifBlank { "?" })
        }
        val asked = ContextSanitizer.name(query).ifBlank { "contact" }
        return ToolResult.ok(
            SendMessageStatus.MULTIPLE,
            "matches" to matches,
            hint = "Ask which $asked (give the contact refs); then call send_message with the chosen ref.",
        )
    }

    private fun ensureContactEntity(contact: SendContact, scope: CapabilityScope): SendContact {
        contact.ref?.let { existing ->
            if (scope.entities.contact(existing.ref) == null) scope.entities.put(existing)
            return contact
        }
        val lookupKey = contact.lookupKey
        val existing = lookupKey?.let { scope.entities.contactByLookupKey(it) }
        if (existing != null) return contact.copy(ref = existing)
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        val entity = Entity.Contact(
            ref = ref,
            level = EntityLevel.SUMMARY,
            provenance = Provenance(TOOL_NAME, LINK_BACKEND, scope.turnId),
            name = ContextSanitizer.name(contact.name).ifBlank { "?" },
            lookupKey = lookupKey,
            numbers = contact.numbers.map { it.entity },
        )
        scope.entities.put(entity)
        return contact.copy(ref = entity)
    }

    @Suppress("LongParameterList") // one recipient route: contact, body, app/number request and turn scope
    private suspend fun routeAndPropose(
        contact: SendContact,
        text: String,
        requestedApp: String?,
        chosenNumber: String?,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        if (requestedApp == APP_SMS) return proposeSms(contact, text, scope, ctx, explicit = true, chosenNumber = chosenNumber)
        val numbers = PhoneLinkContract.routeRequestNumbers(
            contact.numbers.map { number ->
                PhoneContactNumber(
                    number = number.raw,
                    kind = number.kind ?: PhoneNumberKind.OTHER,
                    primary = number.primary,
                    e164 = number.e164,
                )
            },
        ).take(MAX_ROUTE_NUMBERS)
        val name = contact.name.takeIf { it.isNotBlank() }
        val response = if (name == null && numbers.isEmpty()) {
            return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = noRouteHint(contact.name, requestedApp))
        } else {
            linkMessages.routes(name = name, numbers = numbers.takeIf { it.isNotEmpty() })
        }
        response.failureOrNull()?.let { failure -> return routeFailure(failure) }
        val routes = response.valueOrNull()
            ?: return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = noRouteHint(contact.name, requestedApp))
        val sorted = routes.sortedBy { it.ageMin }
        val matching = if (requestedApp == null || requestedApp == APP_OTHER) {
            sorted
        } else {
            sorted.filter { matchesApp(it, requestedApp) }
        }
        val chosen = matching.firstOrNull()
        if (chosen != null) return proposeRoute(contact, chosen, text, scope, ctx)
        if (settings.messagesSmsFallback()) {
            return proposeSms(contact, text, scope, ctx, explicit = false, chosenNumber = chosenNumber)
        }
        return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = noRouteHint(contact.name, requestedApp))
    }

    private fun proposeRoute(
        contact: SendContact,
        route: PhoneRoute,
        text: String,
        scope: CapabilityScope,
        ctx: ToolContext,
    ): ToolResult {
        val name = ContextSanitizer.name(contact.name).ifBlank { "?" }
        val appLabel = ContextSanitizer.name(route.appLabel.ifBlank { route.app }).ifBlank { "Chat" }
        val routeName = routeName(route, appLabel)
        val summary = "Message to $name via $appLabel"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to name,
            ProposalArguments.APP to appLabel,
            ProposalArguments.TEXT to text,
            MessageProposalKeys.ROUTE to routeName,
            MessageProposalKeys.THREAD_ID to route.threadId,
            MessageProposalKeys.AGE_MIN to route.ageMin,
            MessageProposalKeys.NAME to name,
        )
        val hint = askHint("Send it to $name on $appLabel?", settings.messagesReadBack(), noRoutePrefix = false)
        return confirmProposal(
            scope = scope,
            ctx = ctx,
            targetKey = "route:${route.threadId}",
            summary = summary,
            arguments = arguments,
            toName = name,
            route = routeName,
            hint = hint,
        )
    }

    @Suppress("LongParameterList") // one SMS proposal: contact, body, turn scope, explicitness and chosen number
    private fun proposeSms(
        contact: SendContact,
        text: String,
        scope: CapabilityScope,
        ctx: ToolContext,
        explicit: Boolean,
        chosenNumber: String? = null,
    ): ToolResult {
        val name = ContextSanitizer.name(contact.name).ifBlank { "?" }
        val numbers = MessageContacts.smsNumbers(contact)
        if (numbers.isEmpty()) {
            return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = noSmsNumberHint(name, explicit))
        }
        val selected = chooseNumber(numbers, chosenNumber)
        if (chosenNumber != null && selected == null) {
            return ToolResult.fail(
                SendMessageStatus.CHOOSE_NUMBER,
                hint = "That number isn't one of the options; use an option's index or label from the earlier result.",
            )
        }
        if (numbers.size > 1 && selected == null) {
            val withRef = ensureContactEntity(contact, scope)
            return ToolResult.ok(
                SendMessageStatus.CHOOSE_NUMBER,
                "name" to name,
                "ref" to withRef.ref?.ref?.value,
                "options" to ModelViews.contactNumbers(numbers.map { it.entity }).toPayload(),
                hint = "Ask which number for $name (the list shows labels and last digits); then call send_message again with the contact ref and number set to the option's index or label.",
            )
        }
        val number = numbers[selected ?: 0]
        val requestNumber = PhoneLinkContract.smsRequestNumber(number.raw, number.e164).orEmpty()
        if (requestNumber.isEmpty()) return ToolResult.fail(SendMessageStatus.NO_ROUTE, hint = noSmsNumberHint(name, explicit))
        val summary = "Message to $name as a text message"
        val arguments = linkedMapOf<String, Any?>(
            MessageProposalKeys.KIND to MessageProposalKeys.KIND_NEW,
            ProposalArguments.RECIPIENT to name,
            ProposalArguments.APP to ProposalArguments.APP_SMS,
            ProposalArguments.TEXT to text,
            MessageProposalKeys.ROUTE to MessageProposalKeys.ROUTE_SMS,
            MessageProposalKeys.NUMBER to requestNumber,
            MessageProposalKeys.NAME to name,
        )
        val hint = askHint(
            "Send it to $name as a text message?",
            settings.messagesReadBack(),
            noRoutePrefix = !explicit,
        )
        return confirmProposal(
            scope = scope,
            ctx = ctx,
            targetKey = safeSmsTargetKey(number),
            summary = summary,
            arguments = arguments,
            toName = name,
            route = MessageProposalKeys.ROUTE_SMS,
            hint = hint,
        )
    }

    /** 1-based option index, label, last four digits or exact stored number; mirrors `call`'s choice (MSG-05). */
    private fun chooseNumber(numbers: List<SendNumber>, numberArg: String?): Int? {
        if (numberArg == null) return if (numbers.size == 1) 0 else null
        // Only a short in-range number is an index; a four-digit selector ("4321", "0001") and
        // anything out of range falls through to the label, last-digits and raw-number matches.
        numberArg.takeIf { it.length < LAST4_CHARS }?.toIntOrNull()?.let { index ->
            (index - 1).takeIf { it in numbers.indices }?.let { return it }
        }
        numbers.indexOfFirst { it.label?.trim().equals(numberArg, ignoreCase = true) }.takeIf { it >= 0 }?.let { return it }
        numbers.indexOfFirst { ModelViews.last4(it.raw).equals(numberArg, ignoreCase = true) }.takeIf { it >= 0 }?.let { return it }
        return numbers.indexOfFirst { it.raw == numberArg || it.e164 == numberArg }.takeIf { it >= 0 }
    }

    /** Opaque SMS target key: SHA-256 of the stored number key rendered with letters only, never the raw digits (MSG-10). */
    private fun safeSmsTargetKey(number: SendNumber): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(number.key.toByteArray(Charsets.UTF_8))
        val letters = buildString(digest.size * 2) {
            digest.forEach { value ->
                val byte = value.toInt() and 0xFF
                append('a' + ((byte ushr 4) and 0x0F))
                append('a' + (byte and 0x0F))
            }
        }
        return "sms:${letters.take(24)}"
    }

    @Suppress("LongParameterList") // one parameter per fact of a staged proposal
    private fun confirmProposal(
        scope: CapabilityScope,
        ctx: ToolContext,
        targetKey: String,
        summary: String,
        arguments: Map<String, Any?>,
        toName: String,
        route: String,
        hint: String,
    ): ToolResult {
        val gateContext = GateContext(
            origin = ctx.origin.toActionOrigin(),
            turnId = scope.turnId,
            confirmAllCalls = scope.confirmAllCalls,
            tappedCard = scope.tappedCard,
        )
        val staged = when (val decision = scope.gate.check(
            SensitiveActionKind.MESSAGE_WRITE,
            ActionTarget.MessageWrite(targetKey),
            gateContext,
        )) {
            is GateDecision.ConfirmationRequired -> decision.proposal
            GateDecision.Allowed ->
                return ToolResult.fail(SendMessageStatus.FAILED, hint = PROPOSAL_NEEDS_CONFIRM_HINT)
            is GateDecision.Denied -> return denied(decision.reason)
        }
        val registered = scope.gate.registry.register(staged, summary, encodeArguments(arguments))
            ?: return ToolResult.fail(SendMessageStatus.FAILED, hint = PROPOSAL_FAILED_HINT)
        val proposalRef = registered.ref
            ?: return ToolResult.fail(SendMessageStatus.FAILED, hint = PROPOSAL_FAILED_HINT)
        return ToolResult.ok(
            SendMessageStatus.NEEDS_CONFIRMATION,
            "proposal" to proposalRef,
            "to" to toName,
            "route" to route,
            "summary" to summary,
            hint = hint,
        )
    }

    private fun denied(reason: GateDenyReason): ToolResult = when (reason) {
        GateDenyReason.NOT_IN_AUTOMATION -> ToolResult.notAllowed(NOT_AVAILABLE_HINT)
        GateDenyReason.CONFIRMATION_VISIBLE ->
            ToolResult.fail(SendMessageStatus.FAILED, hint = CONFIRMATION_VISIBLE_HINT)
        GateDenyReason.INVALID_TARGET ->
            ToolResult.fail(SendMessageStatus.FAILED, hint = PROPOSAL_FAILED_HINT)
    }

    private fun routeFailure(failure: LinkFailure): ToolResult = when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE ->
            ToolResult.fail(SendMessageStatus.PHONE_UNAVAILABLE, hint = PhoneLinkContract.problemHint(failure) ?: PHONE_UNAVAILABLE_HINT)
        LinkStatus.PERMISSION_MISSING ->
            ToolResult.fail(
                SendMessageStatus.PERMISSION_MISSING,
                hint = PhoneLinkContract.problemHint(failure) ?: permissionMissingHint(failure.missingPermissions),
            )
        else -> ToolResult.fail(SendMessageStatus.FAILED, hint = PhoneLinkContract.problemHint(failure) ?: ROUTE_FAILED_HINT)
    }

    private fun lookupFailureStatus(failure: LinkFailure): SendMessageStatus = when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE -> SendMessageStatus.PHONE_UNAVAILABLE
        LinkStatus.PERMISSION_MISSING -> SendMessageStatus.PERMISSION_MISSING
        else -> SendMessageStatus.FAILED
    }

    private fun lookupFailureHint(failure: LinkFailure): String = when (failure.status) {
        LinkStatus.PHONE_UNAVAILABLE -> PhoneLinkContract.problemHint(failure) ?: PHONE_UNAVAILABLE_HINT
        LinkStatus.PERMISSION_MISSING -> PhoneLinkContract.problemHint(failure) ?: permissionMissingHint(failure.missingPermissions)
        else -> PhoneLinkContract.problemHint(failure) ?: CONTACT_LOOKUP_FAILED_HINT
    }

    private fun matchesApp(route: PhoneRoute, requestedApp: String): Boolean {
        if (slug(route.appLabel) == requestedApp) return true
        return route.app.lowercase(Locale.ROOT).contains(requestedApp)
    }

    private fun routeName(route: PhoneRoute, appLabel: String): String {
        val base = slug(appLabel).ifEmpty { slug(route.app).ifEmpty { "chat" } }
        return when (route.kind) {
            PhoneRouteKind.SAVED -> "${base}_saved_link"
            PhoneRouteKind.ACTIVE -> "${base}_active"
            PhoneRouteKind.OTHER -> "${base}_route"
        }
    }

    private fun askHint(question: String, readBack: Boolean, noRoutePrefix: Boolean): String {
        val lead = if (readBack) "read the message back, then ask" else "ask"
        val sentence = "$lead: \"$question\" After a yes call confirm."
        return if (noRoutePrefix) "No chat app route; $sentence" else sentence.replaceFirstChar { it.uppercase(Locale.ENGLISH) }
    }

    private fun noRouteHint(name: String, requestedApp: String?): String {
        val who = ContextSanitizer.name(name).ifBlank { "that contact" }
        val app = if (requestedApp == APP_OTHER) "that app" else requestedApp
        return if (app != null) {
            "No route to $who on $app, and SMS fallback is off. Tell the driver it can't be sent through that app."
        } else {
            "No chat app route to $who, and SMS fallback is off. Tell the driver it can't be sent."
        }
    }

    private fun noSmsNumberHint(name: String, explicit: Boolean): String = when {
        explicit -> "$name has no mobile number for a text message. Tell the driver a number is needed."
        else -> "No chat app route to $name and no mobile number for a text message. Tell the driver it can't be sent."
    }

    private fun threadRef(raw: String): EntityRef? =
        EntityRef.parseOrNull(raw)?.takeIf { it.kind == EntityKind.THREAD }

    private fun encodeArguments(arguments: Map<String, Any?>): String = JSONObject().apply {
        arguments.forEach { (key, value) -> if (value != null) put(key, value) }
    }.toString()

    private fun slug(text: String): String =
        text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private sealed interface ContactResolution {
        data class One(val contact: SendContact) : ContactResolution
        data class Multiple(val contacts: List<SendContact>) : ContactResolution
        data class Failed(val status: SendMessageStatus, val hint: String) : ContactResolution
    }

    private companion object {
        const val TOOL_NAME = "send_message"
        const val LINK_BACKEND = "link_contacts"
        const val CONTACT_LOOKUP_LIMIT = 5
        const val MAX_ROUTE_NUMBERS = 5
        const val LAST4_CHARS = 4
        const val APP_SMS = "sms"
        const val APP_OTHER = "other"

        const val THREAD_NOT_FOUND_HINT =
            "That message thread isn't in the inbox. Call messages{list} to see the current refs."
        const val REPLY_UNAVAILABLE_HINT =
            "This chat can't be replied to from the car; offer to send a new message or a text message (SMS) instead."
        const val CONTACT_NOT_FOUND_HINT =
            "No contact matched. Ask the driver for the full name or a contact ref."
        const val CONTACT_LOOKUP_FAILED_HINT =
            "The phone couldn't look up contacts. Try again, or ask for a contact ref."
        const val PHONE_UNAVAILABLE_HINT =
            "The phone isn't connected. Try again when it reconnects."
        const val ROUTE_FAILED_HINT =
            "The phone couldn't look up a chat for that contact. Try again."
        const val PROPOSAL_NEEDS_CONFIRM_HINT =
            "The proposal couldn't be staged for confirmation. Ask the driver again."
        const val PROPOSAL_FAILED_HINT =
            "The proposal couldn't be created. Nothing was sent; ask the driver again."
        const val NOT_AVAILABLE_HINT = "Sending messages isn't available in this turn."
        const val CONFIRMATION_VISIBLE_HINT =
            "Another confirmation is already open. Ask the driver to answer that first; nothing was sent."
    }
}
