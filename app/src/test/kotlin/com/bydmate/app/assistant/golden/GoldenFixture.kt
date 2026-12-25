package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.SafetyDecisionKind
import com.bydmate.app.assistant.core.SurfaceRequest
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolRegistry
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue

/**
 * Golden-scenario kit (P6-U2, plan Section 5/7): a [GoldenFixture] mirroring `RunnerFixture`
 * but with the pieces the golden suite needs that the shared fixture cannot inject - a
 * [LiveContextProvider] (S11/S12/S30) and settings applied before the first turn freezes the
 * session system (S27/S28/S29) - plus shared outcome/surface/history assertions. The Stage
 * stand-in steps a real Stage would own (marking gate proposals shown, recording card/list
 * presentations) live here as explicit helpers so each scenario states them at the turn where
 * production would have played the reply.
 */
@Suppress("LongParameterList") // fixture wiring: one knob per collaborator a scenario turns
class GoldenFixture(
    val ports: FakePorts = FakePorts(),
    val mono: FakeClock = FakeClock(startMs = 0L),
    tools: List<Tool> = realTools(ports),
    val llm: ScriptedLlm = ScriptedLlm(),
    liveContext: LiveContextProvider = LiveContextProvider.Empty,
    configureSettings: (AssistantSettings) -> Unit = {},
) {
    val prefs = FakeSharedPreferences()
    val screen = FakeScreen()
    val wall = FakeClock(startMs = WALL_EPOCH_MS)
    val settings: AssistantSettings = AssistantSettings(prefs)

    val assembler: ContextAssembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        screenState = screen,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource.of(wall, UTC),
    )

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = screen,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
    )
    val registry: ToolRegistry = TestToolRegistry.build(tools)
    val executor = TestToolRegistry.executor(registry, clock = mono)
    val runner = com.bydmate.app.assistant.core.TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = executor,
        settings = settings,
        liveContext = liveContext,
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
    )
    val engine: AssistantEngine = AssistantEngine(runner)

    init {
        // Applied before any turn runs: the first turn freezes System[0]/System[1] (AV-08), so a
        // settings scenario that arrives after it would test the wrong session variant.
        configureSettings(settings)
    }

    companion object {
        const val WALL_EPOCH_MS: Long = 1_785_000_000_000L
        val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    }
}

/** First outcome of [name] this turn, failing the test with the full tool list when absent. */
fun TurnOutput.outcomeNamed(name: String): com.bydmate.app.assistant.core.TurnToolOutcome {
    val outcome = toolOutcomes.firstOrNull { it.name == name }
    assertNotNull("expected tool $name, got ${toolOutcomes.map { it.name }}", outcome)
    return outcome!!
}

/** Asserts tool [name] ran with wire [status]; returns the outcome for follow-up reads. */
fun TurnOutput.assertStatus(name: String, status: String): com.bydmate.app.assistant.core.TurnToolOutcome {
    val outcome = outcomeNamed(name)
    assertEquals("$name status (args=${outcome.argumentsJson}, result=${outcome.resultJson})", status, outcome.status)
    return outcome
}

/** Asserts the gate traced a decision containing [verdictPart] (AV-04). */
fun TurnOutput.assertGate(verdictPart: String) {
    val found = trace.safetyDecisions.any {
        it.kind == SafetyDecisionKind.GATE && it.decision.contains(verdictPart)
    }
    assertTrue("expected gate decision '$verdictPart', got ${trace.safetyDecisions}", found)
}

/** Asserts the memory guard traced a decision (AV-09). */
fun TurnOutput.assertGuardTraced() {
    val found = trace.safetyDecisions.any { it.kind == SafetyDecisionKind.GUARD }
    assertTrue("expected a guard decision, got ${trace.safetyDecisions}", found)
}

/** Show surfaces requested this turn, in request order. */
fun TurnOutput.shows(): List<SurfaceRequest.Show> = surfaces.filterIsInstance<SurfaceRequest.Show>()

/** The single entity card shown this turn, or null. */
fun TurnOutput.entityCard(): EntityCard? = shows().mapNotNull { it.card as? EntityCard }.firstOrNull()

/** The list card shown this turn, or null. */
fun TurnOutput.listCard(): ListCard? = shows().mapNotNull { it.card as? ListCard }.firstOrNull()

/** True when any shown card came from the default-card policy. */
fun TurnOutput.usedDefaultCard(): Boolean = shows().any { it.isDefault }

/**
 * Stage stand-in for a needs-confirmation turn (AV-04): marks each staged proposal shown, as
 * the Stage does when the confirmation card becomes visible. The gate itself records the
 * CONFIRM_CARD presentation inside `markShown` (production contract), so this helper records
 * nothing extra. Golden engine tests call this between the question turn and the "yes" turn.
 */
fun GoldenFixture.markProposalsShown(output: TurnOutput) {
    val conversation = store.current() ?: return
    output.confirmationProposals.forEach { proposal ->
        conversation.gate.markShown(proposal.action, proposal.target)
    }
}

/** Reads the first `ref` value out of a tool result JSON (matches carry refs in order). */
fun refIn(resultJson: String): String? = Regex(""""ref"\s*:\s*"([^"]+)"""").find(resultJson)?.groupValues?.get(1)

/** All match refs of a `multiple` result JSON, in result order. */
fun matchRefs(resultJson: String): List<String> =
    Regex(""""ref"\s*:\s*"([^"]+)"""").findAll(resultJson).map { it.groupValues[1] }.toList()

/**
 * History validity (AV-07, mirroring `HistoryValidityTest`): every committed assistant message
 * with tool calls is followed by exactly one tool result per call, in call order, with no
 * orphan tool results.
 */
fun GoldenFixture.assertHistoryValid(label: String) {
    val history = store.current()!!.history
    val matched = mutableSetOf<Int>()
    for ((index, message) in history.withIndex()) {
        if (message !is LlmMessage.Assistant || message.toolCalls.isEmpty()) continue
        val following = history.drop(index + 1).take(message.toolCalls.size)
        assertEquals("$label: assistant at $index call count", message.toolCalls.size, following.count { it is LlmMessage.Tool })
        assertEquals(
            "$label: tool results after index $index in call order",
            message.toolCalls.map { it.id },
            following.filterIsInstance<LlmMessage.Tool>().map { it.toolCallId },
        )
        assertTrue(
            "$label: stray tool result after index $index",
            history.getOrNull(index + 1 + message.toolCalls.size) !is LlmMessage.Tool,
        )
        for (offset in message.toolCalls.indices) matched += index + 1 + offset
    }
    history.forEachIndexed { index, message ->
        if (message is LlmMessage.Tool) assertTrue("$label: orphan tool result at $index", index in matched)
    }
}

/** Asserts no Cyrillic (U+0400-U+04FF, written as escapes) reaches model-facing text. */
fun assertNoCyrillic(label: String, text: String) {
    val cyrillic = Regex("[\u0400-\u04FF]")
    assertTrue("$label contains Cyrillic: $text", !cyrillic.containsMatchIn(text))
}

