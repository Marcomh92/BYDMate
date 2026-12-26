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
import com.bydmate.app.assistant.core.SessionTranscriptRecorder
import com.bydmate.app.assistant.core.SessionTranscriptStore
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
import com.bydmate.app.assistant.safety.WriteRunner
import dagger.Lazy
import com.bydmate.app.assistant.stage.CallDialer
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.CardSurfaceEvent
import com.bydmate.app.assistant.stage.ListeningOutput
import com.bydmate.app.assistant.stage.ListeningOutputSink
import com.bydmate.app.assistant.stage.ReplyPresentation
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageScheduler
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.stage.StageTimer
import com.bydmate.app.assistant.stage.TranscriptSink
import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.assistant.voice.VoiceSessionPort
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import java.util.concurrent.Executor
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

/**
 * Fake [CardSurface] recording every show, countdown update and hide in order.
 *
 * [showResult] models the A6 surface contract: when false, [showCard] refuses on the calling
 * thread (no anchor, no room, or no overlay permission in production) and the attempt is
 * recorded only in [showAttempts] — nothing joins [shownCards]/[shown], so the Stage must
 * report the card dropped (`NOT_SHOWN`), never shown. When true the default is the
 * production main-thread path: the card is recorded shown and `Attached` fires synchronously
 * inside [showCard], preserving every pre-callback test.
 *
 * [deferAttach] models a posted (off-main) show instead: [showCard] accepts and returns true
 * but nothing is shown and no event fires until the test drives [fireAttached] or
 * [fireAttachFailed] for that card id. [fireDismissed] is valid only while a card is attached
 * and not yet hidden. A show callback stays live until [hideCard] for its card id or an
 * attach failure/dismissal releases it (mirroring `CardWindow`); firing an event for a card
 * with no live callback is a no-op. Every delivered event is recorded in [firedEvents].
 *
 * The `redeliver*` hooks deliberately diverge from that tidy model: production `hideCard`
 * cannot cancel a show already posted to the main thread, so a late `Attached`/`AttachFailed`
 * can reach the Stage after its candidate was superseded, expired or closed, and a repeated
 * `Dismissed` can reach it after the card hid. The redelivery hooks invoke the callback
 * captured at `showCard` time without touching pending/shown state, so Stage tests exercise
 * the Stage's own stale-token guards instead of this fake's bookkeeping.
 */
class FakeCardSurface : CardSurface {
    var showResult: Boolean = true

    /** Accepted shows wait for [fireAttached]/[fireAttachFailed] instead of attaching inline. */
    var deferAttach: Boolean = false

    val showAttempts: MutableList<CardSpec> = ArrayList()
    val shownCards: MutableList<CardSpec> = ArrayList()
    val shown: MutableList<Pair<String, CardCountdown>> = ArrayList()
    val hidden: MutableList<Pair<String, CardHideReason>> = ArrayList()
    val countdowns: MutableList<Pair<String, CardCountdown>> = ArrayList()

    /** Every surface event this fake delivered to a show callback, in order. */
    val firedEvents: MutableList<CardSurfaceEvent> = ArrayList()

    private val pendingShows: MutableMap<String, Pair<CardSpec, CardCountdown>> = HashMap()
    private val liveCallbacks: MutableMap<String, (CardSurfaceEvent) -> Unit> = HashMap()

    /** Every accepted show's callback, never cleared; the target of the `redeliver*` hooks. */
    private val capturedCallbacks: MutableMap<String, (CardSurfaceEvent) -> Unit> = HashMap()

    override fun showCard(card: CardSpec, countdown: CardCountdown, onEvent: (CardSurfaceEvent) -> Unit): Boolean {
        showAttempts += card
        if (!showResult) return false
        liveCallbacks[card.id] = onEvent
        capturedCallbacks[card.id] = onEvent
        if (deferAttach) {
            pendingShows[card.id] = card to countdown
        } else {
            markAttached(card, countdown)
            fire(CardSurfaceEvent.Attached(card.id))
        }
        return true
    }

