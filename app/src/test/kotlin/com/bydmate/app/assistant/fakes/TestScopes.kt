package com.bydmate.app.assistant.fakes

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.CardAttachments
import com.bydmate.app.assistant.cards.CardStager
import com.bydmate.app.assistant.capabilities.CapabilityScope
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.PresentationLog
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.ProposalHandlers
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.safety.TappedCardAction
import com.bydmate.app.assistant.safety.WriteRunner
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.FakeScreen
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.TestToolRegistry
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.voice.SpeakerSeat
import dagger.Lazy
import io.mockk.mockk
import java.util.TimeZone
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * One capability turn's harness state: entity store, presentation log, gate, memory guard
 * and the [CapabilityScope] tools read, sharing one [FakeClock] between gate and log so
 * window assertions are exact. [nextTurn] continues the same conversation one turn later.
 */
@Suppress("LongParameterList") // fixture wiring: shared collaborators with defaults
class ScopeFixture(
    val turnId: Long = 1L,
    val driverSource: String = "",
    val confirmAllCalls: Boolean = false,
    val tappedCard: TappedCardAction? = null,
    val entities: EntityStore = EntityStore(),
    val clock: FakeClock = FakeClock(startMs = DEFAULT_START_MS),
    val presentationLog: PresentationLog = PresentationLog(clock::nowMs),
    val gate: SensitiveActionGate = SensitiveActionGate(presentationLog, clock::nowMs),
    val memoryGuard: MemoryWriteGuard = MemoryWriteGuard(),
    val speaker: SpeakerSeat? = null,
) {
    val scope: CapabilityScope = CapabilityScope(
        turnId = turnId,
        entities = entities,
        gate = gate,
        memoryGuard = memoryGuard,
        driverSource = driverSource,
        confirmAllCalls = confirmAllCalls,
        tappedCard = tappedCard,
        speaker = speaker,
    )

    /** A [ToolContext] carrying this fixture's scope (and optionally a card stager). */
    fun context(
        origin: ToolOrigin = ToolOrigin.VOICE,
        cardsEnabled: Boolean = true,
        stager: CardStager? = null,
    ): ToolContext {
        val attachments = mutableMapOf<String, Any>(
            CapabilityScope.ATTACHMENT_KEY to scope,
            CardAttachments.ENTITIES to entities,
        )
        if (stager != null) attachments[CardAttachments.CARDS] = stager
        return TestToolRegistry.toolContext(
            origin = origin,
            turnId = "turn-$turnId",
            cardsEnabled = cardsEnabled,
            attachments = attachments,
        )
    }

    /** The same conversation one turn later: shared stores, log, gate and guard. */
    fun nextTurn(driverSource: String = this.driverSource): ScopeFixture = ScopeFixture(
        turnId = turnId + 1,
        driverSource = driverSource,
        confirmAllCalls = confirmAllCalls,
        tappedCard = null,
        entities = entities,
        clock = clock,
        presentationLog = presentationLog,
        gate = gate,
        memoryGuard = memoryGuard,
    )

    /** Records [ref] as presented on a card in this fixture's turn. */
    fun presentOnCard(ref: EntityRef) {
        presentationLog.recordCard(ref, turnId)
    }

    /** Records [ref] as picked in this fixture's turn. */
    fun presentByPick(ref: EntityRef) {
        presentationLog.recordPick(ref, turnId)
    }

    companion object {
        const val DEFAULT_START_MS: Long = 1_000_000L
    }
}

/**
 * A full TurnRunner wiring over the shared kit: fake preferences and screen, a
 * [ConversationStore] on two [FakeClock]s, a real [ToolRegistry] over [tools] and a
 * [ScriptedLlm]. Wall time starts at a fixed epoch so `<context time>` is deterministic.
 */
@Suppress("LongParameterList") // fixture wiring: shared collaborators with defaults
class RunnerFixture(
    tools: List<Tool>,
    val llm: ScriptedLlm = ScriptedLlm(),
    val prefs: FakeSharedPreferences = FakeSharedPreferences(),
    val screen: FakeScreen = FakeScreen(),
    val mono: FakeClock = FakeClock(startMs = 0L),
    val wall: FakeClock = FakeClock(startMs = WALL_EPOCH_MS),
    clock: () -> Long = { mono.nowMs() },
) {
    val settings: AssistantSettings = AssistantSettings(prefs)
    val assembler: ContextAssembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        screenState = screen,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        phoneTime = FakePhoneTimeSource.of(wall, UTC),
    )

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = screen,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        clock = clock,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
    )
    val registry: com.bydmate.app.assistant.tools.ToolRegistry = TestToolRegistry.build(tools)
    val executor: com.bydmate.app.assistant.tools.ToolExecutor =
        TestToolRegistry.executor(registry, clock = mono)
    val runner: TurnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = executor,
        settings = settings,
        clock = clock,
        wallClock = { wall.nowMs() },
    )
    val engine: AssistantEngine = AssistantEngine(runner)

    /** Advances both time bases together, as a passing wall-clock interval does. */
    fun advanceAll(deltaMs: Long) {
        mono.advance(deltaMs)
        wall.advance(deltaMs)
    }

    companion object {
        const val WALL_EPOCH_MS: Long = 1_785_000_000_000L
        val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    }
}

/**
 * A real [WriteRunner] over test [handlers] (D-6): confirmed writes run in their own job on
 * [scope]/[io] exactly as production, while the engine, bridge and stage collaborators default
 * to relaxed sinks unless the harness supplies its real ones. With the default unconfined
 * scope and dispatcher a handler settles synchronously inside `await`, so tool tests stay
 * deterministic; pass a test scope/dispatcher to observe the pending path.
 */
@Suppress("LongParameterList") // fixture wiring: shared collaborators with defaults
fun fakeWriteRunner(
    handlers: ProposalHandlers,
    settings: AssistantSettings = AssistantSettings(FakeSharedPreferences()),
    stage: Stage = mockk(relaxed = true),
    engine: Lazy<AssistantEngine> = Lazy { mockk(relaxed = true) },
    bridge: Lazy<AssistantVoiceBridge> = Lazy { mockk(relaxed = true) },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    io: CoroutineDispatcher = Dispatchers.Unconfined,
): WriteRunner = WriteRunner(
    handlers = handlers,
    stage = stage,
    engine = engine,
    bridge = bridge,
    settings = settings,
    scope = scope,
    io = io,
)
