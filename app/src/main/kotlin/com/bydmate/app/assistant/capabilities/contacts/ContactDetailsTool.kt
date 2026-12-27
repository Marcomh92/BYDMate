package com.bydmate.app.assistant.capabilities.contacts

import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.capabilities.toPayload
import com.bydmate.app.assistant.core.AssistantBudgets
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
import com.bydmate.app.assistant.ports.NameHintsPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.notFoundHint
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject
import kotlinx.coroutines.withTimeoutOrNull

/** Wire statuses of `contact_details` (Section 4.7, Appendix A). */
enum class ContactDetailsStatus {
    FOUND,
    MULTIPLE,
    NOT_FOUND,
    PERMISSION_DENIED,
    TIMEOUT,
    UNAVAILABLE,
    FAILED,

    /** The phonebook was still loading over Bluetooth at the search deadline (D1.4). */
    CONTACTS_LOADING,
}

/**
 * `contact_details`: finds a person in the phone's contacts by query, or returns the full
 * details of a contact ref (Section 4.7, Appendix A).
 *
 * Results carry masked numbers only (`index`, `label`, `last4`) through [ModelViews]; raw
 * numbers, addresses and photo URIs stay on the device (INV-311). A single match is registered as
 * a detail contact entity, several matches as summary entities.
 *
 * A query search passes the contacts port an epoch-ms deadline of the remaining tool budget minus
 * [AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS], so a cold Bluetooth phonebook returns
 * [ContactDetailsStatus.CONTACTS_LOADING] with a hint to offer another try shortly instead of
 * running into the framework timeout (D1.2, D1.4).
 */
