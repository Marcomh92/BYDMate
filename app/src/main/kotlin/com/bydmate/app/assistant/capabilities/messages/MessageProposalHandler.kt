package com.bydmate.app.assistant.capabilities.messages

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.ProposalArguments
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkOpKeys
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.LinkStatus
import javax.inject.Inject
import javax.inject.Provider
import org.json.JSONObject

/**
 * Executes a confirmed `MESSAGE_WRITE` proposal (Sections 4.6.6–4.6.8, AV-17).
 *
 * The `send_message` tool stored the resolved route in the proposal's normalized arguments:
 * a reply (or a new message through a `messages.routes` thread) uses `messages.reply` with the
 * thread id; an SMS fallback uses `sms.send` with the raw stored number. Both writes carry the
 * proposal's idempotency key (`opKey`), so a retry never duplicates a sent message. A replayed
 * success reports `already_done`.
 *
 * On success the handler speaks the confirmation itself ("Sent.", Section 4.6.6), marks a
 * replied thread replied and records `reply to tN sent` or `message to <name> sent (<route>)`.
 * A phone timeout maps to `outcome_unknown` with the hint to check the phone; a rejected saved
 * link maps to a failed hint offering SMS; a missing chat, disconnected phone or missing
 * permission maps to a hint naming what to tell the driver.
 */
