package com.bydmate.app.assistant.golden

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.eval.EvalV3State
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeDeliveryOptions
import com.bydmate.app.assistant.initiative.InitiativeDeliveryResult
import com.bydmate.app.assistant.initiative.InitiativeDeliverer
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeHoldInputs
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.llm.LlmMessage
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.services.MessagesService
import com.bydmate.app.assistant.stage.SpeechEventListener
import com.bydmate.app.assistant.stage.SpeechQueueHandle
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.stage.StageSpeech
import com.bydmate.app.assistant.testkit.FakeCardSurface
import com.bydmate.app.assistant.testkit.FakeCarSignals
import com.bydmate.app.assistant.testkit.FakeClock
import com.bydmate.app.assistant.testkit.RecordingTranscript
import com.bydmate.app.assistant.testkit.ScriptedLlm
import com.bydmate.app.assistant.testkit.VirtualStageScheduler
import com.bydmate.app.phonelink.LinkContactsSource
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkFailure
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.LinkSmsSource
import com.bydmate.app.phonelink.LinkStatus
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.phonelink.PhoneSendStatus
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/**
 * Envelope of one invented phone thread for [GoldenMessagesHarness.thread]: identity, sender
 * and routing hints. Defaults mirror the usual one-to-one WhatsApp chat with Anna.
 */
data class GoldenThreadSpec(
    val threadId: String = "th1",
    val sender: String? = "Anna",
    val app: String = "whatsapp",
    val appLabel: String = "WhatsApp",
    val group: Boolean = false,
    val title: String = "",
    val canReply: Boolean = true,
)

/**
 * P14-U3D phone-side harness for the golden message scenarios that run on a real
 * [MessagesService] (S46–S54, S69, S72–S74, S76–S78 in `GoldenMessagesTest`/`GoldenSafetyTest`):
 * the real service over a real Stage (recording speech/transcript doubles from the shared
 * testkit) and a recording link fake backed by the shared [EvalV3State] knobs
 * (`linkConnected`, `linkRoutes`, `linkContacts`, `replyOutcomes`). The link fake records
 * writes the way the invented phone would: a fresh `messages.reply` lands once, an
 * `outcome_unknown` timeout still lands on the phone (the response was lost), and a replayed
 * success (`replayed=true`, S74) lands nothing new. S55 runs on the bare fixture, S56–S57 on
 * the Robolectric announcer fixture in `GoldenIncomingCallTest`, and S58/S75 on
 * [GoldenInitiativeHoldHarness] below.
 *
 * The service runs on an unconfined scope like the P11 harness, so a posted thread is ingested
 * synchronously on the emitting thread; callers poll `listed()` as a safety net. Its events go
 * to the fixture's real [AssistantEngine], so the next engine turn carries them in `<events>`.
 */
