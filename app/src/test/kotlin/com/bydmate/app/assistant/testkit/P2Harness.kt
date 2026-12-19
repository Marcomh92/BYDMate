package com.bydmate.app.assistant.testkit

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.CardActionRunner
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextAssembler
import com.bydmate.app.assistant.core.Conversation
import com.bydmate.app.assistant.core.ConversationStore
import com.bydmate.app.assistant.core.EarlierTodayStore
import com.bydmate.app.assistant.core.LiveContextProvider
import com.bydmate.app.assistant.core.Powertrain
import com.bydmate.app.assistant.core.TurnRunner
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.fakes.realTools
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageScheduler
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.stage.StageTimer
import com.bydmate.app.assistant.stage.TranscriptSink
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.assistant.voice.CardAnchor
import com.bydmate.app.assistant.voice.CardAnchorSink
import com.bydmate.app.assistant.voice.VoiceSessionPort
import com.bydmate.app.assistant.voice.VoicePick
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared P2 wire for the Stage/bridge/card tests (P2-T1): a real [RunnerFixture] engine and
 * store, a real [Stage] on a virtual scheduler, the real [AssistantVoiceBridge] and
 * [CardActionRunner], and fakes at every port (speech, card surface, transcript, listening,
 * dialer, voice session). Bridge and runner run on an Unconfined scope so turns complete
 * eagerly; timers stay virtual and advance only through [advance].
 */
class VirtualStageScheduler(private val clock: FakeClock) : StageScheduler {
    private class Task(val dueAtMs: Long, val sequence: Long, val run: () -> Unit) {
        val cancelled = AtomicBoolean(false)
    }

    private val tasks = ArrayList<Task>()
    private var sequence = 0L

    override fun schedule(delayMs: Long, task: () -> Unit): StageTimer {
        val entry = Task(clock.nowMs() + delayMs, sequence++, task)
        synchronized(tasks) { tasks += entry }
        return StageTimer { entry.cancelled.set(true) }
    }

    fun advance(deltaMs: Long) {
        clock.advance(deltaMs)
        runDue()
    }

    fun runDue() {
        while (true) {
            val due = synchronized(tasks) {
                tasks.filter { !it.cancelled.get() && it.dueAtMs <= clock.nowMs() }
                    .minWithOrNull(compareBy<Task> { it.dueAtMs }.thenBy { it.sequence })
                    ?.also { tasks.remove(it) }
            } ?: return
            due.run()
        }
    }
}

/** Fake [SpeechQueueHandle] whose audio timeline the test fires manually. */
class FakeStageHandle(private val listener: SpeechEventListener) : SpeechQueueHandle {
    val messages: MutableList<String> = ArrayList()
    var finished: Boolean = false
        private set
    var superseded: Boolean = false

    override fun enqueue(text: String): Boolean {
        if (superseded) return false
        messages += text
        return true
    }

    override fun endMessage() {
        messages += END_MARKER
    }

    override fun finish() {
        finished = true
    }

    fun fireStart(index: Int) = listener.onMessageAudioStart(index)

    fun fireEnd(index: Int) = listener.onMessageAudioEnd(index)

    fun fireDrained() = listener.onDrained()

    fun spokenTexts(): List<String> = messages.filter { it != END_MARKER }

    companion object {
        const val END_MARKER = "\u0000END"
    }
}

/** Fake [StageSpeech]: every started queue is captured for manual timeline driving. */
class FakeStageSpeech : StageSpeech {
    var enabled: Boolean = true
    var stopCalls: Int = 0
    val handles: MutableList<FakeStageHandle> = ArrayList()

    override fun start(listener: SpeechEventListener): SpeechQueueHandle? {
        if (!enabled) return null
        handles.lastOrNull()?.superseded = true
        val handle = FakeStageHandle(listener)
        handles += handle
        return handle
    }

    override fun stop() {
        stopCalls++
    }

    fun lastHandle(): FakeStageHandle = handles.last()

    fun allTexts(): List<String> = handles.flatMap { it.spokenTexts() }
}