class ContactDetailsTool @Inject constructor(
    private val contacts: ContactsPort,
    private val names: NameHintsPort = NameHintsPort.None,
) : Tool {
    override val name: String = "contact_details"

    override val description: String =
        "Find a person in the phone's contacts, e.g. to see their numbers or drive to them. " +
            "query: a name (for \"my wife\" use the name from memory); ref: full details of an " +
            "earlier match. Returns found (numbers as label and last 4 digits, has_address), " +
            "multiple (up to 5 with refs), or contacts_loading (the phone's contacts are still " +
            "loading; offer to try again shortly). To phone someone, use call directly."

    override val schema: ToolSchema = ToolSchema {
        string("query", maxLength = 80)
        string("ref")
        exactlyOneOf("query", "ref")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        timeoutMs = AssistantBudgets.TOOL_TIMEOUT_MS,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val query = args.string("query")?.trim()
        val ref = args.string("ref")?.trim().orEmpty()
        return if (query != null) search(query, scope, ctx) else details(ref, scope)
    }

    private suspend fun search(query: String, scope: CapabilityScope, ctx: ToolContext): ToolResult {
        if (query.isEmpty()) return ToolResult.invalidArgs("Parameter \"query\" must not be blank.")
        val budgetMs = minOf(ctx.remainingBudgetMs(), policy.timeoutMs)
        val deadlineMs = System.currentTimeMillis() +
            (budgetMs - AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS).coerceAtLeast(1L)
        return when (val outcome = contacts.search(query, MAX_MATCHES, deadlineMs)) {
            is ContactSearchOutcome.Failure -> failure(outcome.reason)
            is ContactSearchOutcome.Matches -> matched(query, outcome, scope)
            ContactSearchOutcome.Loading ->
                ToolResult.fail(ContactDetailsStatus.CONTACTS_LOADING, hint = CONTACTS_LOADING_HINT)
        }
    }

    private suspend fun matched(
        query: String,
        outcome: ContactSearchOutcome.Matches,
        scope: CapabilityScope,
    ): ToolResult {
        val matches = outcome.matches.take(MAX_MATCHES)
        if (matches.isEmpty()) {
            return ToolResult.fail(ContactDetailsStatus.NOT_FOUND, hint = names.notFoundHint(query, NOT_FOUND_HINT))
        }
        if (matches.size > 1) return multiple(matches, outcome, scope)
        val match = matches.single()
        return when (val details = contacts.details(match.providerId)) {
            is ContactDetailsOutcome.Failure -> failure(details.reason)
            is ContactDetailsOutcome.Found -> {
                val entity = register(details.contact, details.backend, scope)
                foundResult(entity)
            }
        }
    }

    private fun multiple(
        matches: List<ContactMatch>,
        outcome: ContactSearchOutcome.Matches,
        scope: CapabilityScope,
    ): ToolResult {
        val entities = matches.map { match ->
            val ref = scope.entities.allocate(EntityKind.CONTACT)
            val entity = Entity.Contact(
                ref = ref,
                level = EntityLevel.SUMMARY,
                provenance = Provenance(name, outcome.backend, scope.turnId),
                name = match.name,
                lookupKey = match.providerId,
                addresses = listOfNotNull(match.address),
            )
            scope.entities.put(entity)
            entity
        }
        return ToolResult.ok(
            ContactDetailsStatus.MULTIPLE,
            "matches" to entities.map { ModelViews.contactSummary(it).toPayload() },
            "total_found" to maxOf(outcome.totalFound, entities.size),
        )
    }

    private suspend fun details(rawRef: String, scope: CapabilityScope): ToolResult {
        val ref = EntityRef.parseOrNull(rawRef)
        val entity = ref?.let { scope.entities.contact(it) }
            ?: return ToolResult.fail(ContactDetailsStatus.NOT_FOUND, hint = UNKNOWN_REF_HINT)
        if (entity.level == EntityLevel.DETAIL) return foundResult(entity)
        val lookupKey = entity.lookupKey
        if (lookupKey == null) return foundResult(upgradeKnown(entity, scope))
        val outcome = withTimeoutOrNull(AssistantBudgets.DETAIL_UPGRADE_TIMEOUT_MS) { contacts.details(lookupKey) }
            ?: return ToolResult.fail(ContactDetailsStatus.TIMEOUT)
        return when (outcome) {
            is ContactDetailsOutcome.Failure -> failure(outcome.reason)
            is ContactDetailsOutcome.Found -> {
                val detail = contactEntity(entity.ref, outcome.contact, outcome.backend, scope)
                foundResult(scope.entities.upgrade(detail) as Entity.Contact)
            }
        }
    }

    private fun upgradeKnown(entity: Entity.Contact, scope: CapabilityScope): Entity.Contact =
        scope.entities.upgrade(entity.withLevel(EntityLevel.DETAIL)) as Entity.Contact

    private fun register(record: ContactDetailsRecord, backend: String, scope: CapabilityScope): Entity.Contact {
        val ref = scope.entities.allocate(EntityKind.CONTACT)
        val entity = contactEntity(ref, record, backend, scope)
        scope.entities.put(entity)
        return entity
    }

    private fun contactEntity(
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

    private fun foundResult(entity: Entity.Contact): ToolResult =
        ToolResult.ok(ContactDetailsStatus.FOUND, "contact" to ModelViews.contactDetail(entity).toPayload())

    private fun failure(reason: PortFailure): ToolResult = when (reason) {
        PortFailure.NOT_FOUND -> ToolResult.fail(ContactDetailsStatus.NOT_FOUND, hint = NOT_FOUND_HINT)
        PortFailure.PERMISSION_DENIED -> ToolResult.fail(
            ContactDetailsStatus.PERMISSION_DENIED,
            hint = PERMISSION_HINT,
        )
        PortFailure.TIMEOUT -> ToolResult.fail(ContactDetailsStatus.TIMEOUT)
        PortFailure.UNAVAILABLE -> ToolResult.fail(ContactDetailsStatus.UNAVAILABLE, hint = CONTACTS_UNAVAILABLE_HINT)
        else -> ToolResult.fail(ContactDetailsStatus.FAILED)
    }

    private companion object {
        const val MAX_MATCHES = 5
        const val NOT_FOUND_HINT = "No contact matched. Ask the driver for the full name."
        const val UNKNOWN_REF_HINT = "The ref is not a contact from an earlier result. Search with query first."
        const val PERMISSION_HINT = "Contacts permission is not granted. Tell the driver contacts cannot be searched."
    }
}