class GoldenMessagesHarness(
    settings: AssistantSettings,
    private val state: EvalV3State,
    wallClock: () -> Long,
    engineProvider: Provider<AssistantEngine>,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    phoneContent: com.bydmate.app.assistant.core.PhoneContentAccess? = null,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val postedFlow = MutableSharedFlow<PhoneMessageThread>(extraBufferCapacity = 64)
    val removedFlow = MutableSharedFlow<PhoneMessagesRemoved>(extraBufferCapacity = 64)
    val activeFlow = MutableSharedFlow<List<PhoneMessageThread>>(extraBufferCapacity = 64)

    val specs = mutableListOf<StripSpec>()
    val submitted = mutableListOf<Initiative>()

    /** Every `messages.routes` request as (name, numbers), so S50 can pin the phone-side match inputs. */
    val routesRequests = mutableListOf<Pair<String?, List<String>?>>()

    /** Phone-side landed replies, including one whose response timed out (S74: exactly one). */
    val sentMessages = mutableListOf<Triple<String, String, String>>()

    /** Every `messages.reply` attempt's opKey, in order (S74 retry reuses the same key). */
    val replyAttempts = mutableListOf<String>()

    val speech = RecordingReadOutSpeech()
    val transcript = RecordingTranscript()
    private val stageMono = FakeClock(startMs = 0L)
    val stage: Stage = Stage(
        settings = settings,
        speech = speech,
        cardSurface = FakeCardSurface(),
        scheduler = VirtualStageScheduler(stageMono),
        transcript = transcript,
        clock = stageMono::nowMs,
        wallClock = wallClock,
    )

    val linkMessages: LinkMessagesSource = mockk {
        every { posted } returns postedFlow
        every { removed } returns removedFlow
        every { activeThreads } returns activeFlow
        every { sessionReady } returns MutableSharedFlow<Unit>()
        coEvery { markRead(any()) } answers { LinkResult.Ok(Unit) }
        coEvery { routes(any(), any()) } answers {
            routesRequests += firstArg<String?>() to secondArg<List<String>?>()
            if (state.linkConnected) {
                LinkResult.Ok(state.linkRoutes)
            } else {
                LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
            }
        }
        coEvery { reply(any(), any(), any()) } answers {
            val opKey = firstArg<String>()
            val threadId = secondArg<String>()
            val text = thirdArg<String>()
            replyAttempts += opKey
            when {
                !state.linkConnected -> LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
                state.replyOutcomes.isNotEmpty() -> {
                    val outcome = state.replyOutcomes.removeFirst()
                    when (outcome) {
                        is LinkResult.Ok -> {
                            if (!outcome.replayed) {
                                sentMessages += Triple(opKey, threadId, text)
                            }
                            outcome
                        }
                        is LinkResult.Err -> {
                            // outcome_unknown: the phone landed the reply but the response was
                            // lost, so the phone-side truth holds one sent message (S74).
                            if (outcome.failure.status == LinkStatus.OUTCOME_UNKNOWN) {
                                sentMessages += Triple(opKey, threadId, text)
                            }
                            outcome
                        }
                    }
                }
                else -> {
                    sentMessages += Triple(opKey, threadId, text)
                    LinkResult.Ok(PhoneSendStatus.SENT)
                }
            }
        }
    }

    val linkSms: LinkSmsSource = mockk {
        coEvery { send(any(), any(), any()) } answers {
            if (state.linkConnected) {
                state.smsSends += Triple(firstArg<String>(), secondArg<String>(), thirdArg<String>())
                LinkResult.Ok(PhoneSendStatus.SENT)
            } else {
                LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
            }
        }
    }

    val linkContacts: LinkContactsSource = mockk {
        coEvery { lookupByName(any(), any()) } answers {
            if (!state.linkConnected) {
                LinkResult.Err(LinkFailure(LinkStatus.PHONE_UNAVAILABLE))
            } else {
                val query = firstArg<String>().lowercase()
                val token = query.split(Regex("\\s+")).firstOrNull().orEmpty()
                LinkResult.Ok(state.linkContacts.filter { token.isEmpty() || token in it.name.lowercase() })
            }
        }
        every { rememberedContact(any()) } returns null
    }

    private val notifier: Notifier = mockk {
        every { show(any()) } answers { specs += firstArg<StripSpec>() }
    }

    /** Submitted items the engine would time: the queue's strips, questions and read-outs. */
    private val dueActions = mutableListOf<Initiative>()

    private val initiatives: InitiativeEngine = mockk {
        every { submit(any()) } answers {
            val item = firstArg<Initiative>()
            submitted += item
            if (item.action != null) dueActions += item
            true
        }
        every { cancel(any(), any()) } answers {
            val id = firstArg<String>()
            dueActions.removeAll { it.id == id }
        }
        every { pendingSnapshot() } answers { submitted.toList() }
        every { currentHoldReason(any()) } returns null
        every { isBeQuiet() } returns false
    }

    /** The engine of an idle car: runs what the message queue has waiting. */
    private fun deliverDue() {
        while (dueActions.isNotEmpty()) {
            val item = dueActions.removeAt(0)
            if (item.isStillValid?.invoke() != false) item.action?.invoke()
        }
    }

    val service: MessagesService = MessagesService(
        settings = settings,
        linkMessages = linkMessages,
        notifier = notifier,
        stage = stage,
        contentGate = LinkContentGate(scope, wallClock),
        engine = engineProvider,
        initiatives = Provider { initiatives },
        scope = scope,
        phoneTime = com.bydmate.app.assistant.testkit.FakePhoneTimeSource(wallClock, { zone }),
        phoneContent = phoneContent,
    )

    fun thread(
        spec: GoldenThreadSpec = GoldenThreadSpec(),
        messages: List<PhoneMessage>,
    ): PhoneMessageThread = PhoneMessageThread(
        threadId = spec.threadId,
        app = spec.app,
        appLabel = spec.appLabel,
        group = spec.group,
        title = spec.title,
        messages = messages,
        canReply = spec.canReply,
        canMarkRead = true,
        sender = spec.sender?.let { PhoneMessageSender(name = it) },
    )

    fun msg(text: String, from: String = "Anna", tsMs: Long): PhoneMessage =
        PhoneMessage(tsMs = tsMs, from = from, text = text)

    fun post(thread: PhoneMessageThread) {
        check(postedFlow.tryEmit(thread)) { "posted buffer full" }
        deliverDue()
    }

    fun postActive(threads: List<PhoneMessageThread>) {
        check(activeFlow.tryEmit(threads)) { "active buffer full" }
        deliverDue()
    }

    fun emitRemoved(threadId: String, reason: PhoneRemovedReason) {
        check(removedFlow.tryEmit(PhoneMessagesRemoved(threadId, reason))) { "removed buffer full" }
        deliverDue()
    }

    fun listed() = service.list(EntityStore(), turnId = 1L)

    fun spokenText(): String = speech.heard.joinToString(" ")
}

