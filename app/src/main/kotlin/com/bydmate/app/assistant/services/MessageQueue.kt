package com.bydmate.app.assistant.services

/**
 * Decides which chat is presented next and which single step comes next, so that messages never
 * interrupt or confuse the driver or the assistant (rules Q-1 to Q-13 of the message queue plan).
 *
 * **Protocol.** Feed every event to [handle] and make the returned [QueueSnapshot.step] the only
 * queue step that is pending:
 * - A step with a new token replaces the previous one: cancel the previous one if it has not been
 *   delivered. No step (null) means: cancel it and submit nothing.
 * - Report [QueueEvent.StepDelivered] when the step starts, then its outcome with the same token.
 *   An outcome without a preceding delivery counts as delivered.
 * - A delivered step stays in [QueueSnapshot.step] until its outcome; don't deliver it twice.
 * - Outcomes of replaced, cancelled or ended steps are ignored, so late results are harmless.
 * - [QueueStep.AskReply] ends with the next [QueueEvent.AssistantIdle]; an unanswered
 *   [QueueStep.AskContinue] does too.
 *
 * Whether the assistant is busy is judged by the caller; the queue only uses
 * [QueueEvent.AssistantBusy] and [QueueEvent.AssistantIdle] to release the floor and to run the
 * [STALL_TIMEOUT_MS] timeout.
 *
 * Pure and deterministic: no clock, callbacks or message content. Thread-safe.
 */
@Suppress("TooManyFunctions", "LargeClass") // one state machine: a handler per event around shared floor state
class MessageQueue {
    private val lock = Any()

    /** Chats without the floor, next one first. */
    private val waiting = mutableListOf<ChatExchange>()
    private var floor: ChatExchange? = null
    private var step: QueueStep? = null
    private var isDelivered = false

    /** True after a barge-in: the floor chat waits for the conversation to end (Q-7). */
    private var isHeld = false

    /** Waiting chat the driver tapped Play on; it takes the floor once no step is running. */
    private var preemptingChatKey: String? = null
    private var lastPresentedChatKey: String? = null

    private var readsAutomatically = false
    private var asksAloud = true
    private var isQuiet = false

    private var isBusy = false
    private var idleSinceMs = 0L
    private var lastProgressAtMs = 0L
    private var lastToken = 0L
    private var revision = 0L
    private val effects = mutableListOf<QueueEffect>()

