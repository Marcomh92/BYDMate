package com.bydmate.app.assistant.tools

/**
 * Pre-execution safety seam applied by [ToolExecutor] after validation and the static policy and
 * before the tool runs (Section 4.6).
 *
 * The sensitive-action gate and the memory write guard (`assistant/safety`) plug in here when the
 * engine is wired. Checks run in list order; the first non-null result short-circuits the call
 * and replaces its execution (for example a successful `needs_confirmation` gate result or a
 * `blocked_untrusted` guard result). In an all-READ_ONLY parallel batch, checks run concurrently
 * for different calls, so a check must be thread-safe.
 */
fun interface ToolCallCheck {
    /** Returns null to allow the call, or the result that replaces its execution. */
    suspend fun check(tool: Tool, args: ValidatedArgs, ctx: ToolContext): ToolResult?
}
