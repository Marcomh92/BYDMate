package com.bydmate.app.assistant.tools

/** Result of one [ToolCall] after the executor handled loop guard, validation, checks and execution. */
data class ToolCallOutcome(
    val call: ToolCall,
    val result: ToolResult,
    val durationMs: Long = 0L,
) {
    /** Snake_case status wire name of [result]. */
    val status: String get() = result.status

    /** True when [result] succeeded. */
    val ok: Boolean get() = result.ok
}
