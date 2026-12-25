package com.bydmate.app.assistant.safety

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.di.AssistantApplicationScope
import dagger.Lazy
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Result of waiting for a confirmed write inside the `confirm` tool call (D-6). */
sealed interface WriteAwaitResult {
    /**
     * The write settled within the tool's budget; [outcome] is the handler's reported result.
     * [appReported] is true when the runner already spoke a failed or unknown outcome and
     * recorded its event, so the turn ends without another model reply.
     */
    data class Settled(
        val outcome: ProposalOutcome,
        val hint: String?,
        val appReported: Boolean = true,
    ) : WriteAwaitResult

    /** The write is still running in its background job (`SENDING`); the real result follows later. */
    data object Pending : WriteAwaitResult
}

/**
 * Runs confirmed v3 write proposals in their own application-scoped jobs (D-6, Section 4.10
 * item 2).
 *
 * A confirmed write outlives the tool call: the link waits up to 10 s for a calendar write or a
 * reply and up to 22 s for an SMS, while `confirm` has an 8-second policy timeout and a turn has
 * 20 s. [await] therefore starts the [ProposalHandler] on the application scope and `io`
 * dispatcher (a `SupervisorJob` scope on `Dispatchers.IO`) and waits at most the caller's
 * budget; when the handler has not settled by then it speaks the pending phrase once and returns
 * [WriteAwaitResult.Pending], and the running job settles the proposal later. [startTap] starts
 * a card tap's write the same way without waiting. The job is never a child of the calling turn
 * coroutine, so cancelling the turn or the tool does not cancel the phone request.
 *
 * When a write settles the proposal is settled in [ProposalRegistry] (`done`, `failed` or
 * `outcome_unknown`) and the driver is told once:
 * - `done`/`already_done` on a tap records the `confirmed by tap` and card-button lines; on a
 *   voice confirmation the handler speaks its own confirmation and the settlement event is
 *   recorded for the next turn;
 * - `failed` speaks [PhraseCatalog.writeFailed] once; `outcome_unknown` speaks
 *   [PhraseCatalog.outcomeUnknown] once; both record a model-facing event and never become a
 *   generic timeout to the model;
 * - the confirmation card is closed (or was already closed as confirmed), and a tap closes the
 *   voice session as the old synchronous path did.
 */
