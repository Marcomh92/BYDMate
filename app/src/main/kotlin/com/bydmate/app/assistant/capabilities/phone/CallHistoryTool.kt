package com.bydmate.app.assistant.capabilities.phone

import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.assistant.capabilities.capabilityScope
import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.ports.CallHistoryFilter
import com.bydmate.app.assistant.ports.CallHistoryPort
import com.bydmate.app.assistant.ports.CallHistoryQueryResult
import com.bydmate.app.assistant.ports.MAX_LIMIT
import com.bydmate.app.assistant.ports.formatClockTime
import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import javax.inject.Inject
import javax.inject.Singleton

/** Wire statuses of `call_history` (Section 4.11, Appendix A). */
enum class CallHistoryStatus {
    CALLS,
    PHONE_UNAVAILABLE,
}

/**
 * `call_history`: recent calls from the driver's phone (Section 4.7.1, Appendix A).
 *
 * Read-only and denied in AUTOMATION (Section 4.10 item 11). Offered only when the persisted
 * capability snapshot says calls are reachable (`linkCalls` or `pbapCalls`, Section 4.10 item 7);
 * when the source becomes unreachable mid-session it fails with `phone_unavailable` without
 * changing the schema (AV-08). The result carries `calls` entries newest first —
 * `{ref, name, type, at, count}` — plus `as_of` (local `HH:mm`) when PBAP supplied them.
 * Entries register contact refs usable with `call` for calling back.
 */
@Singleton
class CallHistoryTool @Inject constructor(
    private val service: CallHistoryPort,
) : Tool {

    override val name: String = "call_history"

    override val description: String =
        "Recent calls from the driver's phone, newest first: filter missed (default), incoming, " +
            "outgoing or all. Repeated calls from one person are grouped. Entries carry contact " +
            "refs for call, e.g. to call back."

    override val schema: ToolSchema = ToolSchema {
        enumString("filter", listOf("missed", "incoming", "outgoing", "all"))
        integer("limit", minimum = 1L, maximum = MAX_LIMIT.toLong())
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.READ,
        concurrency = ToolConcurrency.READ_ONLY,
        timeoutMs = CALL_HISTORY_TIMEOUT_MS,
        automation = ToolAutomation.DENIED,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = ctx.capabilities.callHistoryAvailable

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val scope = ctx.capabilityScope() ?: return ToolResult.internalError()
        val filter = CallHistoryFilter.fromWire(args.enumValue("filter")) ?: CallHistoryFilter.MISSED
        val limit = (args.int("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val budgetMs = pbapBudgetMs(ctx) ?: return ToolResult.timeout()
        val result = service.query(
            filter = filter,
            limit = limit,
            entities = scope.entities,
            turnId = scope.turnId,
            budgetMs = budgetMs,
        )
        return when (result) {
            is CallHistoryQueryResult.Loaded -> loaded(result)
            CallHistoryQueryResult.Unavailable -> ToolResult.fail(
                CallHistoryStatus.PHONE_UNAVAILABLE,
                hint = PHONE_UNAVAILABLE_HINT,
            )
        }
    }

    private fun loaded(result: CallHistoryQueryResult.Loaded): ToolResult {
        val calls = result.entries.map { entry ->
            linkedMapOf<String, Any?>(
                "ref" to entry.ref.value,
                "name" to entry.name,
                "type" to entry.type,
                "at" to formatClockTime(entry.atMs),
                "count" to entry.count,
            )
        }
        val asOf = result.asOfMs?.let(::formatClockTime)
        return ToolResult.ok(CallHistoryStatus.CALLS, "calls" to calls, "as_of" to asOf)
    }

    /**
     * PBAP fallback budget inside the tool timeout, keeping a margin for the result to return.
     * Null when the remaining budget cannot cover that margin: the tool then reports a timeout
     * rather than letting a 1 ms PBAP attempt look like a source failure.
     */
    private suspend fun pbapBudgetMs(ctx: ToolContext): Long? {
        val remaining = ctx.remainingBudgetMs()
        if (remaining <= AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS) return null
        return (remaining - AssistantBudgets.CONTACT_DEADLINE_MARGIN_MS)
            .coerceIn(1L, PbapContactsSource.TOTAL_TIMEOUT_MS)
    }

    companion object {
        /** Policy timeout (Section 4.11: 6 s). */
        const val CALL_HISTORY_TIMEOUT_MS = 6_000L

        /** Entries returned when `limit` is omitted. */
        const val DEFAULT_LIMIT = 10

        private const val PHONE_UNAVAILABLE_HINT =
            "The phone's call log isn't available. Tell the driver briefly."
    }
}