/**
 * [StageSpeech] double recording the local-voice flag of every read-out start (the seam the
 * online TTS backend hangs off: `startReadOut(local=true)` never reaches it, S53) plus every
 * heard text. Like a real sink it drives the installed [SpeechEventListener]: the first
 * `enqueue` of a message fires `onMessageAudioStart`, `endMessage`/`finish` fire
 * `onMessageAudioEnd`, and `finish` fires `onDrained` — the path on which the Stage writes the
 * displayed placeholder (never the spoken text) to the transcript (AV-18, S46). Callbacks run
 * synchronously on the enqueueing thread, which the Stage contract allows (its lock is
 * reentrant and the listener takes only that lock). `enabled=false` makes the Stage unable to
 * speak, like TTS off.
 */
class RecordingReadOutSpeech : StageSpeech {
    var enabled: Boolean = true
    val localFlags: MutableList<Boolean> = mutableListOf()
    val heard: MutableList<String> = mutableListOf()

    /** What went to a queue that was not forced to the local voice. */
    val heardOnline: MutableList<String> = mutableListOf()

    override fun start(listener: SpeechEventListener): SpeechQueueHandle? {
        if (!enabled) return null
        localFlags += false
        return handle(listener, local = false)
    }

    override fun startReadOut(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle? {
        if (!enabled) return null
        localFlags += local
        return handle(listener, local)
    }

    override fun stop() = Unit

    private fun handle(listener: SpeechEventListener, local: Boolean): SpeechQueueHandle = object : SpeechQueueHandle {
        private var currentId = 0
        private var started = false

        override fun enqueue(text: String): Boolean {
            heard += text
            if (!local) heardOnline += text
            if (!started) {
                started = true
                listener.onMessageAudioStart(currentId)
            }
            return true
        }

        override fun endMessage() {
            if (started) {
                listener.onMessageAudioEnd(currentId)
                currentId++
                started = false
            }
        }

        override fun finish() {
            if (started) {
                listener.onMessageAudioEnd(currentId)
                started = false
            }
            listener.onDrained()
        }
    }
}

/** Every string the scripted model was sent, flattened — the request-log privacy seam (S53). */
fun llmRequestText(llm: ScriptedLlm): String = llm.requests.joinToString("\n") { recorded ->
    recorded.messages.joinToString("\n") { message ->
        when (message) {
            is LlmMessage.User -> message.content
            is LlmMessage.Assistant -> message.content.orEmpty() + " " + message.toolCalls.joinToString(" ") { it.arguments }
            is LlmMessage.Tool -> message.content
            is LlmMessage.System -> message.content
        }
    }
}

/**
 * Burns [count] confirmed time-reminder proposals (x1, x2, ...) so a later proposal lands on
 * the plan's ref (x3 in S46/S69/S74, x5 in S80). Each burn is the full ask → yes → confirm
 * round trip through the real tools; the proposal ref is read back from the tool result.
 */
suspend fun AssistantV3GoldenFixture.burnReminderProposals(count: Int) {
    repeat(count) { index ->
        val minute = 17 + index
        llm.enqueue {
            toolCall(
                "reminders",
                """{"action":"create","text":"burn reminder $index","at":"2026-12-18T${minute}:00"}""",
            )
        }
        llm.enqueueText("Remind you at five to call mom?")
        val asked = runner.run(TurnInput.voice("Remind me at five to call mom"))
        val proposal = JSONObject(asked.assertStatus("reminders", "needs_confirmation").resultJson)
            .getString("proposal")
        markProposalsShown(asked)
        // D-5: finish the staged question at the burn instant, mirroring production
        // AssistantVoiceBridge.finishPendingQuestions (onQuestionPresented via markShown,
        // then onQuestionFinished at speech drain), so the voice confirm below opens its
        // answer window instead of refusing not_presented and costing an extra round.
        store.current()?.gate?.registry?.onQuestionFinished(proposal, mono.nowMs())
        llm.enqueue { toolCall("confirm", """{"proposal":"$proposal"}""") }
        val confirmed = runner.run(TurnInput.voice("yes"))
        confirmed.assertStatus("confirm", "done")
    }
}

/**
 * A real [InitiativeEngine] on a controllable clock with a recording deliverer, for the
 * call-hold golden scenarios (S58/S75): held times are driven by mutating [holds] and [now],
 * delivery is observed through [delivered]/[heldCards] and engine `tick()` results.
 */
class GoldenInitiativeHoldHarness(startMs: Long) {
    var now: Long = startMs
    var holds = InitiativeHoldInputs()
    val signals = FakeCarSignals().apply { powered(startMs) }
    val delivered = mutableListOf<Pair<Initiative, InitiativeDeliveryOptions>>()
    val heldCards = mutableListOf<String>()
    val trace = TurnTrace(ActionOrigin.SYSTEM) { now }