/** Fake [CardSurface] recording every show, countdown update and hide in order. */
class FakeCardSurface : CardSurface {
    val shownCards: MutableList<CardSpec> = ArrayList()
    val shown: MutableList<Pair<String, CardCountdown>> = ArrayList()
    val hidden: MutableList<Pair<String, CardHideReason>> = ArrayList()
    val countdowns: MutableList<Pair<String, CardCountdown>> = ArrayList()

    override fun showCard(card: CardSpec, countdown: CardCountdown) {
        shownCards += card
        shown += card.id to countdown
    }

    override fun updateCountdown(cardId: String, countdown: CardCountdown) {
        countdowns += cardId to countdown
    }

    override fun hideCard(cardId: String, reason: CardHideReason) {
        hidden += cardId to reason
    }
}

/** Recording [TranscriptSink]. */
class RecordingTranscript : TranscriptSink {
    val userLines: MutableList<String> = ArrayList()
    val replyLines: MutableList<String> = ArrayList()

    override fun onUserLine(text: String) {
        userLines += text
    }

    override fun onReplyLine(text: String) {
        replyLines += text
    }
}

/** Recording [ListeningOutputSink]: every Stage listening output, in order. */
class RecordingListening : ListeningOutputSink {
    val outputs: MutableList<ListeningOutput> = ArrayList()

    override fun onListeningOutput(output: ListeningOutput) {
        outputs += output
    }
}

/** Recording [CallDialer]: every dial request the Stage asks for, in order. */
class RecordingDialer : CallDialer {
    val requests: MutableList<com.bydmate.app.assistant.capabilities.DialRequest> = ArrayList()

    override fun dial(request: com.bydmate.app.assistant.capabilities.DialRequest) {
        requests += request
    }
}

/** Fake [VoiceSessionPort]: flows the test emits into, outputs recorded. */
class FakeVoiceSessionPort : VoiceSessionPort {
    override val utterances = MutableSharedFlow<String>(extraBufferCapacity = 64)
    override val picks = MutableSharedFlow<VoicePick>(extraBufferCapacity = 64)
    override val sessionEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val bargeIns = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val driverSpeaking = MutableStateFlow(false)
    override val cardAnchor = MutableStateFlow<CardAnchor?>(null)

    val listeningOutputs: MutableList<ListeningOutput> = ArrayList()
    var tapIgnoredCount: Int = 0

    override fun applyListening(output: ListeningOutput) {
        listeningOutputs += output
    }

    override fun onTapIgnored() {
        tapIgnoredCount++
    }

    fun say(text: String) {
        check(utterances.tryEmit(text)) { "utterance buffer full" }
    }

    fun pick(pick: VoicePick) {
        check(picks.tryEmit(pick)) { "pick buffer full" }
    }

    fun bargeIn() {
        check(bargeIns.tryEmit(Unit)) { "barge-in buffer full" }
    }

    fun endSession() {
        check(sessionEnded.tryEmit(Unit)) { "session-end buffer full" }
    }
}