class MessageProposalHandler @Inject constructor(
    private val messages: MessagesPort,
    private val linkMessages: LinkMessagesSource,
    private val linkSms: LinkSmsSource,
    private val settings: AssistantSettings,
    private val stage: Stage,
    private val engine: Provider<AssistantEngine>,
) : ProposalHandler {

    override val kind: SensitiveActionKind = SensitiveActionKind.MESSAGE_WRITE

    private val phrases = PhraseCatalog()

    override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
        val draft = decode(proposal.normalizedArguments)
            ?: return ProposalExecutionResult.failed(DETAILS_LOST_HINT)
        val opKey = proposal.opKey ?: LinkOpKeys.newOpKey()
        val result = when {
            draft.kind == MessageProposalKeys.KIND_REPLY -> sendReply(draft, opKey)
            draft.route == MessageProposalKeys.ROUTE_SMS -> sendSms(draft, opKey)
            else -> sendReply(draft, opKey)
        } ?: return ProposalExecutionResult.failed(DETAILS_LOST_HINT)
        return when (result) {
            is LinkResult.Ok -> {
                if (result.replayed) return ProposalExecutionResult.alreadyDone()
                announceSent(draft)
                ProposalExecutionResult.done()
            }
            is LinkResult.Err -> failureResult(result.failure)
        }
    }

    private suspend fun sendReply(draft: MessageDraft, opKey: String): LinkResult<*>? {
        val threadId = draft.threadId ?: return null
        return linkMessages.reply(opKey, threadId, draft.text)
    }

    private suspend fun sendSms(draft: MessageDraft, opKey: String): LinkResult<*>? {
        val number = draft.number ?: return null
        return linkSms.send(opKey, number, draft.text)
    }

    private fun announceSent(draft: MessageDraft) {
        stage.announceAppPhrase(phrases.messageSent(settings.voiceLanguage()))
        val assistant = engine.get()
        val ref = draft.ref
        if (draft.kind == MessageProposalKeys.KIND_REPLY && ref != null) {
            messages.markReplied(ref)
            assistant.recordEvent(ConversationEvents.replySent(ref))
        } else {
            val recipient = draft.name.ifBlank { "?" }
            assistant.recordEvent(ConversationEvents.messageSent(recipient, draft.route))
        }
    }

    private fun failureResult(failure: LinkFailure): ProposalExecutionResult {
        val reason = failure.detailReason
        val waitMs = failure.retryAfterMs
        return when {
            failure.status == LinkStatus.OUTCOME_UNKNOWN ->
                ProposalExecutionResult.outcomeUnknown(OUTCOME_UNKNOWN_HINT)
            failure.status == LinkStatus.ALREADY_DONE -> ProposalExecutionResult.alreadyDone()
            failure.offerSms || reason == REASON_LINK_REJECTED ->
                ProposalExecutionResult.failed(LINK_REJECTED_HINT)
            reason == REASON_NO_REPLY_ACTION -> ProposalExecutionResult.failed(NO_REPLY_ACTION_HINT)
            reason == REASON_RATE_LIMITED || waitMs != null ->
                ProposalExecutionResult.failed(rateLimitedHint(waitMs))
            failure.status == LinkStatus.NOT_FOUND -> ProposalExecutionResult.failed(NOT_FOUND_HINT)
            failure.status == LinkStatus.PHONE_UNAVAILABLE ->
                ProposalExecutionResult.failed(PHONE_UNAVAILABLE_HINT)
            failure.status == LinkStatus.PERMISSION_MISSING ->
                ProposalExecutionResult.failed(permissionMissingHint(failure.missingPermissions))
            else -> ProposalExecutionResult.failed(FAILED_HINT)
        }
    }

    private fun rateLimitedHint(waitMs: Long?): String {
        if (waitMs == null) return RATE_LIMITED_HINT
        val seconds = ((waitMs + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1L)
        return "The phone is limiting messages right now; try again in $seconds seconds."
    }

    private fun decode(raw: String?): MessageDraft? {
        val json = raw?.let { parse(it) } ?: return null
        val text = json.optString(ProposalArguments.TEXT)
        if (text.isBlank()) return null
        val kind = json.optString(MessageProposalKeys.KIND).trim()
            .ifEmpty { MessageProposalKeys.KIND_NEW }
        val route = json.optString(MessageProposalKeys.ROUTE).trim()
        if (route.isEmpty()) return null
        val name = ContextSanitizer.name(
            json.optString(MessageProposalKeys.NAME)
                .ifBlank { json.optString(ProposalArguments.RECIPIENT) }
                .ifBlank { json.optString(ProposalArguments.GROUP) },
        )
        val ref = json.optString(MessageProposalKeys.REF).trim().takeIf { it.isNotEmpty() }?.let { value ->
            EntityRef.parseOrNull(value)?.takeIf { it.kind == EntityKind.THREAD }
        }
        return MessageDraft(
            kind = kind,
            text = text,
            route = route,
            ref = ref,
            threadId = json.optString(MessageProposalKeys.THREAD_ID).trim().takeIf { it.isNotEmpty() },
            number = json.optString(MessageProposalKeys.NUMBER).trim().takeIf { it.isNotEmpty() },
            name = name,
        )
    }

    private fun parse(raw: String): JSONObject? =
        runCatching { JSONObject(raw) }.getOrNull()

    private data class MessageDraft(
        val kind: String,
        val text: String,
        val route: String,
        val ref: EntityRef?,
        val threadId: String?,
        val number: String?,
        val name: String,
    )

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val REASON_LINK_REJECTED = "link_rejected"
        const val REASON_NO_REPLY_ACTION = "no_reply_action"
        const val REASON_RATE_LIMITED = "rate_limited"

        const val DETAILS_LOST_HINT = "The message details were lost. Ask the driver again."
        const val OUTCOME_UNKNOWN_HINT =
            "The phone didn't answer in time; it may have been sent. Tell the driver to check the phone; don't send again."
        const val LINK_REJECTED_HINT =
            "The saved link no longer works. Offer to send it as a text message instead."
        const val NO_REPLY_ACTION_HINT =
            "This chat can't be replied to from the car; it has to be answered on the phone."
        const val RATE_LIMITED_HINT = "The phone is limiting messages right now; wait a little and try again."
        const val NOT_FOUND_HINT = "That chat isn't on the phone any more. Ask the driver again."
        const val PHONE_UNAVAILABLE_HINT = "The phone isn't connected. Try again when it reconnects."
        const val FAILED_HINT = "The message wasn't sent. Tell the driver nothing was sent."
    }
}