@Singleton
@Suppress("TooManyFunctions", "LongParameterList") // one helper per write path, result and phrase; ports are the constructor
class WriteRunner @Inject constructor(
    private val handlers: ProposalHandlers,
    private val stage: Stage,
    // Lazy breaks the Hilt cycle through the tool registry (ConfirmTool is a Tool) and the
    // bridge's own engine dependency; neither is touched until a write actually settles.
    private val engine: Lazy<AssistantEngine>,
    private val bridge: Lazy<AssistantVoiceBridge>,
    private val settings: AssistantSettings,
    @AssistantApplicationScope private val scope: CoroutineScope,
    @Named("io") private val io: CoroutineDispatcher,
) {
    private val phrases = PhraseCatalog()
    private val pendingAnnounced = ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs the handler of the confirmed [proposal] in its own job and waits up to [waitMs] for
     * it to settle. Returns [WriteAwaitResult.Settled] with the reported outcome and hint when
     * it settled in time; otherwise speaks the pending phrase once and returns
     * [WriteAwaitResult.Pending] (the job keeps running and reports the result later). When no
     * handler is installed the proposal is abandoned and `failed` is returned without a phrase.
     *
     * The pending response is produced in a non-cancellable section and serialized on the
     * completion with the background job's settlement report (D-6): a tool timeout can no longer
     * cut off the pending phrase, and when the write settled while the wait expired its real
     * outcome wins so the pending phrase is never spoken after the failure/unknown report.
     */
    suspend fun await(proposal: Proposal, registry: ProposalRegistry, waitMs: Long): WriteAwaitResult {
        val handler = handlers.handlerFor(proposal.action)
        if (handler == null) {
            registry.abandon(proposal.id)
            return WriteAwaitResult.Settled(ProposalOutcome.FAILED, null, appReported = false)
        }
        val completion = WriteCompletion()
        launchWrite(proposal, registry, handler, completion, ReportTarget.Voice)
        completion.completed?.let { return WriteAwaitResult.Settled(it.outcome, it.hint) }
        val waited = if (waitMs > 0) withTimeoutOrNull(waitMs) { completion.signal.await() } else null
        if (waited != null) {
            completion.completed?.let { return WriteAwaitResult.Settled(it.outcome, it.hint) }
        }
        return withContext(NonCancellable) {
            val settled = synchronized(completion.signal) {
                completion.completed ?: run {
                    announcePendingOnce(proposal)
                    closeCard(proposal)
                    null
                }
            }
            if (settled != null) {
                WriteAwaitResult.Settled(settled.outcome, settled.hint)
            } else {
                WriteAwaitResult.Pending
            }
        }
    }

    /**
     * Starts the handler of the confirmed v3 proposal [proposal] tapped on the confirmation card
     * [cardId] (button [buttonLabel]) in its own job. The proposal was already settled into
     * `SENDING` by [ProposalRegistry.confirmByTap]; when the write settles it records the tap's
     * events, speaks a failure or unknown outcome once and closes the voice session of the tap
     * unless the driver used it, or opened another one, in the meantime. When no
     * handler is installed the proposal is abandoned and the failed card event is recorded.
     */
    fun startTap(proposal: Proposal, registry: ProposalRegistry, cardId: String, buttonLabel: String) {
        val handler = handlers.handlerFor(proposal.action)
        if (handler == null) {
            registry.abandon(proposal.id)
            recordTapFailure(cardId, buttonLabel, "unsupported")
            return
        }
        val completion = WriteCompletion()
        val target = ReportTarget.Tap(cardId, buttonLabel, sessionToken = openSessionToken())
        launchWrite(proposal, registry, handler, completion, target)
    }

    /** The kind of result reporting a write needs: a voice confirmation or a card tap. */
    private sealed interface ReportTarget {
        data object Voice : ReportTarget

        /** [sessionToken] is the voice session open at the tap, the only one this write may close. */
        data class Tap(val cardId: String, val buttonLabel: String, val sessionToken: Long?) : ReportTarget
    }

    private fun openSessionToken(): Long? = runCatching { bridge.get().voiceSessionToken() }
        .onFailure { error -> Log.w(TAG, "read voice session failed", error) }
        .getOrNull()

    /** The handler result returned to an awaiting caller and completed for pending callers. */
    private class CompletedWrite(val outcome: ProposalOutcome, val hint: String?)

    /**
     * Completion state of one write: [signal] wakes the awaiting `confirm` call, and [completed]
     * records the settled result under `synchronized(signal)` so the pending branch and the
     * settlement report can never both decide who speaks first (D-6).
     */
    private class WriteCompletion {
        val signal = CompletableDeferred<Unit>()

        @Volatile
        var completed: CompletedWrite? = null
    }

    /** Launches the handler on the application scope; the job outlives the calling turn (D-6). */
    private fun launchWrite(
        proposal: Proposal,
        registry: ProposalRegistry,
        handler: ProposalHandler,
        completion: WriteCompletion,
        target: ReportTarget,
    ) {
        scope.launch(io) {
            val execution = executeHandler(proposal, handler)
            registry.settle(proposal.id, execution.outcome)
            // Serialized on the completion signal with await's pending branch: the pending phrase
            // is spoken only while no settlement report is running or already done (D-6).
            synchronized(completion.signal) {
                runCatching { report(proposal, registry, execution.outcome, target) }
                    .onFailure { error -> Log.w(TAG, "proposal result reporting failed", error) }
                completion.completed = CompletedWrite(execution.outcome, execution.hint)
                completion.signal.complete(Unit)
            }
        }
    }

    /**
     * Runs [handler] once: a timed-out, cancelled or crashing handler becomes `outcome_unknown`
     * (the write may have reached the phone and a retry reuses the `op_key`), an ordinary
     * exception becomes `failed` (nothing was changed). Cancellation of the application job
     * itself is rethrown so shutdown does not report a fake outcome.
     */
    @Suppress("TooGenericExceptionCaught") // a handler failure becomes a failed write, never a crash
    private suspend fun executeHandler(proposal: Proposal, handler: ProposalHandler): ProposalExecutionResult = try {
        handler.execute(proposal)
    } catch (timeout: TimeoutCancellationException) {
        Log.w(TAG, "proposal handler timed out for ${proposal.action.wire}", timeout)
        ProposalExecutionResult.outcomeUnknown()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        Log.w(TAG, "proposal handler cancelled for ${proposal.action.wire}", cancelled)
        ProposalExecutionResult.outcomeUnknown()
    } catch (error: Exception) {
        Log.w(TAG, "proposal handler failed for ${proposal.action.wire}", error)
        ProposalExecutionResult.failed()
    } catch (error: Throwable) {
        Log.w(TAG, "proposal handler crashed for ${proposal.action.wire}", error)
        ProposalExecutionResult.outcomeUnknown()
    }

    /** Records events, speaks the failure/unknown phrase once and closes the card for [outcome]. */
    private fun report(
        proposal: Proposal,
        registry: ProposalRegistry,
        outcome: ProposalOutcome,
        target: ReportTarget,
    ) {
        withdrawPending(proposal)
        when (target) {
            ReportTarget.Voice -> reportVoiceResult(proposal, outcome)
            is ReportTarget.Tap -> reportTapResult(proposal, registry, outcome, target)
        }
        closeCard(proposal)
        if (target is ReportTarget.Tap) {
            runCatching { bridge.get().closeVoiceSession(target.sessionToken) }
                .onFailure { error -> Log.w(TAG, "close voice session after tap failed", error) }
        }
    }

    /** A voice-confirmed write: settlement event for the next turn, failure/unknown spoken once. */
    private fun reportVoiceResult(proposal: Proposal, outcome: ProposalOutcome) {
        recordProposalEvent(proposalSettlementEvent(proposal, outcome))
        when (outcome) {
            ProposalOutcome.FAILED -> speak(phrases.writeFailed(settings.voiceLanguage()))
            ProposalOutcome.OUTCOME_UNKNOWN -> speak(phrases.outcomeUnknown(settings.voiceLanguage()))
            ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> Unit
        }
    }

    /** A tapped write: the Appendix B tap line on success, the card-button line always, phrase on failure. */
    private fun reportTapResult(
        proposal: Proposal,
        registry: ProposalRegistry,
        outcome: ProposalOutcome,
        target: ReportTarget.Tap,
    ) {
        when (outcome) {
            ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> {
                val event = proposalEvent(proposal, ProposalEventOutcome.CONFIRMED_BY_TAP)
                if (!registry.emitEvent(event.text, event.origin, event.phoneKind)) recordProposalEvent(event)
            }
            ProposalOutcome.FAILED, ProposalOutcome.OUTCOME_UNKNOWN -> Unit
        }
        engine.get().recordEvent(ConversationEvents.cardButtonResult(target.cardId, target.buttonLabel, outcome.wire))
        when (outcome) {
            ProposalOutcome.FAILED -> speak(phrases.writeFailed(settings.voiceLanguage()))
            ProposalOutcome.OUTCOME_UNKNOWN -> speak(phrases.outcomeUnknown(settings.voiceLanguage()))
            ProposalOutcome.DONE, ProposalOutcome.ALREADY_DONE -> Unit
        }
    }

    /** Records a proposal event line on the engine with its D-9 content origin and phrase mark. */
    private fun recordProposalEvent(event: ProposalEvent) {
        if (event.origin.isPhoneContent) {
            val kind = event.phoneKind
            if (kind != null) {
                PhoneContentPolicy.markSensitivePhrase(event.text, kind)
            } else {
                PhoneContentPolicy.markSensitivePhrase(event.text)
            }
        }
        engine.get().recordSurfaceEvent(ConversationEvent.of(event.text, origin = event.origin))
    }

    /** Records the failed card event and closes the voice session (missing handler on a tap). */
    private fun recordTapFailure(cardId: String, buttonLabel: String, reason: String) {
        runCatching {
            engine.get().recordEvent(ConversationEvents.cardButtonResult(cardId, buttonLabel, "failed: $reason"))
        }.onFailure { error -> Log.w(TAG, "tap failure event failed", error) }
        runCatching { bridge.get().closeVoiceSession() }
            .onFailure { error -> Log.w(TAG, "close voice session after unsupported tap failed", error) }
    }

    /**
     * Speaks the pending phrase once per write when `confirm` returns `pending` (D-6). Keyed by
     * the `op_key`, which survives retries and is never reused by a later conversation's proposal.
     */
    private fun announcePendingOnce(proposal: Proposal) {
        if (!pendingAnnounced.add(proposal.opKey ?: proposal.id)) return
        speak(phrases.writePending(settings.voiceLanguage()))
    }

    /** Drops the pending phrase of [proposal] if it still waits: the result is known now. */
    private fun withdrawPending(proposal: Proposal) {
        if ((proposal.opKey ?: proposal.id) !in pendingAnnounced) return
        runCatching { stage.withdrawAppPhrase(phrases.writePending(settings.voiceLanguage())) }
            .onFailure { error -> Log.w(TAG, "withdraw pending phrase failed", error) }
    }

    /** Closes the confirmation card of [proposal] if it is still on screen, without settling again. */
    private fun closeCard(proposal: Proposal) {
        runCatching { bridge.get().closeProposalCard(proposal.id, proposal.opKey) }
            .onFailure { error -> Log.w(TAG, "close proposal card failed", error) }
    }

    /** Speaks an app phrase outside a turn; a speech failure is logged and never fails the write. */
    @Suppress("TooGenericExceptionCaught")
    private fun speak(text: String) {
        if (text.isBlank()) return
        runCatching { stage.announceAppPhrase(text) }
            .onFailure { error -> Log.w(TAG, "proposal phrase failed", error) }
    }

    private companion object {
        const val TAG = "WriteRunner"
    }
}
