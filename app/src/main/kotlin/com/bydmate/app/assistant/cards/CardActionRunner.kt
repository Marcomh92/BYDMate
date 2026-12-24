package com.bydmate.app.assistant.cards

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.capabilities.DialMode
import com.bydmate.app.assistant.capabilities.DialRequest
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.DialOutcome
import com.bydmate.app.assistant.ports.DialPreflight
import com.bydmate.app.assistant.ports.DialerPort
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.ProposalEventOutcome
import com.bydmate.app.assistant.safety.ProposalExecutionResult
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.ProposalOutcome
import com.bydmate.app.assistant.safety.ProposalRegistry
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.safety.TappedCardAction
import com.bydmate.app.assistant.safety.isV3Write
import com.bydmate.app.assistant.safety.proposalEventLine
import com.bydmate.app.assistant.stage.ButtonConfirmation
import com.bydmate.app.assistant.stage.CardTapListener
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.tools.ToolCall
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.di.AssistantApplicationScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles taps on the card window (Sections 4.9, 4.11) as the [CardTapListener]:
 *
 * - **Entity card button** — the action runs here through [ToolExecutor] with origin
 *   `CARD_ACTION`. On success the app speaks the canned confirmation for the result (button
 *   confirmations via the Stage, calls through [Stage.announceCall]), records the
 *   `card kN button "<label>": <result>` event and starts no model turn. On failure or a
 *   warning (`warnings`, `range_ok:false`) the bridge starts a `CARD_ACTION` turn carrying
 *   `<driver_action card button result/>` so the model explains.
 * - **List row** — the list card closes for the pick and a `CARD_TAP` turn starts with the
 *   row's ref or option text.
 * - **Info card button** — a `CARD_TAP` turn starts with the button's `say` text.
 * - **Confirmation card** — a confirm tap settles the gate proposal, closes the card as
 *   confirmed (no card event line) and runs the confirmed action: a call resolves the chosen
 *   number, preflights it and hands the announcement/dial to the Stage (recording `card kN
 *   button "<label>": calling`); another v2 sensitive action (dangerous vehicle command, the
 *   guard-off command, `forget{all}`) re-runs the tool through [ToolExecutor] with origin
 *   `CARD_ACTION` and the tapped card, records the result or starts a `CARD_ACTION` turn to
 *   explain a failure. A v3 write proposal (`CALENDAR_WRITE`, `MESSAGE_WRITE`, `REMINDER_WRITE`)
 *   confirms directly on the tap (AV-17, `CARD_ACTION`): its proposal handler runs with the
 *   proposal's normalized arguments and `op_key`, records the Appendix B `proposal xN (...)
 *   confirmed by tap` line and the card result, and an uncertain or failed write starts a
 *   `CARD_ACTION` turn so the model explains. Cancel and the close control dismiss the card and
 *   the Stage observer cancels the proposal with its event line. A tap whose proposal is no
 *   longer open (already confirmed by voice, cancelled or expired) is ignored, so a stale card
 *   can never dial or execute twice.
 *
 * One tap is in flight at a time: a second tap while the first is still being handled is
 * logged and ignored. Every tap interrupts the Stage first (Section 4.10: a tap during speech
 * stops TTS, cancels the turn and drops staged surfaces).
 */
@Suppress("TooManyFunctions", "LongParameterList") // one handler per card template plus the action/dial helpers; ports are the constructor
@Singleton
class CardActionRunner @Inject constructor(
    private val bridge: AssistantVoiceBridge,
    private val engine: AssistantEngine,
    private val stage: Stage,
    private val store: ConversationStore,
    private val toolExecutor: ToolExecutor,
    private val settings: AssistantSettings,
    private val dialer: DialerPort,
    private val proposalHandlers: ProposalHandlers = ProposalHandlers.EMPTY,
    @AssistantApplicationScope private val scope: CoroutineScope,
) : CardTapListener {

    private val tapInFlight = AtomicBoolean(false)

    override fun onListRowTapped(card: ListCard, row: ListCardRow) {
        launchTap {
            val input = when (row) {
                is ListCardRow.Ref -> TurnInput.pick(card.id, row.ordinal, row.name, row.ref)
                is ListCardRow.Option -> TurnInput.pick(card.id, row.ordinal, row.text, null)
            }
            stage.closeForPick(card.id)
            bridge.startTapTurn(input)
        }
    }

    override fun onInfoButtonTapped(card: InfoCard, button: InfoCardButton) {
        launchTap { bridge.startTapTurn(TurnInput.button(card.id, button.say)) }
    }

    override fun onEntityButtonTapped(card: EntityCard, button: EntityCardButton) {
        launchTap { runEntityAction(card, button) }
    }

    override fun onConfirmationButtonTapped(card: ConfirmationCard, button: ConfirmationCardButton) {
        launchTap {
            when (val action = button.action) {
                is ConfirmationAction.Cancel -> cancelConfirmation(card)
                is ConfirmationAction.Confirm -> confirmAction(card, action.numberIndex, button.label)
            }
        }
    }

    override fun onCloseTapped(card: CardSpec) {
        launchTap {
            when (card) {
                is ConfirmationCard -> {
                    val binding = bridge.confirmationBinding(card.id) ?: return@launchTap
                    if (binding.confirmed) return@launchTap
                    stage.closeByDriver(emitEvent = false)
                }
                else -> stage.closeByDriver(emitEvent = true)
            }
        }
    }

    /**
     * Runs [block] as the single tap in flight: the Stage is interrupted and any running turn
     * is cancelled first via [AssistantVoiceBridge.interruptForTap] (Section 4.10: a tap stops
     * TTS, cancels the turn and drops staged surfaces), then [block] runs on the application
     * scope. A second tap while [tapInFlight] is set is ignored — the voice port gets
     * [AssistantVoiceBridge.onTapIgnored] for its busy earcon (no-op while no session is
     * attached) — and logged, so it never crashes.
     */
    @Suppress("TooGenericExceptionCaught") // tap boundary: any failure must release the in-flight flag
    private fun launchTap(block: suspend () -> Unit) {
        if (!tapInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "card tap ignored: another tap is still in flight")
            runCatching { bridge.onTapIgnored() }.onFailure { error -> Log.w(TAG, "tap-ignored feedback failed", error) }
            return
        }
        runCatching { bridge.interruptForTap() }.onFailure { error -> Log.w(TAG, "interrupt on tap failed", error) }
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "card tap failed", error)
            } finally {
                tapInFlight.set(false)
            }
        }
    }

    // --- Entity card buttons ---

    private suspend fun runEntityAction(card: EntityCard, button: EntityCardButton) {
        val conversation = store.current() ?: run {
            Log.i(TAG, "entity button tap ignored: no live conversation")
            return
        }
        val action = button.action
        val execution = executeTool(
            conversation = conversation,
            toolName = action.toolName,
            argumentsJson = action.argumentsJson,
            driverSource = button.label,
            tapped = tappedAction(action),
        )
        val result = execution.result
        val warnings = warningsOf(result, action.toolName)
        if (!result.ok || warnings.isNotEmpty()) {
            val reason = if (!result.ok) "failed: ${result.status}" else "warnings: ${warnings.joinToString("; ")}"
            bridge.startTapTurn(TurnInput.action(card.id, button.label, reason, tappedAction(action)))
            return
        }
        announce(action.toolName, result, execution.dial)
        engine.recordEvent(ConversationEvents.cardButtonResult(card.id, button.label, result.status))
    }

    private suspend fun executeTool(
        conversation: Conversation,
        toolName: String,
        argumentsJson: String,
        driverSource: String,
        tapped: TappedCardAction?,
    ): ActionExecution {
        val capability = CapabilityScope(
            turnId = conversation.allocateTurnId(),
            entities = conversation.entityStore,
            gate = conversation.gate,
            memoryGuard = conversation.memoryGuard,
            driverSource = driverSource,
            confirmAllCalls = settings.confirmAllCalls(),
            tappedCard = tapped,
        )
        val context = ToolContext(
            origin = ToolOrigin.CARD_ACTION,
            turnId = capability.turnId.toString(),
            cardsEnabled = settings.cardsEnabled(),
            attachments = mapOf(
                CapabilityScope.ATTACHMENT_KEY to capability,
                CardAttachments.ENTITIES to conversation.entityStore,
            ),
        )
        val call = ToolCall(
            id = "card-${capability.turnId}",
            name = toolName,
            argumentsJson = argumentsJson,
        )
        val result = runCatching { toolExecutor.execute(listOf(call), context) }
            .onFailure { error -> Log.w(TAG, "card action failed", error) }
            .getOrNull()
            ?.firstOrNull()
            ?.result
            ?: ToolResult.internalError()
        return ActionExecution(result, capability.pendingDial())
    }

    private fun announce(toolName: String, result: ToolResult, dial: DialRequest?) {
        when (toolName) {
            NAVIGATE_TOOL -> announceNavigation(result)
            CALL_TOOL -> if (dial != null && result.status in CALL_STARTED_STATUSES) {
                stage.announceCall(CallAnnouncement(dial.name, dial.label), dial)
            }
        }
    }

    private fun announceNavigation(result: ToolResult) {
        when (result.status) {
            NAVIGATE_STARTED -> stage.announceButtonConfirmation(
                ButtonConfirmation.RouteStarted(etaMinutes(result)),
            )
            NAVIGATE_STOP_ADDED -> stage.announceButtonConfirmation(ButtonConfirmation.StopAdded)
            NAVIGATE_MULTIPLE -> stage.announceButtonConfirmation(ButtonConfirmation.MultipleMatches)
            NAVIGATE_PREVIEW_SHOWN -> stage.announceButtonConfirmation(ButtonConfirmation.PreviewShown)
        }
    }

    private fun etaMinutes(result: ToolResult): Int? {
        val payload = payloadOf(result) ?: return null
        return if (payload.has("eta_min") && !payload.isNull("eta_min")) payload.optInt("eta_min") else null
    }

    /**
     * Warnings of a successful action result: the result's `warnings` array plus `range_ok:false`
     * (a route that exceeds the remaining range, Section 4.13). A failed result is handled by
     * the caller and returns no warnings.
     */
    private fun warningsOf(result: ToolResult, toolName: String): List<String> {
        if (!result.ok) return emptyList()
        val payload = payloadOf(result) ?: return emptyList()
        val warnings = ArrayList<String>()
        payload.optJSONArray(WARNINGS_KEY)?.let { array ->
            for (index in 0 until array.length()) {
                val item = array.optString(index).trim()
                if (item.isNotEmpty()) warnings += item
            }
        }
        if (toolName == NAVIGATE_TOOL && payload.has(RANGE_OK_KEY) && !payload.optBoolean(RANGE_OK_KEY, true)) {
            warnings += "range_ok:false"
        }
        return warnings
    }

    private fun payloadOf(result: ToolResult): JSONObject? = runCatching { JSONObject(result.json) }.getOrNull()

    private fun tappedAction(action: CardAction): TappedCardAction? {
        val sensitive = action.sensitiveAction ?: return null
        val target = action.target ?: return null
        return TappedCardAction(sensitive, target)
    }

    private class ActionExecution(val result: ToolResult, val dial: DialRequest?)

    // --- Confirmation card ---

    /**
     * Cancels the proposal through the Stage: the card is dismissed with no card event line and
     * the Stage observer settles the gate proposal and emits `confirmation for <action> <name>
     * cancelled`. A binding already confirmed (the card is closing as confirmed) ignores it.
     */
    private fun cancelConfirmation(card: ConfirmationCard) {
        val binding = bridge.confirmationBinding(card.id) ?: return
        if (binding.confirmed) return
        stage.closeByDriver(emitEvent = false)
    }

    /**
     * Confirms the proposal, closes the card as confirmed and runs the confirmed action:
     * - a v3 write proposal (`CALENDAR_WRITE`, `MESSAGE_WRITE`, `REMINDER_WRITE`) is confirmed
     *   directly through [ProposalRegistry.confirmByTap] and its handler runs without a `confirm`
     *   tool call (AV-17, `CARD_ACTION`; see [executeWriteProposal]);
     * - a call resolves the chosen number, preflights it through the [DialerPort] and hands the
     *   announcement/dial to the Stage ([Stage.announceCall]) with the `card kN button
     *   "<label>": calling` event;
     * - any other sensitive action re-runs its tool through [ToolExecutor] with origin
     *   `CARD_ACTION` and the tapped card, records the result event or starts a `CARD_ACTION`
     *   turn when the retry failed or carried warnings.
     * A tap whose proposal is no longer open cannot confirm again and closes the stale card.
     */
    private suspend fun confirmAction(card: ConfirmationCard, numberIndex: Int?, buttonLabel: String) {
        val binding = bridge.confirmationBinding(card.id) ?: return
        if (binding.confirmed) return
        if (card.action.isV3Write) {
            val proposal = binding.gate.registry.confirmByTap(binding.proposal.id)
            if (proposal == null) {
                stage.closeConfirmed(card.id)
                return
            }
            binding.confirmed = true
            stage.closeConfirmed(card.id)
            executeWriteProposal(card, buttonLabel, binding.gate.registry, proposal)
            return
        }
        if (!binding.gate.confirm(card.action, card.target)) {
            stage.closeConfirmed(card.id)
            return
        }
        binding.confirmed = true
        stage.closeConfirmed(card.id)
        if (card.action == SensitiveActionKind.CALL) {
            confirmCall(card, buttonLabel, numberIndex, binding)
        } else {
            confirmOtherAction(card, buttonLabel)
        }
    }

    /**
     * Announces and dials a confirmed call; records the lifecycle event or the failed reason.
     * The preflight and the [DialRequest] carry the entity's raw stored number — [dialString]
     * only decides whether it is dialable, and the dialer boundary derives the dialed string.
     */
    private suspend fun confirmCall(
        card: ConfirmationCard,
        buttonLabel: String,
        numberIndex: Int?,
        binding: AssistantVoiceBridge.ConfirmationBinding,
    ) {
        val target = card.target as? ActionTarget.Entity
        val entity = target?.let { binding.entities.get(it.ref) }
        val number = entity?.let { resolveNumber(it, numberIndex) }
        if (number == null || dialString(number.number) == null) {
            failConfirmed(card, buttonLabel, if (entity == null) "no_target" else "no_number")
            return
        }
        val rawNumber = number.number
        val preflight = runCatching { dialer.preflight(rawNumber) }.getOrNull()
        val mode = when (preflight) {
            DialPreflight.DirectCall -> DialMode.CALL
            DialPreflight.DialScreenOnly -> DialMode.DIAL_SCREEN
            DialPreflight.PermissionDenied, DialPreflight.Failed, null -> {
                val failed = if (preflight == DialPreflight.Failed) DialOutcome.Failed else DialOutcome.PermissionDenied
                stage.onDialOutcome(DialRequest(rawNumber, number.name, number.label, DialMode.CALL), failed)
                bridge.closeVoiceSession()
                return
            }
        }
        val request = DialRequest(rawNumber, number.name, number.label, mode)
        engine.recordEvent(ConversationEvents.cardButtonResult(card.id, buttonLabel, CALLING_STATUS))
        stage.announceCall(CallAnnouncement(number.name, number.label), request)
    }

    /**
     * Re-runs the confirmed non-call sensitive action through the tool layer (the tool checks
     * the gate again with the tapped card, which confirms the pair): a success records the
     * `card kN button "<label>": <status>` event, a failure or warning starts a `CARD_ACTION`
     * turn so the model explains.
     */
    private suspend fun confirmOtherAction(card: ConfirmationCard, buttonLabel: String) {
        val invocation = confirmedInvocation(card)
        if (invocation == null) {
            failConfirmed(card, buttonLabel, "unsupported")
            return
        }
        val conversation = store.current()
        if (conversation == null) {
            Log.i(TAG, "confirmed action ignored: no live conversation")
            failConfirmed(card, buttonLabel, "no_conversation")
            return
        }
        val tapped = TappedCardAction(card.action, card.target)
        val execution = executeTool(
            conversation = conversation,
            toolName = invocation.toolName,
            argumentsJson = invocation.argumentsJson,
            driverSource = buttonLabel,
            tapped = tapped,
        )
        val result = execution.result
        val warnings = warningsOf(result, invocation.toolName)
        if (!result.ok || warnings.isNotEmpty()) {
            val reason = if (!result.ok) "failed: ${result.status}" else "warnings: ${warnings.joinToString("; ")}"
            bridge.startTapTurn(TurnInput.action(card.id, buttonLabel, reason, tapped))
            return
        }
        engine.recordEvent(ConversationEvents.cardButtonResult(card.id, buttonLabel, result.status))
        bridge.closeVoiceSession()
    }

    /**
     * Runs the confirmed v3 write [proposal] through the proposal handler of its kind (the
     * card tap is the driver's confirmation, AV-17 `CARD_ACTION`): the proposal is settled as
     * `DONE`, `UNKNOWN` or remains `CONFIRMED` on failure. A completed or replayed write records
     * the Appendix B `proposal xN (<summary>) confirmed by tap` line and the `card kN button
     * "<label>": <outcome>` event, then closes the voice session; an uncertain or failed write
     * starts a `CARD_ACTION` turn so the model explains. A confirmed proposal that cannot run
     * here (no live conversation, no installed handler) is abandoned, so it is never confirmable
     * again.
     */
    @Suppress("TooGenericExceptionCaught") // tap boundary: a handler failure becomes a failed write, never a crash
    private suspend fun executeWriteProposal(
        card: ConfirmationCard,
        buttonLabel: String,
        registry: ProposalRegistry,
        proposal: Proposal,
    ) {
        if (store.current() == null) {
            Log.i(TAG, "confirmed write ignored: no live conversation")
            registry.abandon(proposal.id)
            failConfirmed(card, buttonLabel, "no_conversation")
            return
        }
        val handler = proposalHandlers.handlerFor(proposal.action)
        if (handler == null) {
            registry.abandon(proposal.id)
            failConfirmed(card, buttonLabel, "unsupported")
            return
        }
        val execution = try {
            handler.execute(proposal)
        } catch (cancelled: CancellationException) {
            // Cancelled mid-write: the write may have reached the phone; retry with the same op_key.
            registry.settle(proposal.id, ProposalOutcome.OUTCOME_UNKNOWN)
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "proposal handler failed for ${proposal.action.wire}", error)
            ProposalExecutionResult.failed()
        } catch (error: Throwable) {
            // A Throwable mid-write may have reached the phone: settle as unknown so the in-flight
            // marker is released and a retry reuses the op_key.
            registry.settle(proposal.id, ProposalOutcome.OUTCOME_UNKNOWN)
            throw error
        }
        registry.settle(proposal.id, execution.outcome)
        when (execution.outcome) {
            ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> {
                val line = proposalEventLine(proposal, ProposalEventOutcome.CONFIRMED_BY_TAP)
                if (!registry.emitEvent(line)) engine.recordEvent(line)
                engine.recordEvent(ConversationEvents.cardButtonResult(card.id, buttonLabel, execution.outcome.wire))
                bridge.closeVoiceSession()
            }
            ProposalOutcome.OUTCOME_UNKNOWN, ProposalOutcome.FAILED ->
                bridge.startTapTurn(
                    TurnInput.action(
                        card.id,
                        buttonLabel,
                        execution.outcome.wire,
                        TappedCardAction(card.action, card.target),
                    ),
                )
        }
    }

    /** Maps a confirmed non-call proposal target to the tool call that re-runs it. */
    private fun confirmedInvocation(card: ConfirmationCard): ToolInvocation? = when (card.action) {
        SensitiveActionKind.VEHICLE_COMMAND -> vehicleInvocation(card.target as? ActionTarget.VehicleCommand)
        SensitiveActionKind.FORGET_ALL ->
            if (card.target == ActionTarget.ForgetAll) ToolInvocation(FORGET_TOOL, ALL_MEMORY_ARGS) else null
        else -> null
    }

    private fun vehicleInvocation(target: ActionTarget.VehicleCommand?): ToolInvocation? {
        if (target == null) return null
        if (target.command == SENTRY_COMMAND) {
            val args = JSONObject()
                .put("action", SENTRY_COMMAND)
                .put("value", target.value?.takeIf { it.isNotBlank() } ?: SENTRY_OFF)
            return ToolInvocation(SYSTEM_CONTROL_TOOL, args.toString())
        }
        val args = JSONObject().put("command", target.command)
        target.value?.let { args.put("value", it) }
        return ToolInvocation(VEHICLE_CONTROL_TOOL, args.toString())
    }

    private fun failConfirmed(card: ConfirmationCard, buttonLabel: String, reason: String) {
        engine.recordEvent(ConversationEvents.cardButtonResult(card.id, buttonLabel, "failed: $reason"))
        bridge.closeVoiceSession()
    }

    private class ToolInvocation(val toolName: String, val argumentsJson: String)

    private fun resolveNumber(entity: Entity, numberIndex: Int?): ResolvedNumber? = when (entity) {
        is Entity.Contact -> {
            val numbers = entity.numbers
            val index = numberIndex ?: if (numbers.size == 1) 1 else null
            val chosen = index?.takeIf { it in 1..numbers.size }?.let { numbers[it - 1] }
            val label = chosen?.label?.takeIf { numbers.size > 1 }
            chosen?.let { ResolvedNumber(it.number, entity.name, label) }
        }
        is Entity.Place -> {
            val phone = entity.phone?.trim().orEmpty()
            if (phone.isEmpty()) null else ResolvedNumber(phone, entity.name, null)
        }
        is Entity.Address, is Entity.Weather, is Entity.Event, is Entity.Reminder, is Entity.Thread -> null
    }

    private class ResolvedNumber(val number: String, val name: String, val label: String?)

    private companion object {
        const val TAG = "CardActionRunner"
        const val NAVIGATE_TOOL = "navigate"
        const val CALL_TOOL = "call"
        const val VEHICLE_CONTROL_TOOL = "vehicle_control"
        const val SYSTEM_CONTROL_TOOL = "system_control"
        const val FORGET_TOOL = "forget"
        const val SENTRY_COMMAND = "sentry"
        const val SENTRY_OFF = "off"
        const val ALL_MEMORY_ARGS = """{"all":true}"""
        const val CALLING_STATUS = "calling"
        const val NAVIGATE_STARTED = "started"
        const val NAVIGATE_STOP_ADDED = "stop_added"
        const val NAVIGATE_MULTIPLE = "multiple"
        const val NAVIGATE_PREVIEW_SHOWN = "preview_shown"
        const val WARNINGS_KEY = "warnings"
        const val RANGE_OK_KEY = "range_ok"
        val CALL_STARTED_STATUSES = setOf("calling", "dial_opened")
    }
}