    /** Completes a deferred show: the card joins the shown recordings and `Attached` fires. */
    fun fireAttached(cardId: String) {
        val (card, countdown) = pendingShows.remove(cardId) ?: return
        markAttached(card, countdown)
        fire(CardSurfaceEvent.Attached(cardId))
    }

    /** Fails a deferred show: the card never becomes visible and `AttachFailed` fires. */
    fun fireAttachFailed(cardId: String) {
        if (pendingShows.remove(cardId) == null) return
        val callback = liveCallbacks.remove(cardId) ?: return
        val event = CardSurfaceEvent.AttachFailed(cardId)
        firedEvents += event
        callback(event)
    }

    /**
     * Delivers a late `Attached` to the callback captured at show time, as a posted
     * production show can after the Stage already dropped the candidate. Shown/pending
     * recordings are untouched: only the Stage's stale-token guard can keep it inert.
     */
    fun redeliverAttached(cardId: String) = redeliver(CardSurfaceEvent.Attached(cardId))

    /** Delivers a late `AttachFailed`; see [redeliverAttached]. */
    fun redeliverAttachFailed(cardId: String) = redeliver(CardSurfaceEvent.AttachFailed(cardId))

    /** Delivers a repeated `Dismissed`; see [redeliverAttached]. */
    fun redeliverDismissed(cardId: String) = redeliver(CardSurfaceEvent.Dismissed(cardId))

    private fun redeliver(event: CardSurfaceEvent) {
        val callback = capturedCallbacks[event.cardId] ?: return
        firedEvents += event
        callback(event)
    }

    /**
     * Destroys a still-visible attached card (anchor geometry with no room): the callback is
     * released before `Dismissed` fires, mirroring `CardWindow.onAnchor`. No-op for a
     * card that never attached or was already hidden.
     */
    fun fireDismissed(cardId: String) {
        if (pendingShows.containsKey(cardId)) return
        val callback = liveCallbacks.remove(cardId) ?: return
        val event = CardSurfaceEvent.Dismissed(cardId)
        firedEvents += event
        callback(event)
    }

    override fun updateCountdown(cardId: String, countdown: CardCountdown) {
        countdowns += cardId to countdown
    }

    override fun hideCard(cardId: String, reason: CardHideReason) {
        hidden += cardId to reason
        // Hiding a card releases its show callback and drops any unattached pending show of
        // it, so a late fire* for that id stays inert; other cards are untouched.
        liveCallbacks.remove(cardId)
        pendingShows.remove(cardId)
    }

    private fun markAttached(card: CardSpec, countdown: CardCountdown) {
        shownCards += card
        shown += card.id to countdown
    }

