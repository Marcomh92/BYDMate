package com.bydmate.app.assistant.services

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.MessageCard
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.RunnerFixture
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliverer
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeDeliveryResult
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.SystemTurnDeliverer
import com.bydmate.app.assistant.ports.MessageAnswerPort
import com.bydmate.app.assistant.stage.CardSurface
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.FakePhoneTimeSource
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.assistant.testkit.fakeTool
import com.bydmate.app.assistant.voice.AssistantVoiceBridge
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.phonelink.PhoneMediaResult
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceRecording
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import javax.inject.Provider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Before

/** Speech queue whose audio the test plays by hand; it also takes recordings. */
class ReadOutHandle(private val listener: SpeechEventListener, private val playsRecordings: Boolean) :
    SpeechQueueHandle {
    private val items: MutableList<Any> = Collections.synchronizedList(mutableListOf())
    var superseded = false

    override fun enqueue(text: String): Boolean = !superseded && items.add(text)

    override fun enqueueRecording(recording: VoiceRecording): Boolean =
        !superseded && playsRecordings && items.add(recording)

    override fun endMessage() {
        items.add(END)
    }

    override fun finish() = Unit

    fun spokenTexts(): List<String> = items.toList().filterIsInstance<String>().filter { it != END }

    fun recordings(): List<VoiceRecording> = items.toList().filterIsInstance<VoiceRecording>()

    /** Texts and recordings in the order they would be heard. */
    fun heard(): List<Any> = items.toList().filter { it != END }

    fun fireStart(index: Int = 0) = listener.onMessageAudioStart(index)

    fun fireDrained() = listener.onDrained()

    private companion object {
        const val END = "\u0000END"
    }
}

class ReadOutSpeech : StageSpeech {
    var enabled = true
    var playsRecordings = true
    var stopCalls = 0
    val handles: MutableList<ReadOutHandle> = Collections.synchronizedList(mutableListOf())

    override fun start(listener: SpeechEventListener): SpeechQueueHandle? {
        if (!enabled) return null
        handles.lastOrNull()?.superseded = true
        return ReadOutHandle(listener, playsRecordings).also { handles += it }
    }

    override fun stop() {
        stopCalls++
    }

    fun lastHandle(): ReadOutHandle = handles.last()

    fun allTexts(): List<String> = handles.toList().flatMap { it.spokenTexts() }
}