@Suppress("TooManyFunctions", "LongParameterList") // one wiring per collaborator plus small test helpers
class P2Harness(
    val ports: FakePorts = FakePorts(),
    val llm: ScriptedLlm = ScriptedLlm(),
    navigateTool: Tool? = null,
) {
    // The [RunnerFixture] binds a FakeScreen as the store's ScreenState; the P2 wire needs the
    // real Stage there so Stage-queued event lines (session end, call failure, interruption)
    // reach the conversation exactly as in production. The wiring mirrors RunnerFixture with
    // the Stage in the screen slot; the bridge reference is late-bound for the observer.
    val mono = FakeClock(startMs = 0L)
    val wall = FakeClock(startMs = WALL_EPOCH_MS)
    private val prefs = FakeSharedPreferences()
    val settings: AssistantSettings = AssistantSettings(prefs)
    val scheduler = VirtualStageScheduler(mono)
    val speech = FakeStageSpeech()
    val surface = FakeCardSurface()
    val transcript = RecordingTranscript()
    val dialerRequests: MutableList<com.bydmate.app.assistant.capabilities.DialRequest> = ArrayList()
    val anchors: MutableList<CardAnchor?> = ArrayList()
    val port = FakeVoiceSessionPort()
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private var bridgeRef: AssistantVoiceBridge? = null

    val stage: Stage = Stage(
        settings = settings,
        speech = speech,
        cardSurface = surface,
        scheduler = scheduler,
        transcript = transcript,
        listeningOutput = object : ListeningOutputSink {
            override fun onListeningOutput(output: ListeningOutput) {
                bridgeRef?.applyListening(output)
            }
        },
        callDialer = CallDialer { request -> dialerRequests += request },
        onSurfaceEvent = { event -> bridgeRef?.onSurfaceEvent(event) },
        liveContext = LiveContextProvider.Empty,
        clock = mono::nowMs,
        wallClock = wall::nowMs,
    )

    private val assembler = ContextAssembler(
        settings = settings,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        screenState = stage,
        powertrainProvider = { Powertrain.ELECTRIC },
        carPassportProvider = { "" },
        wallClock = { wall.nowMs() },
        timeZone = UTC,
    )

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = stage,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
    )

    private val tools: List<Tool> = if (navigateTool == null) {
        realTools(ports)
    } else {
        realTools(ports).filterNot { it.name == "navigate" } + navigateTool
    }
    val registry = TestToolRegistry.build(tools)
    val executor = TestToolRegistry.executor(registry, clock = mono)
    val turnRunner = TurnRunner(
        store = store,
        assembler = assembler,
        llm = llm,
        registry = registry,
        executor = executor,
        settings = settings,
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
    )
    val engine = AssistantEngine(turnRunner)

    val bridge: AssistantVoiceBridge = AssistantVoiceBridge(
        engine = engine,
        stage = stage,
        store = store,
        confirmationCards = ConfirmationCardFactory(),
        settings = settings,
        anchorSink = CardAnchorSink { anchor -> anchors += anchor },
        scope = scope,
    )

    val runner: CardActionRunner = CardActionRunner(
        bridge = bridge,
        engine = engine,
        stage = stage,
        store = store,
        toolExecutor = executor,
        settings = settings,
        dialer = ports.dialer,
        scope = scope,
    )

    init {
        bridgeRef = bridge
        settings.setVoiceLanguage(VoiceLanguage.EN)
    }

    /** The live conversation, created through the store exactly like a first turn would. */
    fun conversation(): Conversation = store.acquire(mono.nowMs())

    fun seedContact(
        name: String,
        numbers: List<Entity.ContactNumber>,
    ): EntityRef {
        val store = conversation().entityStore
        val ref = store.allocate(EntityKind.CONTACT)
        store.put(
            Entity.Contact(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "test", backend = "fake", turnId = 0L),
                name = name,
                numbers = numbers,
            ),
        )
        return ref
    }

    fun seedPlace(
        name: String,
        phone: String?,
        lat: Double = 52.374,
        lon: Double = 4.899,
    ): EntityRef {
        val store = conversation().entityStore
        val ref = store.allocate(EntityKind.PLACE)
        store.put(
            Entity.Place(
                ref = ref,
                level = EntityLevel.DETAIL,
                provenance = Provenance(tool = "test", backend = "fake", turnId = 0L),
                name = name,
                lat = lat,
                lon = lon,
                phone = phone,
            ),
        )
        return ref
    }

    /** Advances both clocks and fires every due virtual Stage timer. */
    fun advance(deltaMs: Long) {
        mono.advance(deltaMs)
        wall.advance(deltaMs)
        scheduler.runDue()
    }

    /** All text of the recorded LLM requests joined, for substring assertions. */
    fun requestText(): String = llm.requests.joinToString("\n") { recorded ->
        recorded.messages.joinToString("\n") { it.toString() }
    }

    fun lastRequestText(): String =
        llm.lastRequest().messages.joinToString("\n") { it.toString() }

    fun close() {
        scope.cancel()
    }

    companion object {
        const val WALL_EPOCH_MS: Long = RunnerFixture.WALL_EPOCH_MS
        val UTC: java.util.TimeZone = RunnerFixture.UTC

        /** Polls a real-thread condition (the Unconfined scope settles eagerly, turns may not). */
        fun awaitTrue(deadlineMs: Long = 15_000, pollMs: Long = 20L, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + deadlineMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return
                Thread.sleep(pollMs)
            }
            assertTrue("condition not met within ${deadlineMs}ms", condition())
        }
    }
}