    private fun fire(event: CardSurfaceEvent) {
        firedEvents += event
        liveCallbacks[event.cardId]?.invoke(event)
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
    override val sessionEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val bargeIns = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val localUtterances = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
    override val driverSpeaking = MutableStateFlow(false)

    val listeningOutputs: MutableList<ListeningOutput> = ArrayList()
    var tapIgnoredCount: Int = 0

    /** Tests flip this to model a closed voice session; [openSession] success reopens it. */
    var sessionOpen: Boolean = true

    override val isSessionOpen: Boolean
        get() = sessionOpen

    /** Result [openSession] reports when no [openSessionHook] is set. */
    var openSessionResult: Boolean = true

    /** Every [openSession] attempt as (mode, windowMs), in order. */
    val openSessionCalls: MutableList<Pair<com.bydmate.app.assistant.stage.ListeningMode, Long>> = ArrayList()

    /**
     * Optional reentrant hook replacing the default [openSession] outcome: lets a test deliver a
     * newer listening output from inside the open attempt (the bridge's async-open race).
     */
    var openSessionHook: ((com.bydmate.app.assistant.stage.ListeningMode, Long) -> Boolean)? = null

    override fun openSession(
        mode: com.bydmate.app.assistant.stage.ListeningMode,
        windowMs: Long,
    ): com.bydmate.app.assistant.voice.SessionOpenResult {
        openSessionCalls += mode to windowMs
        openSessionHook?.let { hook ->
            return if (hook(mode, windowMs)) {
                com.bydmate.app.assistant.voice.SessionOpenResult.OPENED
            } else {
                com.bydmate.app.assistant.voice.SessionOpenResult.REFUSED
            }
        }
        if (openSessionResult) sessionOpen = true
        return if (openSessionResult) {
            com.bydmate.app.assistant.voice.SessionOpenResult.OPENED
        } else {
            com.bydmate.app.assistant.voice.SessionOpenResult.REFUSED
        }
    }

    override fun applyListening(output: ListeningOutput) {
        listeningOutputs += output
    }

    override fun onTapIgnored() {
        tapIgnoredCount++
    }

    /** The seat the next utterances are reported from. */
    var speaker: com.bydmate.app.voice.SpeakerSeat? = null

    override fun utteranceSpeaker(): com.bydmate.app.voice.SpeakerSeat? = speaker

    fun say(text: String) {
        check(utterances.tryEmit(text)) { "utterance buffer full" }
    }

    fun bargeIn() {
        check(bargeIns.tryEmit(Unit)) { "barge-in buffer full" }
    }

    fun endSession() {
        check(sessionEnded.tryEmit(Unit)) { "session-end buffer full" }
    }

    fun emitLocalUtterance() {
        check(localUtterances.tryEmit(Unit)) { "local-utterance buffer full" }
    }
}

@Suppress("TooManyFunctions", "LongParameterList") // one wiring per collaborator plus small test helpers
class P2Harness(
    val ports: FakePorts = FakePorts(),
    val llm: ScriptedLlm = ScriptedLlm(),
    navigateTool: Tool? = null,
    /**
     * Persisted capability snapshot frozen into every new conversation ([ConversationStore]
     * resolves it once per session) and pushed into the tool registry at session start and up
     * front, mirroring the production wiring in `AssistantV3GoldenFixture`/`EvalHarness`
     * (paired phone: calendar, messages and link calls available). Tests that need an
     * unavailable capability pass a snapshot here or call [updateCapabilities].
     */
    var capabilities: CapabilityAvailability = CapabilityAvailability(
        calendar = true,
        messages = true,
        linkCalls = true,
    ),
    /** Tools that take the place of the real tool of the same name (scripted outcomes). */
    replacedTools: List<Tool> = emptyList(),
) {
    // The [RunnerFixture] binds a FakeScreen as the store's ScreenState; the P2 wire needs the
    // real Stage there so Stage-queued event lines (session end, call failure, interruption)
    // reach the conversation exactly as in production. The wiring mirrors RunnerFixture with
    // the Stage in the screen slot; the bridge reference is late-bound for the observer.
    val mono = FakeClock(startMs = 0L)
    val wall = FakeClock(startMs = WALL_EPOCH_MS)
    private val prefs = FakeSharedPreferences()

    /** The preferences behind [settings] and the earlier-today store, for persistence scans. */
    val voicePrefs: FakeSharedPreferences get() = prefs

    // The one settings instance for the whole wire (production has a single AssistantSettings):
    // Stage, assembler, store, bridge, turn runner and card runner below all read this instance,
    // and [realToolsWired] passes it into the tool set, so the proposal handlers behind `confirm`
    // speak in the language this harness sets (e.g. `dutch()`), never a second default instance.
    val settings: AssistantSettings = AssistantSettings(prefs)
    val scheduler = VirtualStageScheduler(mono)
    val speech = FakeStageSpeech()
    val surface = FakeCardSurface()
    val transcript = RecordingTranscript()
    val dialerRequests: MutableList<com.bydmate.app.assistant.capabilities.DialRequest> = ArrayList()
    val replyPresentations: MutableList<ReplyPresentation> = ArrayList()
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
        onReplyPresented = { event ->
            replyPresentations += event
            bridgeRef?.onReplyPresented(event)
        },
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
        phoneTime = FakePhoneTimeSource.of(wall, UTC),
    )