/**
 * The real [MessagesService], Stage, [InitiativeEngine] and [SystemTurnDeliverer] on virtual time.
 * The hold rules, their durations and the question windows are the production ones; only the
 * voice session, the call state and the gear are switches of the test. [post] and the other
 * inputs let the engine tick once, so an idle assistant takes the next step at once; audio ends
 * only when the test says so ([finishSpeaking]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class MessagesServiceHarness {

    private val testScheduler = TestCoroutineScheduler()

    /** Exceptions that reached the service scope without being handled: a crash on the car. */
    protected val crashes: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    protected var scope = newScope()
        private set

    private fun newScope() = CoroutineScope(
        SupervisorJob() + UnconfinedTestDispatcher(testScheduler) +
            CoroutineExceptionHandler { _: CoroutineContext, error: Throwable -> crashes += error },
    )
    protected val postedFlow = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 64)
    protected val removedFlow = MutableSharedFlow<PhoneMessagesRemoved>(extraBufferCapacity = 64)
    protected val activeFlow = MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 64)

    protected val readyFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    // --- The phone as the catch-up sees it ---

    /** Threads whose notification still shows on the phone: what `messages.active` answers from. */
    protected val phoneShows: MutableList<PhoneMessageThread> = Collections.synchronizedList(mutableListOf())

    /** The `max_age_min` of each `messages.active` request of the service. */
    protected val activeRequests: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    protected var phoneAnswers = true
    protected var carOff = false
    protected lateinit var mutes: MessageMutes

    protected val specs: MutableList<StripSpec> = Collections.synchronizedList(mutableListOf())
    protected val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val eventOrigins: MutableList<ContentOrigin> = Collections.synchronizedList(mutableListOf())
    protected val markReadCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val mediaCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected val hiddenRefs: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Items the engine handed to the deliverer, in order. */
    protected val delivered: MutableList<Initiative> = Collections.synchronizedList(mutableListOf())

    /** How the phone answers `messages.media`. */
    protected var mediaAnswer: suspend (String) -> PhoneMediaResult = { PhoneMediaResult.NotFound }

    /** True while every SYSTEM turn of the engine fails. */
    protected var failTurns = false

    // --- What holds the assistant ---
    protected var sessionOpen = false
    protected var callActive = false
    protected var reverse = false

    /** A turn of the driver runs without a voice session (card tap, typed). */
    protected var turnRunning = false
    protected var withdrawnQuestions = 0

    /** Runs when the engine reads its clock, before it takes its own lock. */
    @Volatile
    protected var onEngineClock: (() -> Unit)? = null

    /** Runs when the engine samples its hold inputs, on the sampling thread. */
    @Volatile
    protected var onHoldInputs: (() -> Unit)? = null

    protected var wallNow: Long = BASE_MS
    private val mono = FakeClock(startMs = 0L)
    private val stageScheduler = VirtualStageScheduler(mono)
    protected lateinit var prefs: FakeSharedPreferences
    protected lateinit var settings: AssistantSettings
    protected lateinit var speech: ReadOutSpeech
    protected lateinit var cards: FakeCardSurface
    protected val cardUpdates: MutableList<MessageCard> = Collections.synchronizedList(mutableListOf())
    protected lateinit var transcript: RecordingTranscript
    protected val recordedReplies: MutableList<String> = Collections.synchronizedList(mutableListOf())
    protected lateinit var stage: Stage
    protected lateinit var contentGate: LinkContentGate
    protected lateinit var notifier: Notifier
    protected lateinit var assistant: RunnerFixture
    protected val llm = ScriptedLlm()
    protected lateinit var initiatives: InitiativeEngine
    protected lateinit var service: MessagesService
    private var answers: MessageAnswerPort? = null

    @Before
    fun setUp() {
        // Spoken output is off by default; the read-outs and questions need it on.
        prefs = FakeSharedPreferences().seed(SettingsRepository.KEY_TTS_ENABLED, true)
        settings = AssistantSettings(prefs).also { it.setVoiceLanguage(VoiceLanguage.EN) }
        boot()
    }

    /** BYDMate restarts: everything is built anew over the same preferences and the same phone. */
    protected fun restart() {
        scope.cancel()
        scope = newScope()
        answers = null
        boot()
    }

    private fun boot() {
        speech = ReadOutSpeech()
        cards = FakeCardSurface()
        transcript = RecordingTranscript()
        val surface = object : CardSurface by cards {
            override fun updateCard(card: CardSpec) {
                (card as? MessageCard)?.let { cardUpdates += it }
            }
        }
        stage = Stage(
            settings = settings,
            speech = speech,
            cardSurface = surface,
            scheduler = stageScheduler,
            transcript = transcript,
            clock = mono::nowMs,
            wallClock = { wallNow },
            // The hook the session transcript records turn replies through; [transcript] is the screen.
            onReplyDisplayed = { recordedReplies += it },
        )
        contentGate = LinkContentGate(scope) { wallNow }
        initiatives = newInitiativeEngine()
        service = newService()
        service.start()
    }

    private fun newInitiativeEngine(): InitiativeEngine {
        assistant = RunnerFixture(tools = listOf(fakeTool("noop")), llm = llm)
        val turns = mockk<AssistantEngine> {
            coEvery { startTurn(any()) } coAnswers {
                if (failTurns) {
                    TurnOutput.failed(TurnOrigin.SYSTEM, AssistantFailure.INTERNAL_ERROR)
                } else {
                    assistant.engine.startTurn(firstArg<TurnInput>())
                }
            }
        }
        val bridge = mockk<AssistantVoiceBridge>(relaxed = true) {
            every { isTurnRunning } answers { turnRunning }
        }
        val real = SystemTurnDeliverer(turns, stage, voiceBridge = bridge)
        val deliverer = object : InitiativeDeliverer {
            override suspend fun deliver(
                initiative: Initiative,
                trace: TurnTrace,
                options: InitiativeDeliveryOptions,
            ): InitiativeDeliveryResult {
                delivered += initiative
                return real.deliver(initiative, trace, options)
            }

            override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) =
                real.showHeldCard(initiative, trace)

            override fun attachHoldCheck(check: (Initiative) -> String?) = real.attachHoldCheck(check)
        }
        return InitiativeEngine(
            deliverer = deliverer,
            clock = {
                onEngineClock?.invoke()
                wallNow
            },
            elapsedClock = mono::nowMs,
            holdInputs = {
                onHoldInputs?.invoke()
                val card = stage.visibleCard()?.kind
                InitiativeHoldInputs(
                    voiceSessionActive = sessionOpen || stage.isSpeaking() || stage.isListeningWindowOpen() ||
                        real.isDriverTurnRunning,
                    callActive = callActive,
                    reverseGear = reverse,
                    listOrConfirmationVisible = card == VisibleCardKind.LIST || card == VisibleCardKind.CONFIRMATION,
                )
            },
        )
    }

    private fun newService(): MessagesService {
        val linkMessages = mockk<LinkMessagesSource> {
            every { posted } returns postedFlow
            every { removed } returns removedFlow
            every { activeThreads } returns activeFlow
            every { sessionReady } returns readyFlow
            coEvery { active(any()) } answers {
                val maxAgeMin = firstArg<Int>()
                activeRequests += maxAgeMin
                if (!phoneAnswers) {
                    LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
                } else {
                    // LP.9: a thread counts by its newest message and comes with all it shows.
                    val oldest = wallNow - maxAgeMin * 60_000L
                    LinkResult.Ok(phoneShows.toList().filter { thread -> thread.messages.any { it.tsMs >= oldest } })
                }
            }
            coEvery { markRead(any()) } answers {
                markReadCalls += firstArg<String>()
                LinkResult.Ok(Unit)
            }
            coEvery { media(any()) } coAnswers {
                mediaCalls += firstArg<String>()
                mediaAnswer(firstArg())
            }
        }
        notifier = mockk {
            every { show(any()) } answers { specs += firstArg<StripSpec>() }
            every { hideMessageRef(any()) } answers { hiddenRefs += firstArg<String>() }
            every { hideMessageStrips() } returns Unit
            every { isCarOff() } answers { carOff }
            // No chime by default, so that the offer question follows the strip at once.
            every { willChime(any()) } returns false
        }
        val events = mockk<AssistantEngine> {
            every { recordSurfaceEvent(any()) } answers {
                this@MessagesServiceHarness.events += firstArg<ConversationEvent>().text
                eventOrigins += firstArg<ConversationEvent>().origin
            }
        }
        val phoneTime = FakePhoneTimeSource({ wallNow }, { java.time.ZoneId.systemDefault() })
        // With a clock, as the app provides it.
        mutes = MessageMutes(settings, phoneTime, scope)
        return MessagesService(
            settings = settings,
            linkMessages = linkMessages,
            notifier = notifier,
            stage = stage,
            contentGate = contentGate,
            engine = Provider { events },
            initiatives = Provider { initiatives },
            scope = scope,
            phoneTime = phoneTime,
            mutes = mutes,
            registerAnswers = { answers = it },
            // As the voice bridge does it: stop the question and close its window.
            withdrawQuestion = {
                withdrawnQuestions++
                stage.interrupt()
            },
            elapsedMs = mono::nowMs,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    // --- Time and audio ---

    /** Moves all clocks on in ticks of 500 ms, the engine's tick interval. */
    protected fun advance(ms: Long) {
        var left = ms
        while (left > 0L) {
            val step = minOf(TICK_MS, left)
            left -= step
            mono.advance(step)
            wallNow += step
            stageScheduler.runDue()
            testScheduler.advanceTimeBy(step)
            testScheduler.runCurrent()
            tick()
        }
    }

    protected fun tick() {
        runBlocking { initiatives.tick() }
    }

    /** Time passes with nothing happening (deep sleep): the clocks jump, then a minute ticks by. */
    protected fun sleep(ms: Long) {
        mono.advance(ms)
        wallNow += ms
        advance(MUTE_RECHECK_MS)
    }

    /** Past every hold tail (voice 2 s, call 3 s), several ticks. */
    protected fun settle() = advance(SETTLE_MS)

    /** Plays the running speech to its end; false when nothing speaks. */
    protected fun finishSpeaking(): Boolean {
        if (!stage.isSpeaking()) return false
        val handle = speech.lastHandle()
        handle.heard().indices.forEach(handle::fireStart)
        handle.fireDrained()
        return true
    }

    /** Lets the speech end and the assistant become free again. */
    protected fun finishAndSettle() {
        finishSpeaking()
        settle()
    }

    /** Ends speech and waits out the question window until the assistant has nothing left to do. */
    protected fun runToIdle() {
        repeat(IDLE_ROUNDS) {
            finishSpeaking()
            advance(IDLE_ROUND_MS)
        }
    }

    protected fun fireDrained() {
        finishSpeaking()
    }

    // --- The driver ---

    /**
     * Says yes, no or (null) something else, as the voice bridge handles it. Returns true when
     * the queue took it as the answer to its question.
     */
    protected fun answer(isYes: Boolean?): Boolean {
        val apply = answers?.claimAnswer(isYes) ?: return false
        stage.interrupt()
        apply()
        if (isYes == false) stage.interrupt()
        tick()
        return true
    }

    /** The bridge took a yes; running the result carries it out, so a test can act in between. */
    protected fun claimYes(): (() -> Unit)? = answers?.claimAnswer(true)

    /** The driver speaks over the running speech: the bridge stops it as a barge-in. */
    protected fun bargeIn() {
        val port = answers
        if (port == null) stage.interrupt() else port.duringBargeIn { stage.interrupt() }
    }

    protected fun answersRegistered(): Boolean = answers != null

    // --- The phone ---

    @Suppress("LongParameterList") // test factory
    protected fun thread(
        threadId: String = "th1",
        sender: String? = "Anna",
        app: String = "whatsapp",
        appLabel: String = "WhatsApp",
        group: Boolean = false,
        title: String = "",
        messages: List<PhoneMessage>,
        canReply: Boolean = true,
        canMarkRead: Boolean = false,
        number: String? = null,
    ): PhoneMessageThread = PhoneMessageThread(
        threadId = threadId,
        app = app,
        appLabel = appLabel,
        group = group,
        title = title,
        messages = messages,
        canReply = canReply,
        canMarkRead = canMarkRead,
        sender = sender?.let { PhoneMessageSender(name = it, number = number) },
    )

    protected fun msg(
        text: String,
        from: String = "Anna",
        tsMs: Long = BASE_MS - 60_000L,
        truncated: Boolean = false,
        media: PhoneMedia? = null,
    ): PhoneMessage = PhoneMessage(tsMs = tsMs, from = from, text = text, truncated = truncated, media = media)

    protected fun voiceMsg(mediaId: String = "a1", tsMs: Long = BASE_MS - 60_000L): PhoneMessage =
        msg("\uD83C\uDFA4 Voice message", tsMs = tsMs, media = PhoneMedia(mediaId, PhoneMediaKind.AUDIO))

    protected fun recording(): PhoneMediaResult.Content =
        PhoneMediaResult.Content(byteArrayOf(1, 2, 3), "audio/ogg", PhoneMediaKind.AUDIO)

    protected fun post(thread: PhoneMessageThread) {
        check(postedFlow.tryEmit(thread)) { "posted buffer full" }
        tick()
    }

    protected fun connect(vararg threads: PhoneMessageThread) {
        check(activeFlow.tryEmit(threads.toList())) { "active buffer full" }
        tick()
    }

    protected fun removeOnPhone(threadId: String, reason: PhoneRemovedReason) {
        check(removedFlow.tryEmit(PhoneMessagesRemoved(threadId, reason))) { "removed buffer full" }
        tick()
    }

    /** A session's first exchange passed its backlog step. */
    protected fun sessionReady() {
        check(readyFlow.tryEmit(Unit)) { "ready buffer full" }
        tick()
    }

    /** A new message: it shows on the phone and is pushed to the car. */
    protected fun arrive(thread: PhoneMessageThread) {
        val earlier = phoneShows.firstOrNull { it.threadId == thread.threadId }?.messages.orEmpty()
        phoneShows.removeAll { it.threadId == thread.threadId }
        phoneShows += thread.copy(messages = earlier + thread.messages)
        post(thread)
    }

    /** The driver picks a duration on the strip [spec]. */
    protected fun muteOnStrip(spec: StripSpec, scope: MuteScope, duration: MuteDuration) {
        checkNotNull(spec.onMute) { "the strip has no mute control" }.invoke(scope, duration)
        tick()
    }

    // --- What happened ---

    protected fun listed() = service.list(EntityStore(), turnId = 1L)

    protected fun awaitListed(count: Int = 1) {
        check(listed().size == count) { "expected $count listed chats, got ${listed()}" }
    }

    protected fun chat(sender: String) = listed().single { it.sender == sender }

    protected fun spokenText(): String = speech.allTexts().joinToString(" ")

    protected fun timesSpoken(phrase: String): Int = spokenText().split(phrase).size - 1

    protected fun messageCardShown(): Boolean = stage.visibleCard()?.kind == VisibleCardKind.MESSAGE

    protected fun shownMessageCards(): List<MessageCard> = cards.shownCards.filterIsInstance<MessageCard>()

    protected fun pendingIds(): List<String> = initiatives.pendingSnapshot().map { it.id }

    /** Events about messages, without the notes on the app's own questions. */
    protected fun messageEvents(): List<String> = events.toList().filterNot { it.startsWith(NOTE_PREFIX) }

    protected companion object {
        const val BASE_MS: Long = 1_785_000_000_000L
        const val TICK_MS = 500L
        const val SETTLE_MS = 3_500L
        const val MUTE_RECHECK_MS = 61_000L
        const val HOUR_MS = 3_600_000L
        const val IDLE_ROUND_MS = 10_000L
        const val IDLE_ROUNDS = 8
        const val NOTE_PREFIX = "the app asked"
        const val REPLY = "Reply?"
        const val OFFER_ANNA = "Message from Anna. Shall I read it?"
    }
}
