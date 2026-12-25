package com.bydmate.app.assistant

import android.util.Log
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.memory.MemoryMigration
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of [AssistantEngine.runDetached] (Section 4.17). */
sealed interface DetachedTurnResult {
    /** A live or detached turn was already running; nothing was started. */
    data object Busy : DetachedTurnResult

    /**
     * The detached turn ran; [output] is its result. A detached turn preempted by a live turn
     * completes as `outcome = CANCELLED` with no reply, which an automation caller treats as no
     * answer.
     */
    data class Completed(val output: TurnOutput) : DetachedTurnResult
}

/**
 * Facade over the assistant turn pipeline (Section 4.2): starts live turns, cancels the active
 * turn, runs detached automation turns and collects events for the next live turn.
 *
 * Single flight: live [startTurn] calls serialize on one lock (a second caller waits until the
 * active turn, including its cooperative cancellation commit, has finished). [runDetached]
 * returns [DetachedTurnResult.Busy] instead of waiting while any turn is active, and a new live
 * turn preempts a running detached turn so a driver utterance never waits behind automation.
 *
 * [cancel] is cooperative: the active turn's coroutine is cancelled, the runner stops the stream
 * or tool batch, commits what happened (AV-07) and returns its [TurnOutput], which [startTurn]
 * then returns.
 *
 * [startTurn] doubles as the assistant's startup hook for the one-time legacy imports: before
 * the live turn reads its memory block it awaits [MemoryMigration]'s import of the old
 * `agent_memory` data and [AssistantSettings]' key migrations (idle window, follow-up seconds).
 * Both are idempotent and a cheap no-op once their markers are set, so the first turn after an
 * update, or after an older backup was restored, already sees the migrated data. The two
 * parameters are null only in tests without preferences.
 *
 * The "Smart assistant" switch (`agent_enabled`, Section 4.20) gates both entry points: while it
 * is off for an offline voice language (the only languages where the switch exists, as in v1),
 * [startTurn] and [runDetached] send no request and return a failed output with
 * [AssistantFailure.DISABLED]. Online voice languages always run the assistant; the offline
 * command path does not go through this engine and keeps working either way.
 *
 * A normal live or detached turn is recorded into the session transcript by [TurnRunner] once it
 * finishes; the fallback outputs this facade produces itself (the disabled switch, a crash or a
 * cooperative cancellation before the runner returned) are recorded through
 * [TurnRunner.recordFallbackTurn], so every turn reaches the transcript exactly once.
 */