    // In-memory persisted session transcript (no file): the real recorder wired into the
    // store and the turn runner exactly as production wires them, so tests can assert what
    // the persisted transcript holds (e.g. the phone-content omission marker) separately
    // from the overlay [RecordingTranscript] sink above.
    val transcriptStore: SessionTranscriptStore =
        SessionTranscriptStore(file = null, executor = Executor { it.run() })
    val transcriptRecorder: SessionTranscriptRecorder =
        SessionTranscriptRecorder(transcriptStore, clock = { wall.nowMs() })

    private var conversationCounter = 0
    val store: ConversationStore = ConversationStore(
        settings = settings,
        screenState = stage,
        assembler = assembler,
        earlierToday = EarlierTodayStore(prefs, clock = { wall.nowMs() }, timeZone = UTC),
        clock = mono::nowMs,
        wallClock = { wall.nowMs() },
        idGenerator = { "conv-${++conversationCounter}" },
        // Production session wiring (AV-08/AV-22): the frozen snapshot feeds both System[0]'s
        // capability lines and the registry's offered set. Without it the store resolves the
        // empty no-phone snapshot, so calendar/messages/call tools and proposals are refused
        // as unavailable even though the fakes behind them are ready.
        resolveCapabilities = { capabilities },
        onSessionStart = { registry.updateAvailability(it) },
        transcript = transcriptRecorder,
    )

    // Late-bound collaborators for the WriteRunner inside the v3 tool set (D-6): the same
    // runner instance serves `confirm` and confirmation-card taps, as in production.
    private lateinit var writeEngine: AssistantEngine
    private lateinit var writeBridge: AssistantVoiceBridge
    lateinit var writeRunner: WriteRunner
        private set

    private fun realToolsWired(): List<Tool> = realTools(
        ports,
        settings = settings,
        stage = stage,
        engineLazy = Lazy { writeEngine },
        bridgeLazy = Lazy { writeBridge },
        writeScope = scope,
        writeIo = Dispatchers.Unconfined,
        onWriteRunner = { writeRunner = it },
    )

    private val replacements: List<Tool> = replacedTools + listOfNotNull(navigateTool)
    private val tools: List<Tool> =
        realToolsWired().filterNot { real -> replacements.any { it.name == real.name } } + replacements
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
        transcript = transcriptRecorder,
        // Production wiring: a tool closes the card on the Stage while it runs.
        visibleCardCloser = stage,
    )
    val engine = AssistantEngine(turnRunner)

    val bridge: AssistantVoiceBridge = AssistantVoiceBridge(
        engine = engine,
        stage = stage,
        store = store,
        confirmationCards = ConfirmationCardFactory(),
        settings = settings,
        scope = scope,
    ).also {
        writeEngine = engine
        writeBridge = it
    }

    val runner: CardActionRunner = CardActionRunner(
        bridge = bridge,
        engine = engine,
        stage = stage,
        store = store,
        toolExecutor = executor,
        settings = settings,
        dialer = ports.dialer,
        writeRunner = writeRunner,
        scope = scope,
    )

    init {
        bridgeRef = bridge
        settings.setVoiceLanguage(VoiceLanguage.EN)
        // Up-front snapshot so direct executor calls (which bypass the store's session start)
        // see the same availability a first turn would freeze.
        registry.updateAvailability(capabilities)
    }

    /**
     * Replaces the persisted capability snapshot: new conversations freeze [snapshot] and the
     * registry's offered set refreshes immediately. For tests modelling an unavailable
     * capability (no paired phone, a capability switched off).
     */
    fun updateCapabilities(snapshot: CapabilityAvailability) {
        capabilities = snapshot
        registry.updateAvailability(snapshot)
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
