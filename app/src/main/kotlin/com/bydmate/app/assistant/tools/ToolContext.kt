package com.bydmate.app.assistant.tools

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Per-turn execution context handed to tools and the [ToolExecutor] (Section 4.6).
 *
 * Create one instance per turn and reuse it across the turn's rounds and tool batches: it carries
 * the turn [origin], the loop guard, the untrusted-output taint mark and any turn-scoped
 * [attachments] wired by the engine (for example the entity store or the card stager, looked up
 * with [attachment]). The optional `onTainted` observer is invoked synchronously on the calling
 * coroutine, once, when [markTainted] first flips the mark; it must not throw or block (a
 * throwing observer would fail the running tool call, or the batch before dispatch, and would
 * delay guard propagation). For example `TurnRunner` uses it to taint the conversation's
 * `MemoryWriteGuard` as soon as an untrusted-output tool is about to run or returns, so an
 * earlier call in the same tool batch already observes it.
 *
 * During an executor run, [remainingBudgetMs] reports the time left of the current attempt's
 * budget on the executor's monotonic clock, so a tool with a layered slow port can size its own
 * epoch-millisecond deadline inside the framework timeout. [remainingTurnMs] reports the time
 * left of the enclosing live turn's hard deadline on the turn runner's monotonic clock, so a
 * tool that waits on a slower background job (confirm, D-6) can return before the turn is cut.
 *
 * @property origin who started the turn; decides automation restrictions.
 * @property turnId opaque turn identifier for traces and presentations; empty when unknown.
 * @property cardsEnabled false hides the card tools ([ToolRisk.UI]) for this turn.
 */
class ToolContext(
    val origin: ToolOrigin,
    val turnId: String = "",
    val cardsEnabled: Boolean = true,
    attachments: Map<String, Any> = emptyMap(),
    private val onTainted: (() -> Unit)? = null,
    private val turnRemainingMs: (() -> Long)? = null,
) {
    private val attached: Map<String, Any> = LinkedHashMap(attachments)
    private val guard = ToolLoopGuard()
    private val taintedMark = AtomicBoolean(false)

    /** The [ToolSelection] this turn's offered tools are resolved with. */
    val selection: ToolSelection = ToolSelection(origin, cardsEnabled)

    /** True in detached automation turns. */
    val isAutomation: Boolean get() = origin == ToolOrigin.AUTOMATION

    /**
     * True once a [ToolPolicy.untrustedOutput] tool is about to run in a batch or has returned
     * in this turn (AV-09, AV-13).
     */
    val isTainted: Boolean get() = taintedMark.get()

    /** Number of `repeated_call` strikes recorded in this turn. */
    val loopStrikes: Int get() = guard.strikes

    /** True from the second loop strike on; the turn should end with a localized failure phrase (Section 4.6). */
    val isLoopLimitReached: Boolean get() = guard.strikes >= ToolLoopGuard.MAX_STRIKES

    /** Returns the turn-scoped collaborator attached under [key], or null when none is attached. */
    fun <T : Any> attachment(key: String, type: Class<T>): T? = type.cast(attached[key])

    /**
     * Time left in milliseconds of the tool attempt running on this coroutine, measured on the
     * executor's monotonic clock from the attempt's grant (the policy timeout, or what is left
     * for the single retry), so elapsed time is already subtracted; [Long.MAX_VALUE] when a tool
     * runs outside the executor.
     */
    suspend fun remainingBudgetMs(): Long = currentCoroutineContext()[ToolAttempt]?.remainingMs() ?: Long.MAX_VALUE

    /**
     * Time left in milliseconds of the enclosing live turn's hard deadline, measured on the turn
     * runner's monotonic clock; [Long.MAX_VALUE] when the context has no live turn deadline
     * (direct tool tests, detached automation turns).
     */
    fun remainingTurnMs(): Long = turnRemainingMs?.invoke() ?: Long.MAX_VALUE

    /** Runs [block] on this coroutine with [remainingBudgetMs] measured against [clockMs] from now. */
    internal suspend fun <T> withAttemptBudget(
        budgetMs: Long,
        clockMs: () -> Long,
        block: suspend () -> T,
    ): T = withContext(ToolAttempt(clockMs() + budgetMs, clockMs)) { block() }

    internal fun markTainted() {
        if (taintedMark.compareAndSet(false, true)) onTainted?.invoke()
    }

    internal fun recordCall(key: String): Boolean = guard.record(key)

    override fun toString(): String = "ToolContext(origin=$origin, turnId=$turnId, cardsEnabled=$cardsEnabled)"
}

/** Reified shorthand for [ToolContext.attachment]: `ctx.attachment<EntityStore>("entities")`. */
inline fun <reified T : Any> ToolContext.attachment(key: String): T? = attachment(key, T::class.java)

/**
 * Coroutine-context element carrying the deadline of the current tool attempt and the monotonic
 * clock it is measured on, so [remainingMs] shrinks as the attempt runs.
 */
private class ToolAttempt(
    private val deadlineMs: Long,
    private val clockMs: () -> Long,
) : AbstractCoroutineContextElement(ToolAttempt) {
    fun remainingMs(): Long = (deadlineMs - clockMs()).coerceAtLeast(0L)

    companion object Key : CoroutineContext.Key<ToolAttempt>
}