    /** Applies [event] and returns the resulting state. */
    fun handle(event: QueueEvent): QueueSnapshot = synchronized(lock) {
        effects.clear()
        apply(event)
        advance(event.atMs)
        QueueSnapshot(++revision, floor?.chatKey, step, nextDueAtMs(), effects.toList())
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive one-line dispatch over the event types
    private fun apply(event: QueueEvent) {
        when (event) {
            is QueueEvent.MessageArrived -> onArrived(event)
            is QueueEvent.MessagesRemoved -> onRemoved(event)
            is QueueEvent.ContentCleared -> onCleared()
            is QueueEvent.PolicyChanged -> onPolicy(event)
            is QueueEvent.PlayTapped -> onPlay(event.chats)
            is QueueEvent.DismissTapped -> onDismiss(event.chatKey)
            is QueueEvent.ReadRequested -> onReadRequested(event.chat)
            is QueueEvent.StepDelivered -> deliveredStep(event.token, event.atMs)
            is QueueEvent.StepFailed -> onFailed(event)
            is QueueEvent.StepInterrupted -> onInterrupted(event)
            is QueueEvent.OfferClosed -> onOfferClosed(event)
            is QueueEvent.Answered -> onAnswered(event)
            is QueueEvent.ReadFinished -> onReadFinished(event)
            is QueueEvent.DriverMovedOn -> onDriverMovedOn()
            is QueueEvent.AssistantBusy -> isBusy = true
            is QueueEvent.AssistantIdle -> onIdle(event.atMs)
            is QueueEvent.ClockAdvanced -> onClock(event.atMs)
        }
    }

    private fun onArrived(event: QueueEvent.MessageArrived) {
        val chat = floor?.takeIf { it.chatKey == event.chatKey }
            ?: waiting.firstOrNull { it.chatKey == event.chatKey }
            ?: ChatExchange(event.chatKey).also { waiting.add(it) }
        chat.canReply = event.canReply
        chat.isSilentGroup = event.isSilentGroup
        chat.isGone = false
        chat.add(listOf(event.messageKey))
    }

    private fun onRemoved(event: QueueEvent.MessagesRemoved) {
        val chat = floor?.takeIf { it.chatKey == event.chatKey }
            ?: waiting.firstOrNull { it.chatKey == event.chatKey }
            ?: return
        val isWholeChat = event.messageKeys.isEmpty()
        val isReadEcho = event.reason == QueueRemovalReason.READ || event.reason == QueueRemovalReason.OTHER
        val isOwnReply = isRemovalByOwnReply(chat, event.reason)
        if (!isWholeChat) chat.remove(event.messageKeys) else if (!isOwnReply) chat.unread.clear()
        when {
            chat.isReadByApp && isReadEcho -> dropEmptyHanded(chat)
            isOwnReply -> {
                chat.isReplyOwed = false
                endStep()
            }
            isWholeChat || chat.holdsNoMessages -> removeChat(chat)
            else -> dropEmptyHanded(chat)
        }
    }

    /**
     * Sending the driver's own reply also removes the notification, so a removal during the reply
     * question must spare the newer messages.
     */
    private fun isRemovalByOwnReply(chat: ChatExchange, reason: QueueRemovalReason): Boolean =
        chat === floor && isDelivered && step is QueueStep.AskReply && reason != QueueRemovalReason.EXPIRED

    private fun removeChat(chat: ChatExchange) {
        if (chat !== floor) {
            waiting.remove(chat)
            return
        }
        chat.clearWork()
        chat.isGone = true
        // A running read-out keeps the floor until it ends, so nothing else starts over its audio.
        if (!isDelivered || step !is QueueStep.Read) endStep()
    }

    /** Withdraws what has no text left to read, so that no Play or "yes" is without effect. */
    private fun dropEmptyHanded(chat: ChatExchange) {
        if (chat.hasTextToRead) return
        chat.request = null
        if (step is QueueStep.Offer && step?.chatKey == chat.chatKey) endStep()
    }

    private fun onCleared() {
        waiting.clear()
        floor = null
        preemptingChatKey = null
        lastPresentedChatKey = null
        isHeld = false
        endStep()
    }

    private fun onPolicy(event: QueueEvent.PolicyChanged) {
        readsAutomatically = event.readsAutomatically
        asksAloud = event.asksAloud
        isQuiet = event.isQuiet
    }

    private fun onPlay(chats: List<QueueChat>) {
        val floorKey = floor?.chatKey
        val unique = chats.groupBy { it.chatKey }.values.map { same ->
            same.last().copy(messageKeys = same.flatMap { it.messageKeys })
        }
        unique.firstOrNull { it.chatKey == floorKey }?.let(::playFloorChat)
        val queued = unique.filter { it.chatKey != floorKey }.map { tapped ->
            unqueue(tapped).also { it.requestRead(QueueReadTrigger.PLAY_TAP, tapped.messageKeys) }
        }
        waiting.addAll(0, queued)
        if (queued.isEmpty() || chats.first().chatKey == floorKey) return
        preemptingChatKey = queued.first().chatKey
        // An open offer or continue question of another chat ends: the tap says where the driver's
        // interest is. What it asked about waits and is asked again after the tapped chat.
        if (isDelivered && (step is QueueStep.Offer || step is QueueStep.AskContinue)) endStep()
    }

    private fun playFloorChat(tapped: QueueChat) {
        val chat = floor ?: return
        isHeld = false
        preemptingChatKey = null
        val running = step.takeIf { isDelivered }
        if (running is QueueStep.Read) {
            chat.add(tapped.messageKeys)
            return
        }
        if (running is QueueStep.Offer) endStep()
        chat.requestRead(QueueReadTrigger.PLAY_TAP, tapped.messageKeys)
    }

    private fun onDismiss(chatKey: String) {
        waiting.removeAll { it.chatKey == chatKey }
        val chat = floor?.takeIf { it.chatKey == chatKey } ?: return
        chat.clearWork()
        isHeld = false
        endStep()
    }

    private fun onReadRequested(requested: QueueChat) {
        val previous = floor
        val chat = previous?.takeIf { it.chatKey == requested.chatKey } ?: unqueue(requested)
        retireRunningStep(requested = chat)
        endStep()
        isHeld = false
        preemptingChatKey = null
        floor = chat
        chat.isGone = false
        chat.requestRead(QueueReadTrigger.DRIVER_REQUEST, requested.messageKeys)
        if (previous != null && previous !== chat) requeue(previous)
    }

    /** Removes the chat from the waiting list, or creates it, and applies the facts in [source]. */
    private fun unqueue(source: QueueChat): ChatExchange {
        val index = waiting.indexOfFirst { it.chatKey == source.chatKey }
        val chat = if (index >= 0) waiting.removeAt(index) else ChatExchange(source.chatKey)
        chat.canReply = source.canReply
        chat.isSilentGroup = source.isSilentGroup
        return chat
    }

    /**
     * Settles the floor chat's delivered step before the driver's request for [requested] cuts it
     * off. A continue question cut off for another chat is only postponed: the leftover stays.
     */
    private fun retireRunningStep(requested: ChatExchange) {
        val chat = floor ?: return
        when (val running = step.takeIf { isDelivered }) {
            is QueueStep.Read -> chat.takeBackRead(running)
            is QueueStep.Offer -> chat.needsOffer = true
            is QueueStep.AskContinue -> if (chat === requested) chat.hasLeftover = false
            is QueueStep.AskReply -> chat.isReplyOwed = false
            null -> Unit
        }
    }

    /** Puts a replaced floor chat back, behind the chats the driver asked for. */
    private fun requeue(chat: ChatExchange) {
        if (!chat.hasWork()) return
        val index = waiting.indexOfFirst { it.request == null }
        waiting.add(if (index < 0) waiting.size else index, chat)
    }

    /** The current step when it has [token], marked delivered; null for a stale token. */
    private fun deliveredStep(token: Long, atMs: Long): QueueStep? {
        val current = step?.takeIf { it.token == token } ?: return null
        if (isDelivered) return current
        isDelivered = true
        lastPresentedChatKey = current.chatKey
        lastProgressAtMs = atMs
        if (current is QueueStep.Read) floor?.startRead(current.messageKeys)
        return current
    }

    private fun onFailed(event: QueueEvent.StepFailed) {
        val failed = deliveredStep(event.token, event.atMs) ?: return
        floor?.giveUp(failed)
        endStep()
    }

    private fun onInterrupted(event: QueueEvent.StepInterrupted) {
        val interrupted = deliveredStep(event.token, event.atMs) ?: return
        val chat = floor ?: return
        isBusy = true
        val isBargeIn = event.cause == QueueInterruption.BARGE_IN
        if (interrupted is QueueStep.Read) {
            chat.takeBackRead(interrupted)
            isHeld = isBargeIn
            endStep()
            return
        }
        // Speaking over a question is the driver's answer, so the question stays open.
        if (isBargeIn) return
        if (interrupted is QueueStep.Offer) chat.needsOffer = true
        endStep()
    }

    private fun onOfferClosed(event: QueueEvent.OfferClosed) {
        if (deliveredStep(event.token, event.atMs) !is QueueStep.Offer) return
        floor?.clearWork()
        endStep()
    }

    private fun onAnswered(event: QueueEvent.Answered) {
        val chat = floor ?: return
        when (deliveredStep(event.token, event.atMs)) {
            is QueueStep.Offer -> answerOffer(chat, event.isYes)
            is QueueStep.AskContinue -> answerContinue(chat, event.isYes)
            else -> return
        }
        endStep()
    }

    private fun answerOffer(chat: ChatExchange, isYes: Boolean) {
        if (!isYes) {
            effects += QueueEffect.Dismiss(chat.chatKey)
            chat.clearWork()
            return
        }
        chat.needsOffer = false
        chat.isAccepted = true
        chat.isContinuing = chat.unread.isEmpty() && chat.hasLeftover
        // "Be quiet" holds back what was accepted earlier, not this yes.
        if (isQuiet) chat.request = QueueReadTrigger.ACCEPTED
    }

    private fun answerContinue(chat: ChatExchange, isYes: Boolean) {
        chat.hasLeftover = false
        // After either answer the messages that arrived meanwhile are read.
        chat.isAccepted = true
        if (isYes) {
            chat.isContinuing = true
            return
        }
        effects += QueueEffect.MarkPlayed(chat.chatKey, chat.partlyRead.toList())
        chat.partlyRead.clear()
    }

    private fun onReadFinished(event: QueueEvent.ReadFinished) {
        if (deliveredStep(event.token, event.atMs) !is QueueStep.Read) return
        floor?.finishRead(event.hasLeftover)
        endStep()
    }

    private fun onDriverMovedOn() {
        val chat = floor ?: return
        chat.hasLeftover = false
        chat.isContinuing = false
        chat.isReplyOwed = false
        if (step is QueueStep.AskContinue || step is QueueStep.AskReply) endStep()
        dropEmptyHanded(chat)
    }

    private fun onIdle(atMs: Long) {
        if (isBusy) idleSinceMs = atMs
        isBusy = false
        isHeld = false
        val chat = floor ?: return
        when (step.takeIf { isDelivered }) {
            is QueueStep.AskReply -> chat.isReplyOwed = false
            is QueueStep.AskContinue -> {
                chat.hasLeftover = false
                chat.isReplyOwed = false
            }
            else -> return
        }
        endStep()
    }

    private fun onClock(atMs: Long) {
        val dueAtMs = nextDueAtMs() ?: return
        if (atMs < dueAtMs) return
        val chat = floor ?: return
        // A stall ends the exchange, but messages that joined the step were never presented.
        step?.let(chat::giveUp)
        chat.hasLeftover = false
        chat.isReplyOwed = false
        isHeld = false
        lastProgressAtMs = atMs
        endStep()
    }

    private fun nextDueAtMs(): Long? {
        if (floor == null || isBusy) return null
        return maxOf(lastProgressAtMs, idleSinceMs) + STALL_TIMEOUT_MS
    }

    private fun endStep() {
        step = null
        isDelivered = false
    }

    /** Picks the step the current state calls for, releasing and filling the floor as needed. */
    private fun advance(atMs: Long) {
        if (isDelivered) return
        yieldToPlayTap()
        var chat = floor ?: takeNext()
        while (chat != null) {
            if (isHeld) {
                step = null
                return
            }
            if (want(chat, atMs)) return
            step = null
            if (isBusy) return
            floor = null
            chat = takeNext()
        }
    }

    private fun yieldToPlayTap() {
        val key = preemptingChatKey ?: return
        preemptingChatKey = null
        val index = waiting.indexOfFirst { it.chatKey == key }
        if (index < 0) return
        val previous = floor
        floor = waiting.removeAt(index)
        isHeld = false
        step = null
        previous?.let(::requeue)
    }

    private fun takeNext(): ChatExchange? {
        floor = waiting.removeFirstOrNull()
        isHeld = false
        return floor
    }

    /** Sets [step] for [chat], keeping the token while nothing changed; false when nothing is left. */
    private fun want(chat: ChatExchange, atMs: Long): Boolean {
        val current = step
        if (current != null && stepFor(chat, current.token) == current) return true
        step = stepFor(chat, lastToken + 1) ?: return false
        lastToken++
        lastProgressAtMs = atMs
        return true
    }

    private fun stepFor(chat: ChatExchange, token: Long): QueueStep? {
        val key = chat.chatKey
        val isNewSender = key != lastPresentedChatKey
        val request = chat.request
        return when {
            request != null -> readStep(chat, token, chat.unread.toList(), request)
            chat.owesOffer -> offerStep(chat, token)
            chat.isContinuing -> readStep(chat, token, emptyList(), QueueReadTrigger.ACCEPTED)
            // The question about the rest comes before newer messages of the chat.
            chat.hasLeftover -> QueueStep.AskContinue(token, key, isNewSender)
            chat.unread.isNotEmpty() -> newMessagesStep(chat, token)
            chat.isReplyOwed && chat.canReply -> QueueStep.AskReply(token, key, isNewSender)
            else -> null
        }
    }

    private fun newMessagesStep(chat: ChatExchange, token: Long): QueueStep {
        val trigger = when {
            chat.isAccepted && !isQuiet -> QueueReadTrigger.ACCEPTED
            readsAutomatically && !isQuiet -> QueueReadTrigger.AUTOMATIC
            else -> return offerStep(chat, token)
        }
        return readStep(chat, token, chat.unread.toList(), trigger)
    }

    private fun offerStep(chat: ChatExchange, token: Long): QueueStep.Offer {
        val mayDisturb = !isQuiet && !chat.isSilentGroup
        return QueueStep.Offer(
            token = token,
            chatKey = chat.chatKey,
            announcesSender = chat.chatKey != lastPresentedChatKey,
            messageKeys = chat.unread.toList(),
            asksAloud = asksAloud && mayDisturb,
            chimes = mayDisturb,
        )
    }

    private fun readStep(
        chat: ChatExchange,
        token: Long,
        messageKeys: List<String>,
        trigger: QueueReadTrigger,
    ): QueueStep.Read {
        val isFirstAutomatic = trigger == QueueReadTrigger.AUTOMATIC && !chat.isReadByApp
        return QueueStep.Read(
            token = token,
            chatKey = chat.chatKey,
            announcesSender = chat.chatKey != lastPresentedChatKey,
            messageKeys = messageKeys,
            trigger = trigger,
            chimes = isFirstAutomatic && !isQuiet && !chat.isSilentGroup,
        )
    }

    /** What is still owed to the driver for one chat; guarded by [lock]. */
    private class ChatExchange(val chatKey: String) {
        var canReply = false
        var isSilentGroup = false

        /** Messages not yet handed to a read-out. */
        val unread = LinkedHashSet<String>()

        /** Messages of the running read-out. */
        private var reading = emptyList<String>()

        /** Messages read only partly, so still unplayed. */
        val partlyRead = LinkedHashSet<String>()

        /** Set while the driver asked for a read-out that has not finished. */
        var request: QueueReadTrigger? = null
        var needsOffer = false
        var isAccepted = false
        var isContinuing = false
        var hasLeftover = false
        var isReplyOwed = false
        var isReadByApp = false

        /** The phone dropped the chat while its read-out was running. */
        var isGone = false

        val hasTextToRead: Boolean get() = unread.isNotEmpty() || hasLeftover

        /** An interrupted read-out is offered again only while something of it can still be read. */
        val owesOffer: Boolean get() = needsOffer && hasTextToRead

        val holdsNoMessages: Boolean get() = unread.isEmpty() && reading.isEmpty() && partlyRead.isEmpty()

        fun add(messageKeys: List<String>) {
            unread.addAll(messageKeys.filterNot { it in reading })
        }

        /** Forgets messages that left the phone or the inbox. */
        fun remove(messageKeys: List<String>) {
            val removed = messageKeys.toSet()
            unread.removeAll(removed)
            reading = reading - removed
            if (partlyRead.removeAll(removed) && partlyRead.isEmpty()) {
                hasLeftover = false
                isContinuing = false
            }
        }

        fun requestRead(trigger: QueueReadTrigger, messageKeys: List<String>) {
            add(messageKeys)
            request = trigger
            needsOffer = false
            isAccepted = true
        }

        fun startRead(messageKeys: List<String>) {
            reading = messageKeys
            unread.removeAll(messageKeys.toSet())
        }

        fun finishRead(leftover: Boolean) {
            if (leftover) partlyRead.addAll(reading) else partlyRead.clear()
            reading = emptyList()
            request = null
            isContinuing = false
            isReadByApp = true
            hasLeftover = leftover && !isGone
            isReplyOwed = !isGone
        }

        /**
         * Returns an unfinished read-out to the unread messages; it is offered again (Q-7). Nothing
         * stays of a chat that [isGone].
         */
        fun takeBackRead(read: QueueStep.Read) {
            if (isGone) {
                clearWork()
                return
            }
            val later = unread.toList()
            unread.clear()
            unread.addAll(reading)
            unread.addAll(later)
            reading = emptyList()
            // A repeat of played messages also has no keys, but leaves nothing to continue.
            if (read.messageKeys.isEmpty() && partlyRead.isNotEmpty()) hasLeftover = true
            request = null
            isContinuing = false
            isAccepted = false
            needsOffer = true
        }

        /**
         * Stops owing what [step] was to present. Messages that joined meanwhile (Q-3) and the reply
         * question of text already read (Q-6) stay.
         */
        fun giveUp(step: QueueStep) {
            when (step) {
                is QueueStep.Offer -> {
                    unread.removeAll(step.messageKeys.toSet())
                    needsOffer = false
                    hasLeftover = false
                }
                is QueueStep.Read -> {
                    unread.removeAll(step.messageKeys.toSet())
                    reading = emptyList()
                    request = null
                    needsOffer = false
                    isContinuing = false
                    // A continuation has no messages of its own: its text is the leftover.
                    if (step.messageKeys.isEmpty()) hasLeftover = false
                }
                is QueueStep.AskContinue -> hasLeftover = false
                is QueueStep.AskReply -> isReplyOwed = false
            }
        }

        fun clearWork() {
            unread.clear()
            partlyRead.clear()
            reading = emptyList()
            request = null
            needsOffer = false
            isAccepted = false
            isContinuing = false
            hasLeftover = false
            isReplyOwed = false
        }

        fun hasWork(): Boolean =
            unread.isNotEmpty() || request != null || owesOffer || isContinuing || hasLeftover ||
                (isReplyOwed && canReply)
    }

    companion object {
        /** An exchange without progress for this long while the assistant is idle is released (Q-9). */
        const val STALL_TIMEOUT_MS = 60_000L
    }
}