    private val deliverer = object : InitiativeDeliverer {
        override suspend fun deliver(
            initiative: Initiative,
            trace: TurnTrace,
            options: InitiativeDeliveryOptions,
        ): InitiativeDeliveryResult {
            delivered += initiative to options
            return InitiativeDeliveryResult(delivered = true)
        }

        override suspend fun showHeldCard(initiative: Initiative, trace: TurnTrace) {
            heldCards += initiative.id
        }
    }

    val engine: InitiativeEngine = InitiativeEngine(
        deliverer = deliverer,
        trace = trace,
        clock = { now },
        maxPerDrive = { 10 },
        gapMs = { 0L },
        speakRemindersWhenQuiet = { true },
        featureEnabled = { true },
        holdInputs = { holds },
        signals = signals,
    )

    fun reminder(id: String, text: String, createdAtMs: Long = now): Initiative = Initiative(
        id = id,
        kind = InitiativeKind.REMINDER,
        text = text,
        createdAtMs = createdAtMs,
        card = InfoCard(id = "card-$id", title = "Reminder"),
    )

    /**
     * The shared S58/S75 script: submit the reminder, hold it silently through a 10-minute
     * active call (card shown once, never dropped), then clear the call and tick once so the
     * caller measures only the 3 s post-call tail. Assumes the caller already sent the drive
     * `Start` signal. Returns the submitted initiative.
     */
    suspend fun runTenMinuteCallHold(id: String, text: String): Initiative {
        val reminder = reminder(id, text)
        engine.submit(reminder)

        holds = InitiativeHoldInputs(callActive = true)
        assertNull(engine.tick())
        assertEquals(listOf(id), heldCards)
        assertTrue(delivered.isEmpty())
        assertTrue(
            "a held P1 reminder is never dropped",
            engine.pendingSnapshot().map { it.id }.contains(id),
        )

        now += 600_000L
        assertNull(engine.tick())
        assertEquals(listOf(id), heldCards)
        assertTrue(delivered.isEmpty())

        // Call ended: the first tick arms the 3 s tail; delivery is the caller's to measure.
        holds = InitiativeHoldInputs()
        assertNull(engine.tick())
        return reminder
    }
}
