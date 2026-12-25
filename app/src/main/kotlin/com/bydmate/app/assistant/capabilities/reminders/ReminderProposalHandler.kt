package com.bydmate.app.assistant.capabilities.reminders

import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.PhoneLinkContract
import com.bydmate.app.assistant.ports.ReminderFailure
import com.bydmate.app.assistant.ports.ReminderPort
import com.bydmate.app.assistant.ports.ReminderSaveResult
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandler
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderState
import javax.inject.Inject

/**
 * Executes a confirmed `REMINDER_WRITE` proposal (Section 4.10 item 2): the `reminders` tool
 * registered the driver's resolved reminder as the proposal's normalized arguments, and
 * `confirm{proposal}` (or a confirmation-card tap) runs it here under the proposal's idempotency
 * key [Proposal.opKey].
 *
 * A time reminder is created in the phone calendar (or stored with `pending_calendar` for a
 * car-only reminder), a car or place reminder is stored in Room. On success the handler speaks
 * the confirmation itself ("Reminder saved.", Section 4.10 item 9), because the confirming turn
 * ends without a model reply; an uncertain or failed write returns a hint for the model. A
 * repeated execution for the same `op_key` reports `already_done` and stores nothing twice.
 */
class ReminderProposalHandler @Inject constructor(
    private val service: ReminderPort,
    private val settings: AssistantSettings,
    private val stage: Stage,
) : ProposalHandler {

    override val kind: SensitiveActionKind = SensitiveActionKind.REMINDER_WRITE

    private val phrases = PhraseCatalog()

    override suspend fun execute(proposal: Proposal): ProposalExecutionResult {
        val draft = ReminderProposalCodec.decode(proposal.normalizedArguments)
            ?: return ProposalExecutionResult.failed(DETAILS_LOST_HINT)
        val opKey = proposal.opKey ?: PhoneLinkContract.newOpKey()
        if (service.existsForOpKey(opKey)) return ProposalExecutionResult.alreadyDone()
        return if (draft.kind == ReminderKind.TIME) {
            executeTime(draft, opKey)
        } else {
            executeCarOrPlace(draft, opKey)
        }
    }

    private suspend fun executeTime(draft: ReminderDraft, opKey: String): ProposalExecutionResult {
        val atMs = draft.atMs ?: return ProposalExecutionResult.failed(DETAILS_LOST_HINT)
        val result = service.saveTimeReminder(
            text = draft.text,
            source = draft.source,
            atMs = atMs,
            repeat = draft.repeat,
            rrule = draft.rrule,
            opKey = opKey,
            carOnly = draft.carOnly,
        )
        return when (result) {
            is ReminderSaveResult.Saved -> {
                announceSaved()
                ProposalExecutionResult.done()
            }
            is ReminderSaveResult.Failed -> when (result.failure) {
                ReminderFailure.OUTCOME_UNKNOWN -> ProposalExecutionResult.outcomeUnknown(result.hint)
                else -> ProposalExecutionResult.failed(result.hint)
            }
        }
    }

    private suspend fun executeCarOrPlace(draft: ReminderDraft, opKey: String): ProposalExecutionResult {
        val row = ReminderEntity(
            text = draft.text,
            source = draft.source,
            kind = draft.kind.wire,
            placeId = draft.placeId,
            lat = draft.lat,
            lon = draft.lon,
            label = draft.label,
            radiusM = draft.radiusM,
            value = draft.value,
            daysMask = draft.daysMask,
            repeat = draft.repeat.wire,
            state = ReminderState.ACTIVE.wire,
            createdAt = 0L,
            updatedAt = 0L,
            pendingOpKey = opKey,
        )
        service.saveCarOrPlace(row)
        announceSaved()
        return ProposalExecutionResult.done()
    }

    private fun announceSaved() {
        stage.announceAppPhrase(phrases.reminderSaved(settings.voiceLanguage()))
    }

    private companion object {
        const val DETAILS_LOST_HINT = "The reminder details were lost. Ask the driver again."
    }
}