@Singleton
@Suppress("TooManyFunctions") // one engine facade: turn entry points, cancellation, guards and startup migration
class AssistantEngine @Inject constructor(
    private val runner: TurnRunner,
    private val migration: MemoryMigration? = null,
    private val settings: AssistantSettings? = null,
    /**
     * Initiative engine used to cancel a running SYSTEM (proactive) round when the driver
     * speaks (HAR-04). Wrapped in [Lazy] because the engine reaches this facade through its
     * SYSTEM turn deliverer; null in tests without initiative delivery.
     */
    private val initiativeEngine: Lazy<InitiativeEngine>? = null,
) {
    private val turnMutex = Mutex()
    private val pendingLock = Any()
    private val pendingEvents = ArrayList<ConversationEvent>()

    private val _outputs = MutableSharedFlow<TurnOutput>(extraBufferCapacity = OUTPUT_BUFFER)
    /**
     * Every finished live turn's [TurnOutput], including cancelled and failed ones, as it is
     * returned from [startTurn]. Detached turns are not emitted here; their output goes only to
     * the [runDetached] caller so nothing speaks an automation answer twice.
     */
    val outputs: SharedFlow<TurnOutput> = _outputs.asSharedFlow()

    @Volatile
    private var active: ActiveTurn? = null

    /**
     * Runs one live turn for [input] and returns its [TurnOutput] once the turn completed, failed
     * or was cancelled through [cancel]. While the smart-assistant switch is off for an offline
     * voice language ([isDisabled]) the turn makes no request and returns
     * `TurnOutput.failed(input.origin, AssistantFailure.DISABLED)`, which is also emitted on
     * [outputs] like any other live turn's result; a template SYSTEM turn (no model call) still
     * runs so reminders and other spoken triggers are not blocked by the switch, and a composed
     * SYSTEM turn falls back to its template branch when one is present (Section 4.8.5).
     *
     * Driver input preempts a running SYSTEM (proactive) round before waiting on the turn lock
     * (HAR-04): the initiative engine cancels its composed/delivered SYSTEM turn, so the driver's
     * turn is never queued behind a briefing that would then be spoken over the answer.
     *
     * @throws IllegalArgumentException when [input] is an automation prompt; use [runDetached].
     */
    suspend fun startTurn(input: TurnInput): TurnOutput {
        require(input.origin != TurnOrigin.AUTOMATION) { "Automation prompts run through runDetached." }
        if (input.origin != TurnOrigin.SYSTEM) {
            initiativeEngine?.get()?.cancelRunningSystemTurn(CANCEL_REASON_DRIVER_INPUT)
        }
        active?.takeIf { !it.live }?.cancel()
        return turnMutex.withLock {
            val effectiveInput = if (isDisabled()) {
                when {
                    input is TurnInput.SystemTrigger && !input.composed -> input
                    input is TurnInput.SystemTrigger && input.composed &&
                        !input.spokenTemplate.isNullOrBlank() -> input.copy(composed = false)
                    else -> null
                }
            } else {
                input
            }
            if (effectiveInput == null) {
                val output = recordFallback(runner, input, TurnOutput.failed(input.origin, AssistantFailure.DISABLED))
                _outputs.tryEmit(output)
                return@withLock output
            }
            runStartupMigrations()
            val handle = ActiveTurn(live = true)
            active = handle
            try {
                val output = runGuarded(handle, effectiveInput) { runner.run(effectiveInput, drainPendingEvents()) }
                _outputs.tryEmit(output)
                output
            } finally {
                if (active === handle) active = null
            }
        }
    }

    /**
     * Runs one detached automation turn for [prompt] (Section 4.17): fresh context, no memory, no
     * history, `ALLOWED` tools only, no surfaces; the gate and the memory guard deny sensitive
     * actions and memory writes. Returns [DetachedTurnResult.Busy] without running anything when a
     * live or detached turn is active. A live turn arriving meanwhile preempts this turn: the call
     * then returns [DetachedTurnResult.Completed] with a cancelled output and no reply, so an
     * automation caller treats it as no answer. While the smart-assistant switch is off for an
     * offline voice language ([isDisabled]) the result is a completed failed output with
     * [AssistantFailure.DISABLED] and no request is made.
     */
    suspend fun runDetached(prompt: String): DetachedTurnResult {
        if (!turnMutex.tryLock()) return DetachedTurnResult.Busy
        try {
            val input = TurnInput.Automation(prompt)
            if (isDisabled()) {
                val failed = recordFallback(runner, input, TurnOutput.failed(TurnOrigin.AUTOMATION, AssistantFailure.DISABLED))
                return DetachedTurnResult.Completed(failed)
            }
            val handle = ActiveTurn(live = false)
            active = handle
            val output = runGuarded(handle, input) { runner.runDetached(prompt) }
            return DetachedTurnResult.Completed(output)
        } finally {
            if (active?.live == false) active = null
            turnMutex.unlock()
        }
    }

    /** Cooperatively cancels the active turn (live or detached); a no-op when none is active. */
    fun cancel() {
        active?.cancel()
    }

    /**
     * Runs the one-time legacy imports before the live turn reads settings and the memory block.
     * Any failure is logged and never fails the turn; a later turn retries while a migration
     * marker is unset.
     *
     * Called inside the turn lock before the active-turn handle is published, so a [cancel]
     * arriving in that window is a no-op: the migration is short, non-blocking prefs/Room work
     * and the turn then runs (a caller cannot cancel a turn that has not started yet).
     */
    @Suppress("TooGenericExceptionCaught") // a broken legacy prefs value must never fail the voice turn
    private suspend fun runStartupMigrations() {
        try {
            migration?.migrateIfNeeded()
            settings?.migrateIfNeeded()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "Assistant startup migration failed", error)
        }
    }

    /**
     * Queues [event] for the next live turn's `<events>` block (AV-03). The backlog keeps the
     * newest [ContextAssembler.MAX_EVENT_LINES] events and drops the oldest first, so a long run
     * of offline commands or surface changes never piles up a stale history for the next turn.
     */
    fun recordSurfaceEvent(event: ConversationEvent) {
        synchronized(pendingLock) {
            if (pendingEvents.size >= ContextAssembler.MAX_EVENT_LINES) pendingEvents.removeAt(0)
            pendingEvents += event
        }
    }

    /** Queues a model-facing event line for the next live turn's `<events>` block. */
    fun recordEvent(text: String, atMs: Long = System.currentTimeMillis()) {
        recordSurfaceEvent(ConversationEvent.of(text, atMs))
    }

    /**
     * Drops queued pending phone events (messages and calls) from the next turn's `<events>`
     * block (MSG-11, D-1): called when car power goes OFF so phone notices of this drive never
     * surface in the next drive's first turn.
     */
    fun clearQueuedMessageEvents() {
        synchronized(pendingLock) {
            pendingEvents.removeAll { event ->
                event.origin.isPhoneContent || PhoneContentPolicy.isPhoneEvent(event.text)
            }
        }
    }

    /**
     * Drops queued pending events carrying phone content of [kind] from the next turn's
     * `<events>` block (D-1): called when the driver switches that phone capability off, so
     * message or call lines never reach a later turn's context.
     */
    fun clearQueuedEvents(kind: PhoneContentKind) {
        synchronized(pendingLock) {
            pendingEvents.removeAll { event ->
                PhoneContentPolicy.eventContentKind(event.text, event.origin) == kind
            }
        }
    }

    /** Queues the `local command` event line of an offline NLU command for the next live turn (Section 4.17). */
    fun recordLocalCommand(text: String, outcome: String, atMs: Long = System.currentTimeMillis()) {
        recordEvent(ConversationEvents.localCommand(text, outcome), atMs)
    }

    /**
     * True when the "Smart assistant" switch (`agent_enabled`) keeps the engine off: it is off
     * and the voice language is an offline one, which is where v1 offered the switch (online voice
     * languages run the assistant whether or not the stored flag says so). No settings object
     * (tests without preferences) means the engine runs.
     */
    private suspend fun isDisabled(): Boolean {
        val current = settings ?: return false
        return !current.agentEnabled() && current.voiceLanguage().offline
    }

    private fun drainPendingEvents(): List<ConversationEvent> = synchronized(pendingLock) {
        if (pendingEvents.isEmpty()) {
            emptyList()
        } else {
            pendingEvents.toList().also { pendingEvents.clear() }
        }
    }

    /**
     * Runs [block] as the active turn so [cancel] can stop it cooperatively while the turn still
     * returns its committed output. The child starts undispatched, so it has suspended (or
     * finished) before [ActiveTurn.attach] runs and a cancel arriving in between still reaches it.
     * A fallback output produced here (crash or cancellation before the runner returned) is
     * recorded for [input] through [recordFallback]; a runner output was already recorded by the
     * runner.
     */
    @Suppress("TooGenericExceptionCaught") // the facade must return a typed output, not crash its caller
    private suspend fun runGuarded(handle: ActiveTurn, input: TurnInput, block: suspend () -> TurnOutput): TurnOutput {
        val origin = input.origin
        val output = coroutineScope {
            val child = launch(start = CoroutineStart.UNDISPATCHED) {
                val result = try {
                    block()
                } catch (ignored: CancellationException) {
                    recordFallback(runner, input, TurnOutput.cancelled(origin))
                } catch (error: Exception) {
                    Log.w(TAG, "Assistant turn crashed", error)
                    recordFallback(runner, input, TurnOutput.failed(origin, AssistantFailure.INTERNAL_ERROR))
                }
                handle.publish(result)
            }
            handle.attach(child)
            child.join()
            handle.output
        }
        return output ?: recordFallback(runner, input, TurnOutput.cancelled(origin))
    }

    /** The active turn's job and its published output; [cancel] and [attach] race safely. */
    private class ActiveTurn(val live: Boolean) {
        private val lock = Any()
        private var job: Job? = null
        private var cancelled = false

        @Volatile
        var output: TurnOutput? = null

        fun attach(job: Job) {
            val cancelNow = synchronized(lock) {
                this.job = job
                cancelled
            }
            if (cancelNow) job.cancel()
        }

        fun cancel() {
            val current = synchronized(lock) {
                cancelled = true
                job
            }
            current?.cancel()
        }

        fun publish(result: TurnOutput) {
            output = result
        }
    }

    private companion object {
        const val TAG = "AssistantEngine"
        const val OUTPUT_BUFFER = 8

        /** Reason passed to [InitiativeEngine.cancelRunningSystemTurn] for a driver-started turn. */
        const val CANCEL_REASON_DRIVER_INPUT = "driver_input"
    }
}

/** Records a fallback [output] for [input] and returns it with the resolved session/chain ids. */
private fun recordFallback(runner: TurnRunner, input: TurnInput, output: TurnOutput): TurnOutput {
    val origin = output.contentOrigin.merge(PhoneContentPolicy.originOf(input))
    val marked = if (origin == output.contentOrigin) output else output.copy(contentOrigin = origin)
    return runner.recordFallbackTurn(input, marked)
}
