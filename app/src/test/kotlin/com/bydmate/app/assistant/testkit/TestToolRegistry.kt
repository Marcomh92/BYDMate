package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolCallCheck
import com.bydmate.app.assistant.tools.ToolClock
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolExecutor
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolRegistry
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs

/**
 * Configurable [Tool] double for assistant v2 tests (P1-T0 kit).
 *
 * Records every execution (validated args + the turn context it ran with) so tests assert on
 * recorded calls instead of verifying mocks, and answers through [handler] so one fake can
 * script success, failure, delays and throwing per test. The default handler returns a plain
 * successful `found` result with no payload; set [result] or [handler] per scenario.
 *
 * The registry's own validation still applies: [name] must be snake_case and [description]
 * non-blank and at most 600 characters, or [TestToolRegistry.build] rejects the set.
 *
 * @property name Unique snake_case tool name.
 * @property description Model-facing description (defaults to a test-tool sentence).
 * @property schema Provider-safe argument schema; parameterless by default.
 * @property policy Static policy enforced by registry/executor; READ-only by default.
 * @property availableNow Gates [available]: flip it mid-test to model a tool (dis)appearing.
 */
@Suppress("LongParameterList") // one knob per scenario dimension a test tool needs
class FakeTool(
    override val name: String,
    override val description: String = "Test tool $name for assistant v2 tests.",
    override val schema: ToolSchema = ToolSchema {},
    override val policy: ToolPolicy = ToolPolicy(ToolRisk.READ),
    var availableNow: Boolean = true,
    availability: ((AvailabilityContext) -> Boolean)? = null,
) : Tool {

    /** One recorded execution: what the executor validated and the context it ran under. */
    data class Execution(val toolName: String, val args: ValidatedArgs, val context: ToolContext)

    private val lock = Any()
    private val recordedExecutions = ArrayList<Execution>()

    /** Optional availability override; consulted after [availableNow]. */
    var availabilityOverride: ((AvailabilityContext) -> Boolean)? = availability

    /** Optional per-action policy override (P8 mixed-action tools); null keeps [policy]. */
    var policyForOverride: ((ValidatedArgs) -> ToolPolicy)? = null

    override fun policyFor(args: ValidatedArgs): ToolPolicy = policyForOverride?.invoke(args) ?: policy

    /**
     * Scripted behavior. Set it directly in a test, or use [returns]/[failsWith].
     * Throwing from the handler models a crashing tool (the executor reports `internal_error`);
     * suspending models a slow tool (budgets/cancellation apply as in production).
     */
    var handler: suspend (args: ValidatedArgs, ctx: ToolContext) -> ToolResult = { _, _ -> defaultResult() }

    /** Snapshot of every execution, in call order. */
    val executions: List<Execution>
        get() = synchronized(lock) { recordedExecutions.toList() }

    /** Number of executions so far. */
    val executionCount: Int
        get() = synchronized(lock) { recordedExecutions.size }

    /** True when the tool ran at least once. */
    val wasExecuted: Boolean get() = executionCount > 0

    /** The validated args of execution [index] (0-based), or throws when out of range. */
    fun argsAt(index: Int): ValidatedArgs {
        val snapshot = executions
        require(index in snapshot.indices) { "FakeTool $name has no execution #$index (ran ${snapshot.size} times)" }
        return snapshot[index].args
    }

    /** Drops recorded executions (the handler and availability stay as configured). */
    fun clearExecutions() {
        synchronized(lock) { recordedExecutions.clear() }
    }

    /** Scripts [result] as the answer of every execution. Returns this tool for chaining. */
    fun returns(result: ToolResult): FakeTool = apply { handler = { _, _ -> result } }

    /** Scripts a `found` result with [payload] (same envelope rules as production tools). */
    fun returnsFound(vararg payload: Pair<String, Any?>, hint: String? = null): FakeTool = apply {
        handler = { _, _ -> ToolResult.ok(FakeToolStatus.FOUND, *payload, hint = hint) }
    }

    /**
     * Scripts a handler that fails the test scenario by throwing [error] from every execution.
     * The real executor turns this into `internal_error`; direct `execute` calls rethrow it.
     */
    fun throws(error: Throwable): FakeTool = apply { handler = { _, _ -> throw error } }

    override suspend fun available(ctx: AvailabilityContext): Boolean =
        availableNow && (availabilityOverride?.invoke(ctx) ?: true)

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        try {
            return handler(args, ctx)
        } finally {
            synchronized(lock) { recordedExecutions += Execution(name, args, ctx) }
        }
    }

    private fun defaultResult(): ToolResult = ToolResult.ok(FakeToolStatus.FOUND)

    /** Status enum of the default/preset results; wire name is `found` like a lookup tool. */
    enum class FakeToolStatus { FOUND }
}

