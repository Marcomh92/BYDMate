package com.bydmate.app.assistant.tools

/** Who started the turn; decides which tools may be offered (Section 4.3). */
enum class ToolOrigin {
    VOICE,
    TYPED,
    CARD_TAP,
    CARD_ACTION,
    AUTOMATION,
    SYSTEM,
}

/** Turn facts a tool may use to decide whether it is offered right now. */
data class AvailabilityContext(
    val origin: ToolOrigin,
)

/**
 * One model-facing tool (Section 4.6, AV-06).
 *
 * Implementations are stateless and contributed to the Hilt `Set<Tool>` multibinding; the
 * [ToolRegistry] sorts them by [name], asserts unique names and enforces the description limit.
 * [schema] is serialized byte-stably; [policy] declares risk, concurrency, budget and automation
 * rules that the registry and [ToolExecutor] enforce.
 */
interface Tool {
    /** Unique snake_case tool name; the model calls the tool by this name. */
    val name: String

    /** Model-facing English description: when to use the tool and what its results mean; at most 600 characters. */
    val description: String

    /** Provider-safe argument schema built with the [ToolSchema] DSL. */
    val schema: ToolSchema

    /** Static execution policy enforced by the registry and the executor. */
    val policy: ToolPolicy

    /** Returns false to hide the tool for this turn; by default the tool is offered whenever its policy allows it. */
    suspend fun available(ctx: AvailabilityContext): Boolean = true

    /**
     * Runs the tool with validated [args] and returns the model-facing result envelope.
     * Exceptions other than [kotlinx.coroutines.CancellationException] are reported as
     * `internal_error`; results never carry localized UI strings.
     */
    suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult
}
