package com.bydmate.app.assistant.tools

import java.util.concurrent.atomic.AtomicBoolean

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

    internal fun markTainted() {
        if (taintedMark.compareAndSet(false, true)) onTainted?.invoke()
    }

    internal fun recordCall(key: String): Boolean = guard.record(key)

    override fun toString(): String = "ToolContext(origin=$origin, turnId=$turnId, cardsEnabled=$cardsEnabled)"
}

/** Reified shorthand for [ToolContext.attachment]: `ctx.attachment<EntityStore>("entities")`. */
inline fun <reified T : Any> ToolContext.attachment(key: String): T? = attachment(key, T::class.java)