/**
 * Builds a [FakeTool] with terse scenario defaults. [block] runs on the tool before it is
 * returned, for scripting handlers and availability in one expression.
 */
@Suppress("LongParameterList") // builder knobs mirror FakeTool's
fun fakeTool(
    name: String,
    description: String = "Test tool $name for assistant v2 tests.",
    schema: ToolSchema = ToolSchema {},
    policy: ToolPolicy = ToolPolicy(ToolRisk.READ),
    availableNow: Boolean = true,
    block: FakeTool.() -> Unit = {},
): FakeTool = FakeTool(
    name = name,
    description = description,
    schema = schema,
    policy = policy,
    availableNow = availableNow,
).apply(block)

/**
 * Builds a production [ToolRegistry] from test tools and the executor/context helpers v2 tests
 * need around it (P1-T0 kit, Section 7: every v2 test uses the shared kit, no private fakes).
 *
 * The registry itself is the real production class, so name/description validation, sorting,
 * automation/card filtering and schema caching behave exactly as in the app. Duplicate or
 * malformed test tools fail at build time with the production messages.
 */
object TestToolRegistry {

    /** Builds a registry from [tools]; an empty set is rejected by the caller-visible `require`. */
    fun build(vararg tools: Tool): ToolRegistry {
        require(tools.isNotEmpty()) { "TestToolRegistry needs at least one tool" }
        return ToolRegistry(tools.toSet())
    }

    /** Builds a registry from a collection of [tools] (duplicates are rejected downstream). */
    fun build(tools: Collection<Tool>): ToolRegistry {
        require(tools.isNotEmpty()) { "TestToolRegistry needs at least one tool" }
        return ToolRegistry(tools.toSet())
    }

    /** Alias of [build] reading as a fixture declaration: `val registry = registryOf(toolA, toolB)`. */
    fun registryOf(vararg tools: Tool): ToolRegistry = build(*tools)

    /** Builds the production [ToolExecutor] over [registry] with test [checks] and [clock]. */
    fun executor(
        registry: ToolRegistry,
        checks: List<ToolCallCheck> = emptyList(),
        clock: ToolClock = ToolClock.System,
    ): ToolExecutor = ToolExecutor(registry, checks, clock)

    /** Builds a per-turn [ToolContext] for direct executor/tool calls in tests. */
    fun toolContext(
        origin: ToolOrigin = ToolOrigin.VOICE,
        turnId: String = "test-turn",
        cardsEnabled: Boolean = true,
        attachments: Map<String, Any> = emptyMap(),
    ): ToolContext = ToolContext(
        origin = origin,
        turnId = turnId,
        cardsEnabled = cardsEnabled,
        attachments = attachments,
    )

    /**
     * A READ tool answering `found` — the smallest useful lookup double. Declares the optional
     * integer `q` parameter the loop-guard tests pass (`{"q":1}` repeated three times), since
     * the strict validator rejects properties the schema does not define.
     */
    fun readTool(name: String): FakeTool = fakeTool(
        name,
        schema = ToolSchema { integer("q") },
        policy = ToolPolicy(ToolRisk.READ),
    )

    /** A parameterless ACT tool (exclusive, ordered batching) answering `found`. */
    fun actTool(name: String): FakeTool = fakeTool(
        name,
        policy = ToolPolicy(ToolRisk.ACT, concurrency = ToolConcurrency.EXCLUSIVE),
    )

    /** A final-when-ok UI (card) tool, hidden automatically when cards are off. */
    fun cardTool(name: String): FakeTool = fakeTool(
        name,
        policy = ToolPolicy(ToolRisk.UI, finalWhenOk = true),
    )
}
