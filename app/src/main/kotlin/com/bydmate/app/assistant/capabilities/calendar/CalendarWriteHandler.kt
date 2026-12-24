package com.bydmate.app.assistant.capabilities.calendar

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.CalendarPort
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.phonelink.LinkCalendarCache
import com.bydmate.app.phonelink.LinkResult

/**
 * Runs a confirmed calendar proposal (Section 4.4.5, Section 4.10 item 2): sends the staged
 * phone operation with the proposal's `opKey` and, on success, speaks the app confirmation
 * (`Added to your calendar`, `Moved`, `Cancelled`) through the Stage and refreshes the cache.
 *
 * The first confirmed create on a phone without a default calendar makes the chosen calendar
 * the default (`calendar_write_id`). A replayed success becomes `already_done`; a failed write
 * maps per Section 4.3.4, with `outcome_unknown` telling the agent to check the phone.
 */
class CalendarWriteHandler(
    private val port: CalendarPort,
    private val store: CalendarWriteStore,
    private val settings: AssistantSettings,
    private val cache: LinkCalendarCache,
    private val stage: Stage,
    private val phrases: PhraseCatalog = PhraseCatalog(),
) : ProposalHandler {

    override val kind: SensitiveActionKind = SensitiveActionKind.CALENDAR_WRITE

    override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
        val opKey = proposal.opKey ?: return ProposalExecutionResult.failed(EXPIRED_HINT)
        val pending = store.get(opKey) ?: return ProposalExecutionResult.failed(EXPIRED_HINT)
        return when (val outcome = send(opKey, pending.operation)) {
            is LinkResult.Ok -> onDone(opKey, pending.operation, outcome.replayed)
            is LinkResult.Err -> CalendarLinkHints.writeFailureResult(outcome.failure)
        }
    }

    private suspend fun send(opKey: String, operation: CalendarOperation): LinkResult<*> = when (operation) {
        is CalendarOperation.Create -> port.create(opKey, operation.draft)
        is CalendarOperation.Update -> port.update(opKey, operation.request)
        is CalendarOperation.Delete -> port.delete(
            opKey = opKey,
            eventId = operation.eventId,
            scope = operation.scope,
            instanceBeginMs = operation.instanceBeginMs,
        )
    }

    private fun onDone(opKey: String, operation: CalendarOperation, replayed: Boolean): ProposalExecutionResult {
        store.remove(opKey)
        if (operation is CalendarOperation.Create && settings.calendarWriteId() == null) {
            settings.setCalendarWriteId(operation.draft.calendarId)
        }
        cache.requestRefresh()
        if (replayed) return ProposalExecutionResult.alreadyDone(CalendarLinkHints.ALREADY_DONE_HINT)
        speak(operation)
        return ProposalExecutionResult.done()
    }

    private fun speak(operation: CalendarOperation) {
        val language = settings.voiceLanguage()
        val text = when (operation) {
            is CalendarOperation.Create -> phrases.calendarAdded(language)
            is CalendarOperation.Update -> phrases.calendarMoved(language)
            is CalendarOperation.Delete -> phrases.calendarCancelled(language)
        }
        stage.announceAppPhrase(text)
    }

    companion object {
        private const val EXPIRED_HINT =
            "The proposal is no longer ready; ask the driver again to make a new one."
    }
}
