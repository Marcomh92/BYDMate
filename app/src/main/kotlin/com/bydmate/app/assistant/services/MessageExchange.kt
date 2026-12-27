package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.VisibleCardKind
import com.bydmate.app.assistant.initiative.HoldReason
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativePriority
import com.bydmate.app.assistant.ports.MessageAnswerPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.ui.assistant.strip.StripText
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Connects [MessageQueue] to the assistant: feeds it what happens and carries out its one next
 * step. [InitiativeEngine] stays the only judge of "busy": a step is submitted to it as one P1
 * item, or started at once only when the driver just asked for it and the engine holds nothing.
 *
 * Thread-safe. Events are applied one at a time under [lock]. Under it the Stage is called, which
 * reaches the voice bridge; the bridge in turn holds its turn lock while it calls the Stage. So
 * that the two can't deadlock, a thread that holds the turn lock never waits for [lock]: Stage
 * callbacks go through [MessageReader.fromStage], which defers them there, and the Stage's
 * window listener only sets flags. The lock is not held while the bridge is asked to interrupt
 * or to close a session.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one driver of one state machine
internal class MessageExchange(
    private val inbox: ExchangeInbox,
    private val settings: AssistantSettings,
    private val stage: Stage,
    private val notifier: Notifier,
    private val engine: Provider<AssistantEngine>,
    private val initiatives: Provider<InitiativeEngine>,
    linkMessages: LinkMessagesSource,
    private val scope: CoroutineScope?,
    private val phoneTime: PhoneTimeSource,
    private val elapsedMs: () -> Long,
    private val registerAnswers: (MessageAnswerPort) -> Unit,
    private val withdrawQuestion: () -> Unit,
) : MessageAnswerPort {

    private val lock = Any()

    @Volatile
    private var isOnBridgeLock: () -> Boolean = { false }
    private val queue = MessageQueue()
    private val phrases = PhraseCatalog()
    private val reader =
        MessageReader(inbox, settings, stage, linkMessages, scope, lock, ::send, { floorChatKey }, ::speakWhenFree, ::canSpeakCue) {
            isOnBridgeLock()
        }

    private val events = ArrayDeque<List<QueueEventFactory>>()
    private var isApplying = false
    @Volatile
    private var current: CurrentStep? = null

    /** Thread ref of the chat that has the floor; read without the lock by the inbox. */
    @Volatile
    var floorChatKey: String? = null
        private set

    /**
     * True from the moment the current step's offer or continue question is spoken until its
     * window closed; a yes or no counts only then. Cleared without the lock by the window.
     */
    @Volatile
    private var isAnswerExpected = false

    /** True from queuing the question until its window closed, also before its first audio. */
    @Volatile
    private var isQuestionOut = false

    /** True while a barge-in stops the question: the driver is answering, the window is not over. */
    @Volatile
    private var isBargingIn = false

    /** The last hold sample; null until one was taken for the current floor. */
    private var wasBusy: Boolean? = null

    /** True while the next read answers something the driver just did and starts at once. */
    private var isReadImmediate = false

    /** Whether the last driver request was heard. */
    private var isRequestHeard = false
    private var clock: Job? = null
    private var isObserving = false
    private var isWired = false

    @Volatile
    private var captureSession: (() -> (() -> Boolean)?)? = null

    /** Closes the session the driver asked for the current read in; null once used or none. */
    private var closeOwnSession: (() -> Boolean)? = null

    private class CurrentStep(val step: QueueStep) {
        var initiativeId: String? = null
        var isDelivered = false
        var isStripGone = false

        /** The queue's own question of this step, once handed to speech. */
        @Volatile
        var question: String? = null

        /** A strip without display time stays on screen when its offer ends. */
        var isStripPersistent = false

        /** True while the offer's question waits for the strip's chime to finish. */
        var isAskPending = false

        /** True while a delivered read waits in the engine for the assistant to be free. */
        var isWaitingToSpeak = false
    }

    // --- Inputs ---

    /**
     * New messages of a chat that the queue may present; all its unplayed ones are offered.
     * A muted chat is left out.
     */
    fun onArrived(chatKey: String) {
        synchronized(lock) {
            val chat = inbox.chat(chatKey)?.takeUnless { it.isMuted } ?: return
            // As one change, so that several new messages don't resubmit the step for each.
            val arrivals = chat.unplayedIds.map { messageId ->
                QueueEventFactory { QueueEvent.MessageArrived(it, chatKey, messageId, chat.canReply, chat.isSilentGroup) }
            }
            sendAll(arrivals)
            reader.onArrived(chatKey)
            updateOfferStrip(chat)
        }
    }

    /** The phone or the inbox dropped [messageIds] of a chat; an empty list means the whole chat. */
    fun onRemoved(chatKey: String, reason: QueueRemovalReason, messageIds: List<String> = emptyList()) {
        synchronized(lock) {
            // Read or answered on the phone before anything of it was heard: don't read it anymore.
            if (reason != QueueRemovalReason.EXPIRED) reader.dropUnheard(chatKey, messageIds)
            // Age pruning removes single messages; the leftover of the others stays.
            if (reason != QueueRemovalReason.EXPIRED || messageIds.isEmpty()) reader.forget(chatKey)
            send { QueueEvent.MessagesRemoved(it, chatKey, reason, messageIds) }
            if (reason == QueueRemovalReason.EXPIRED && messageIds.isEmpty()) reader.discard(chatKey)
        }
    }

    /** The chat was dismissed or fully answered, here or through a tool. */
    fun onDismissed(chatKey: String) {
        synchronized(lock) {
            reader.forget(chatKey)
            send { QueueEvent.DismissTapped(it, chatKey) }
        }
    }

    /**
     * These chats leave the queue without being dismissed, because they were muted (M-1, M-6) or
     * a summary now covers them: an open offer or read-out of theirs ends. Applied as one change,
     * so that none of them is presented in between.
     */
    fun withdraw(chatKeys: List<String>) {
        synchronized(lock) {
            chatKeys.forEach(reader::forget)
            sendAll(chatKeys.map { chatKey -> QueueEventFactory { QueueEvent.DismissTapped(it, chatKey) } })
        }
    }

    /** Content clearing or messages switched off (Q-8). */
    fun onCleared() {
        synchronized(lock) {
            send { QueueEvent.ContentCleared(it) }
            reader.clear()
        }
    }

    /**
     * `messages{read}` in a running turn: the chat takes the floor and is read at once (Q-5).
     * Returns false when nothing of it can be heard.
     */
    fun requestRead(chatKey: String): Boolean = synchronized(lock) {
        val chat = queueChat(chatKey) ?: return false
        isRequestHeard = false
        send { QueueEvent.ReadRequested(it, chat) }
        isRequestHeard
    }

    /**
     * Play on a strip. The queue's own open offer, or its continue question about another chat, is
     * stopped and the tapped chat read at once; anything else the assistant does is not
     * interrupted, the chat waits for it (Q-5).
     */
    fun onPlayTapped(chatKeys: List<String>) {
        val stopsOwnQuestion = synchronized(lock) {
            val asked = current?.takeIf { it.isDelivered }?.step
            val isGivingWay = asked is QueueStep.Offer ||
                asked is QueueStep.AskContinue && asked.chatKey != chatKeys.firstOrNull()
            isGivingWay && isOwnQuestionOpen()
        }
        // Outside the lock: the interrupt takes the voice bridge's turn lock.
        if (stopsOwnQuestion) stage.interruptForMessagePlay()
        synchronized(lock) {
            val chats = chatKeys.mapNotNull(::queueChat)
            if (chats.isEmpty()) return
            isReadImmediate = stopsOwnQuestion
            send { QueueEvent.PlayTapped(it, chats) }
            isReadImmediate = false
        }
    }

    override fun claimAnswer(isYes: Boolean?): (() -> Unit)? = synchronized(lock) {
        val asked = current?.takeIf { isAnswerExpected && it.isDelivered }
        isAnswerExpected = false
        isQuestionOut = false
        if (asked == null || isYes == null || isDialogueCardVisible()) {
            onDriverTurn()
            return null
        }
        return {
            synchronized(lock) {
                isReadImmediate = isYes
                send { QueueEvent.Answered(it, asked.step.token, isYes) }
                isReadImmediate = false
            }
        }
    }

    override fun duringBargeIn(interrupt: () -> Unit) {
        // Not under the lock: the interrupt takes the voice bridge's turn lock.
        isBargingIn = true
        try {
            interrupt()
        } finally {
            isBargingIn = false
        }
        synchronized(lock) { reader.abortFetch(QueueInterruption.BARGE_IN) }
    }

    override fun attachBridgeLock(isHeld: () -> Boolean) {
        isOnBridgeLock = isHeld
    }

    override fun attachSession(captureSession: () -> (() -> Boolean)?) {
        this.captureSession = captureSession
    }

    /**
     * Ends the session the driver asked in, once nothing is spoken there: what is waited for must
     * not be recorded, and the read-out must not wait for the session to run out.
     */
    private fun releaseOwnSession() {
        if (!reader.isAwaitingSpeech || stage.isSpeaking()) return
        val close = closeOwnSession ?: return
        val background = scope
        if (background == null) {
            if (close()) closeOwnSession = null
            return
        }
        // Off the lock: the bridge has its own. Kept while a turn still runs, to try again.
        background.launch {
            if (!close()) return@launch
            synchronized(lock) { if (closeOwnSession === close) closeOwnSession = null }
        }
    }

    /** True while the queue's own question is being spoken or can be answered. */
    private fun isOwnQuestionOpen(): Boolean {
        if (!isQuestionOut || isDialogueCardVisible()) return false
        if (!stage.isSpeaking()) return stage.isListeningWindowOpen()
        // Other speech, such as a call announcement, is not the queue's to stop or wait for.
        return current?.question?.let(stage::isSpeakingPhrase) != false
    }

    /** The driver said something that answers no question of the queue. */
    private fun onDriverTurn() {
        reader.abortFetch(QueueInterruption.BARGE_IN)
        val pending = current?.takeIf { !it.isDelivered }?.step
        if (pending is QueueStep.AskContinue || pending is QueueStep.AskReply) {
            send { QueueEvent.DriverMovedOn(it) }
        }
    }

    // --- Queue ---

    private fun send(event: QueueEventFactory) = sendAll(listOf(event))

    /** Applies [batch] and acts once, on the state after its last event. */
    private fun sendAll(batch: List<QueueEventFactory>) {
        if (batch.isEmpty()) return
        synchronized(lock) {
            events.addLast(batch)
            // A step that reports its outcome while it is being started is applied afterwards.
            if (isApplying) return
            isApplying = true
            try {
                while (events.isNotEmpty()) {
                    queue.handle(policy())
                    val snapshots = events.removeFirst().map { queue.handle(it.at(elapsedMs())) }
                    apply(snapshots.last().copy(effects = snapshots.flatMap { it.effects }))
                }
            } finally {
                isApplying = false
            }
        }
    }

    private fun policy(): QueueEvent.PolicyChanged = QueueEvent.PolicyChanged(
        atMs = elapsedMs(),
        readsAutomatically = settings.messagesAutoRead(),
        asksAloud = settings.messagesOfferAloud(),
        isQuiet = runCatching { initiatives.get().isBeQuiet() }.getOrDefault(false),
    )

    private fun apply(snapshot: QueueSnapshot) {
        snapshot.effects.forEach(::applyEffect)
        val step = snapshot.step
        val previous = current
        if (previous != null && previous.step.token != step?.token) retire(previous, step)
        val floorChanged = snapshot.floorChatKey != floorChatKey
        floorChatKey = snapshot.floorChatKey
        if (floorChanged) reader.releaseCard(floorChatKey)
        if (floorChatKey == null) wasBusy = null else connectAssistant()
        if (floorChanged) inbox.onFloorChanged(floorChatKey)
        armClock(snapshot.nextDueAtMs)
        if (step != null && current?.step?.token != step.token) dispatch(step)
    }

    private fun applyEffect(effect: QueueEffect) {
        reader.forget(effect.chatKey)
        when (effect) {
            is QueueEffect.Dismiss -> inbox.onRefused(effect.chatKey)
            is QueueEffect.MarkPlayed -> {
                inbox.onDeclined(effect.chatKey, effect.messageKeys.toSet())
                inbox.markReadOnPhone(effect.chatKey)
            }
        }
    }

    /** Cancels a step the queue no longer wants and takes its strip and speech away. */
    private fun retire(previous: CurrentStep, next: QueueStep?) {
        // A read-out takes the question's place itself; otherwise nothing would end it.
        val isQuestionLeftOpen = previous.isDelivered && next !is QueueStep.Read && isOwnQuestionOpen()
        if (isQuestionLeftOpen) stopQuestion()
        current = null
        isAnswerExpected = false
        isQuestionOut = false
        previous.initiativeId?.takeIf { !previous.isDelivered || previous.isWaitingToSpeak }?.let(::cancelInitiative)
        when (previous.step) {
            // A following read-out takes over the speech itself; its card must stay.
            is QueueStep.Read -> reader.stop()
            is QueueStep.Offer -> if (previous.isDelivered && !previous.isStripPersistent) {
                runCatching { notifier.hideMessageRef(previous.step.chatKey) }
            }
            is QueueStep.AskContinue, is QueueStep.AskReply -> Unit
        }
    }

    /** Stops the spoken question and closes its window, off the lock: the bridge has its own. */
    private fun stopQuestion() {
        val stop = { runCatching(withdrawQuestion).onFailure { error -> Log.w(TAG, "question stop failed", error) } }
        val background = scope
        if (background == null) stop() else background.launch { stop() }
    }

    private fun cancelInitiative(id: String) {
        runCatching { initiatives.get().cancel(id, REASON_STEP_REPLACED) }
            .onFailure { error -> Log.w(TAG, "queue step cancel failed: ${error.javaClass.simpleName}") }
    }

    private fun armClock(dueAtMs: Long?) {
        clock?.cancel()
        clock = null
        val background = scope ?: return
        if (dueAtMs == null) return
        clock = background.launch {
            delay((dueAtMs - elapsedMs()).coerceAtLeast(0L))
            send { QueueEvent.ClockAdvanced(it) }
        }
    }

    // --- Busy ---

    /** Wired at the first floor, not at construction: both collaborators depend on the inbox. */
    private fun connectAssistant() {
        if (isWired) return
        isWired = true
        runCatching { registerAnswers(this) }
            .onFailure { error -> Log.w(TAG, "answer registration failed: ${error.javaClass.simpleName}") }
        // Called under the Stage lock, so it must not take this class's lock.
        stage.addQuestionWindowClosedListener {
            if (!isBargingIn) {
                isAnswerExpected = false
                isQuestionOut = false
            }
        }
        isObserving = runCatching {
            initiatives.get().setHoldObserver({ floorChatKey != null }, ::onHoldSample)
        }.isSuccess
    }

    private fun onHoldSample(reason: HoldReason?) {
        synchronized(lock) {
            if (floorChatKey == null) return
            if (reason == HoldReason.Call) interruptForCall()
            releaseOwnSession()
            // A read-out that waits counts as busy, so that the stall timeout doesn't end it. So
            // does an open question: the microphone may take longer than the engine's hold.
            val isBusy = reason != null || reader.isAwaitingSpeech || current?.isAskPending == true ||
                isOwnQuestionOpen()
            if (isBusy == wasBusy) return
            wasBusy = isBusy
            if (isBusy) {
                send { QueueEvent.AssistantBusy(it) }
                return
            }
            // A question that a barge-in cut off has no window that could close it.
            if (!stage.isSpeaking() && !stage.isListeningWindowOpen()) {
                isAnswerExpected = false
                isQuestionOut = false
            }
            closeUnansweredOffer()
            send { QueueEvent.AssistantIdle(it) }
        }
    }

    /** A call took over an open question or a recording being fetched (Q-7). */
    private fun interruptForCall() {
        reader.abortFetch(QueueInterruption.CALL)
        val open = current?.takeIf { it.isDelivered && it.step !is QueueStep.Read } ?: return
        send { QueueEvent.StepInterrupted(it, open.step.token, QueueInterruption.CALL) }
    }

    /** An offer is over once its strip and the question window are both gone. */
    private fun closeUnansweredOffer() {
        val offer = current?.takeIf { it.isDelivered && it.isStripGone && it.step is QueueStep.Offer } ?: return
        if (offer.isAskPending) return
        send { QueueEvent.OfferClosed(it, offer.step.token) }
    }

    /** Speech just started: the next free sample is a real end of the exchange. */
    private fun assumeBusy() {
        // Without samples nothing would ever report the assistant idle again.
        if (!isObserving) return
        wasBusy = true
        send { QueueEvent.AssistantBusy(it) }
    }

    private fun isEngineFree(isAskedByDriver: Boolean): Boolean = runCatching {
        val probe = Initiative(
            id = "message-now",
            kind = InitiativeKind.MESSAGE_READING,
            text = "",
            skipsVoiceTail = isAskedByDriver,
        )
        initiatives.get().currentHoldReason(probe) == null
    }.getOrDefault(false)

    /** True when the current step reads what the driver just asked for. */
    private fun isAskedRead(entry: CurrentStep): Boolean =
        (entry.step as? QueueStep.Read)?.let { it.trigger != QueueReadTrigger.AUTOMATIC } == true

    // --- Steps ---

    private fun dispatch(step: QueueStep) {
        val entry = CurrentStep(step)
        current = entry
        when (step) {
            is QueueStep.Offer -> submit(entry, action("offer", entry) { offer(entry, step) })
            is QueueStep.Read -> dispatchRead(entry, step)
            is QueueStep.AskContinue -> {
                val item = action("continue", entry) { askContinue(entry, step) }
                // Part of the running exchange: it doesn't wait out the session of the last answer.
                submit(entry, item.copy(skipsVoiceTail = true))
            }
            is QueueStep.AskReply -> askReply(entry, step)
        }
    }

    private fun dispatchRead(entry: CurrentStep, step: QueueStep.Read) {
        val isNow = when (step.trigger) {
            QueueReadTrigger.DRIVER_REQUEST -> true
            // Strict: right behind a session end its late report would cut the read-out off. The
            // engine item below starts a tick later.
            QueueReadTrigger.PLAY_TAP, QueueReadTrigger.ACCEPTED ->
                isReadImmediate || isEngineFree(isAskedByDriver = false)
            QueueReadTrigger.AUTOMATIC -> false
        }
        if (!isNow) {
            val item = action("read", entry) { read(entry, step) }
            submit(entry, item.copy(skipsVoiceTail = isAskedRead(entry)))
            return
        }
        perform(entry) { read(entry, step) }
    }

    /** An item the engine only times: it runs [block] once nothing holds it back. */
    private fun action(name: String, entry: CurrentStep, block: () -> Unit): Initiative = Initiative(
        id = "message-$name-${entry.step.chatKey}-${entry.step.token}",
        kind = InitiativeKind.MESSAGE_READING,
        text = "",
        priority = InitiativePriority.P1,
        origin = ContentOrigin.PHONE,
        action = { perform(entry, block) },
        isStillValid = { isCurrent(entry) },
        onDropped = { fail(entry) },
        onFailed = { fail(entry) },
    )

    private fun submit(entry: CurrentStep, initiative: Initiative) {
        entry.initiativeId = initiative.id
        val isAccepted = runCatching { initiatives.get().submit(initiative) }.getOrDefault(false)
        if (!isAccepted) fail(entry)
    }

    /** Reports the delivery and runs [block], unless the queue replaced the step meanwhile. */
    private fun perform(entry: CurrentStep, block: () -> Unit) {
        synchronized(lock) {
            if (current !== entry || entry.isDelivered) return
            entry.isDelivered = true
            send { QueueEvent.StepDelivered(it, entry.step.token) }
            if (current === entry) block()
        }
    }

    private fun isCurrent(entry: CurrentStep): Boolean = synchronized(lock) { current === entry }

    /**
     * Runs [block] now when nothing holds speech back, else as an engine item. For a delivered
     * step that has to wait before it speaks.
     */
    private fun speakWhenFree(block: () -> Unit) {
        val entry = current ?: return
        entry.isWaitingToSpeak = false
        releaseOwnSession()
        // Strict, as in dispatchRead: not right behind the end of a session.
        if (isEngineFree(isAskedByDriver = false)) {
            block()
            return
        }
        entry.isWaitingToSpeak = true
        submit(
            entry,
            Initiative(
                id = "message-speak-${entry.step.chatKey}-${entry.step.token}",
                kind = InitiativeKind.MESSAGE_READING,
                text = "",
                priority = InitiativePriority.P1,
                origin = ContentOrigin.PHONE,
                action = {
                    synchronized(lock) {
                        entry.isWaitingToSpeak = false
                        if (current === entry) block()
                    }
                },
                isStillValid = { isCurrent(entry) },
                onDropped = { fail(entry) },
                onFailed = { fail(entry) },
                skipsVoiceTail = isAskedRead(entry),
            ),
        )
    }

    /** The wait cue is skipped when it can't be said right now. */
    private fun canSpeakCue(): Boolean = current?.let { isEngineFree(isAskedRead(it)) } == true

    private fun fail(entry: CurrentStep) {
        synchronized(lock) {
            if (current !== entry) return
            entry.initiativeId?.let(::cancelInitiative)
            send { QueueEvent.StepFailed(it, entry.step.token) }
        }
    }

    private fun read(entry: CurrentStep, step: QueueStep.Read) {
        val chat = inbox.chat(step.chatKey)
        if (chat != null && step.trigger == QueueReadTrigger.AUTOMATIC) showStrip(entry, chat, step.chimes)
        closeOwnSession = captureSession?.takeIf { isAskedRead(entry) }?.invoke()
        val isHeard = reader.start(step)
        releaseOwnSession()
        if (step.trigger == QueueReadTrigger.DRIVER_REQUEST) isRequestHeard = isHeard
        if (isHeard) assumeBusy()
    }

    private fun offer(entry: CurrentStep, step: QueueStep.Offer) {
        val chat = inbox.chat(step.chatKey) ?: return fail(entry)
        // A read-out the driver asked of a muted chat and cut off is not offered again (M-1).
        if (chat.isMuted) return fail(entry)
        val chimes = showStrip(entry, chat, step.chimes)
        // With spoken output off there is no question, so no microphone either: the strip only.
        if (!step.asksAloud || !settings.ttsEnabled()) {
            if (entry.isStripGone) closeUnansweredOffer()
            return
        }
        val background = scope
        if (!chimes || background == null) {
            askOffer(entry, step, chat)
            return
        }
        entry.isAskPending = true
        background.launch {
            delay(CHIME_LEAD_MS)
            synchronized(lock) {
                if (current === entry) speakWhenFree { askOffer(entry, step, chat) }
            }
        }
    }

    private fun askOffer(entry: CurrentStep, step: QueueStep.Offer, chat: ChatSnapshot) {
        entry.isAskPending = false
        val sender = spokenSender(chat)
        // A group title is text others wrote, so the note names the ref instead.
        val whose = if (chat.isGroup) "the group chat" else ContextSanitizer.name(sender)
        ask(
            entry = entry,
            question = phrases.readOffer(settings.voiceLanguage(), sender),
            note = "the app asked whether to read the new message of $whose " +
                "(${step.chatKey}); messages{read} reads it",
            isPhoneContent = true,
        )
    }

    private fun askContinue(entry: CurrentStep, step: QueueStep.AskContinue) {
        // Without speech there is nothing to continue: the card shows the full text.
        if (!settings.ttsEnabled()) return fail(entry)
        val chat = inbox.chat(step.chatKey) ?: return fail(entry)
        val language = settings.voiceLanguage()
        // After another chat was spoken of, the question has to say whose message it means.
        val question = if (step.announcesSender) {
            phrases.continuePromptFrom(language, spokenSender(chat))
        } else {
            phrases.continuePrompt(language)
        }
        ask(
            entry = entry,
            question = question,
            note = "the app asked whether to continue reading ${step.chatKey}; messages{read} continues it",
            isPhoneContent = step.announcesSender,
        )
    }

    private fun spokenSender(chat: ChatSnapshot): String {
        val sender = chat.sender.ifBlank { "?" }
        return if (chat.isGroup) spokenTitle(sender) else sender
    }

    /**
     * Speaks a question of the queue's own; [note] tells a following turn what was asked. A
     * question that can't be spoken leaves no listening window behind.
     */
    private fun ask(entry: CurrentStep, question: String, note: String, isPhoneContent: Boolean) {
        if (isPhoneContent) PhoneContentPolicy.markSensitivePhrase(question)
        // An answer counts from the question's first audio. Runs off the lock, so it only sets a flag.
        val onStarted = { if (current === entry) isAnswerExpected = true }
        entry.question = question
        if (!stage.announceMessagePhrase(question, ListeningHint.QUESTION, onStarted)) {
            stopQuestion()
            return
        }
        runCatching { engine.get().recordSurfaceEvent(ConversationEvent.of(note, phoneTime.phoneNowMs(), ContentOrigin.PHONE)) }
        // Set after the announcement: starting it closes any earlier window, which clears the flag.
        isQuestionOut = true
        assumeBusy()
    }

    /** `Reply?` is a SYSTEM turn, so that the driver's answer is a normal conversation. */
    private fun askReply(entry: CurrentStep, step: QueueStep.AskReply) {
        val chat = inbox.chat(step.chatKey) ?: return fail(entry)
        // Without speech the turn would open the microphone without a question.
        if (!settings.ttsEnabled()) return fail(entry)
        // A chat title is text others wrote, so it stays out of the trusted trigger text.
        val summary = if (chat.isGroup) {
            "The app read the group chat messages aloud and asked whether to reply."
        } else {
            val sender = ContextSanitizer.name(chat.sender.ifBlank { "?" })
            "The app read $sender's new ${chat.appLabel} messages aloud and asked whether to reply."
        }
        val initiative = Initiative(
            id = "message-reply-${step.chatKey}-${step.token}",
            kind = InitiativeKind.MESSAGE_READING,
            text = phrases.replyPrompt(settings.voiceLanguage()),
            triggerText = ContextSanitizer.clean(summary, MAX_TRIGGER_CHARS),
            triggerAttributes = mapOf("ref" to step.chatKey),
            priority = InitiativePriority.P1,
            // Sender and app names only, no message text: phone content that doesn't taint.
            origin = ContentOrigin.PHONE,
            skipsVoiceTail = true,
            isStillValid = { isCurrent(entry) },
            onStarting = {
                if (step.announcesSender) nameReplyQuestion(chat)
                perform(entry) { assumeBusy() }
            },
            onDropped = { fail(entry) },
            onFailed = { fail(entry) },
        )
        submit(entry, initiative)
    }

    /** Has "Reply?" spoken with the chat's name; the history keeps the question without it. */
    private fun nameReplyQuestion(chat: ChatSnapshot) {
        val language = settings.voiceLanguage()
        val named = phrases.replyPromptTo(language, spokenSender(chat))
        PhoneContentPolicy.markSensitivePhrase(named)
        stage.voiceMessageQuestion(phrases.replyPrompt(language), named)
    }

    // --- Strip ---

    /** Shows the strip of [chat]; true when a chime goes with it. */
    private fun showStrip(entry: CurrentStep, chat: ChatSnapshot, chimes: Boolean): Boolean {
        val spec = stripOf(entry, chat).let { it.copy(chime = chimes && it.chime) }
        // No display time: the offer counts as closed at once, not after the stall timeout.
        entry.isStripPersistent = spec.countdownSeconds <= 0
        if (entry.isStripPersistent) entry.isStripGone = true
        inbox.onAnnounced(chat.ref.value, chat.unplayedIds.toSet())
        runCatching { notifier.show(spec) }
            .onFailure { error -> Log.w(TAG, "message strip failed: ${error.javaClass.simpleName}") }
        return runCatching { notifier.willChime(chat.ref.value) }.getOrDefault(false)
    }

    /**
     * A message that joins an open offer restarts its strip, also an expired one: an unanswered
     * offer drops the chat with everything that joined it.
     */
    private fun updateOfferStrip(chat: ChatSnapshot) {
        val entry = current?.takeIf { it.isDelivered && it.step is QueueStep.Offer } ?: return
        if (entry.step.chatKey != chat.ref.value) return
        entry.isStripGone = false
        showStrip(entry, chat, chimes = false)
    }

    private fun stripOf(entry: CurrentStep, chat: ChatSnapshot): StripSpec {
        val chatKey = chat.ref.value
        return StripSpec.message(
            settings = settings,
            sender = chat.sender,
            screenSender = chatKey.takeIf { chat.isGroup },
            app = chat.appLabel,
            count = chat.unplayedIds.size,
            time = inbox.formatTime(chat.messages.maxOfOrNull { it.atMs } ?: 0L),
            ref = chatKey,
            onPlay = ({ onPlayTapped(listOf(chatKey)) }),
            onDismiss = ({ dismissFromStrip(chatKey) }),
            onExpire = ({ onStripGone(entry) }),
            onReplaced = ({ onStripGone(entry) }),
            throttleChime = chat.isGroup,
            messageText = stripTextOf(entry, chat),
            onMute = ({ muteScope, duration -> inbox.onMuteChosen(chatKey, muteScope, duration) }),
        )
    }

    /**
     * The unplayed messages under an offer when text shows on arrival (T-2), newest last; null for
     * any other strip and when no message has text of its own.
     */
    private fun stripTextOf(entry: CurrentStep, chat: ChatSnapshot): StripText? {
        if (entry.step !is QueueStep.Offer) return null
        if (settings.messagesTextDisplay() != MessageTextDisplay.ON_ARRIVAL) return null
        val lines = chat.messages.filter { !it.isPlayed }.mapNotNull { stripLineOf(chat, it) }
        if (lines.isEmpty()) return null
        return StripText(lines.takeLast(MAX_STRIP_LINES).joinToString("\n"))
    }

    private fun stripLineOf(chat: ChatSnapshot, message: ChatMessage): String? {
        val kind = message.media?.kind
        // A recording's text is only the app's placeholder.
        if (kind == PhoneMediaKind.AUDIO) return null
        val text = ContextSanitizer.clean(message.text, MAX_STRIP_LINE_CHARS)
        if (text.isEmpty()) return null
        if (kind == PhoneMediaKind.IMAGE && isImagePlaceholder(message.text, text)) return null
        return if (chat.isGroup) "${message.from.ifBlank { chat.sender }}: $text" else text
    }

    private fun dismissFromStrip(chatKey: String) {
        synchronized(lock) {
            inbox.onRefused(chatKey)
            onDismissed(chatKey)
        }
    }

    private fun onStripGone(entry: CurrentStep) {
        synchronized(lock) {
            entry.isStripGone = true
            if (wasBusy != true) closeUnansweredOffer()
        }
    }

    /** A dialogue card asks something itself: a yes then belongs to it, not to the queue. */
    private fun isDialogueCardVisible(): Boolean {
        val kind = stage.visibleCard()?.kind
        return kind == VisibleCardKind.LIST || kind == VisibleCardKind.CONFIRMATION
    }

    private fun queueChat(chatKey: String): QueueChat? {
        val chat = inbox.chat(chatKey) ?: return null
        return QueueChat(chatKey, chat.unplayedIds, chat.canReply, chat.isSilentGroup)
    }

    private companion object {
        const val TAG = "MessageExchange"
        const val MAX_TRIGGER_CHARS = 160
        /** The strip gives each older line one row and the newest the rest, so it takes no more. */
        const val MAX_STRIP_LINES = 3
        const val MAX_STRIP_LINE_CHARS = 300

        /** How long the strip chime gets before the spoken offer starts. */
        const val CHIME_LEAD_MS = 700L
        const val REASON_STEP_REPLACED = "message_step_replaced"
    }
}
