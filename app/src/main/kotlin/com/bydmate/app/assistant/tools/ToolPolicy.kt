package com.bydmate.app.assistant.tools

/**
 * What a tool may do to the world. [UI] marks the card tools (`show_card`, `show_list`,
 * `show_info`, `close_card`), which are hidden when cards are off (Section 4.7).
 */
enum class ToolRisk { READ, ACT, SENSITIVE, UI }

/** Batch behaviour: [READ_ONLY] calls run in parallel, [EXCLUSIVE] calls run in call order. */
enum class ToolConcurrency { READ_ONLY, EXCLUSIVE }

/** Whether detached automation turns may be offered the tool (Section 4.7). */
enum class ToolAutomation { ALLOWED, DENIED }

/**
 * Static execution policy of a [Tool] (Section 4.6); a mixed-action tool returns a per-action
 * policy from [Tool.policyFor] and keeps its most restrictive action here.
 *
 * @property risk tool class; [ToolRisk.READ] defaults to [ToolConcurrency.READ_ONLY], any other
 *   risk to [ToolConcurrency.EXCLUSIVE].
 * @property concurrency how the executor batches the call; READ_ONLY tools run in parallel when
 *   every call of a response is READ_ONLY.
 * @property timeoutMs per-call budget in milliseconds, including a retry; within 1..[MAX_TIMEOUT_MS].
 * @property automation whether automation turns may be offered the tool.
 * @property finalWhenOk a successful result may end the turn without another model round.
 * @property untrustedOutput the tool returns untrusted external content; the executor taints the
 *   turn after it runs (AV-13). The tool puts `untrusted:true` in its own payload, or sets
 *   [ToolResult.untrusted] so the framework writes it. On the static policy it pre-taints the
 *   batch before dispatch; on [Tool.policyFor] it taints the turn when the call returns.
 * @property retryOnTimeout retry once on a transient failure (framework or inner timeout, or an
 *   exception) while at least 3 s of [timeoutMs] remain; defaults to true for READ tools.
 */
data class ToolPolicy(
    val risk: ToolRisk,
    val concurrency: ToolConcurrency =
        if (risk == ToolRisk.READ) ToolConcurrency.READ_ONLY else ToolConcurrency.EXCLUSIVE,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val automation: ToolAutomation = ToolAutomation.DENIED,
    val finalWhenOk: Boolean = false,
    val untrustedOutput: Boolean = false,
    val retryOnTimeout: Boolean = risk == ToolRisk.READ,
) {
    init {
        require(timeoutMs in 1..MAX_TIMEOUT_MS) { "timeoutMs must be within 1..$MAX_TIMEOUT_MS" }
    }

    companion object {
        /** Default per-call budget; per-tool budgets stay at or below 10 s (Section 4.3). */
        const val DEFAULT_TIMEOUT_MS = 10_000L

        /** Upper bound of [timeoutMs]; per-tool budgets stay at or below 10 s (Section 4.3). */
        const val MAX_TIMEOUT_MS = 10_000L
    }
}
