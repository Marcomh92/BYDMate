package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.UnreadThreadsSource
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ConversationEvent
import com.bydmate.app.assistant.core.ConversationEvents
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.ports.MessageAnswerPort
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteKind
import com.bydmate.app.assistant.ports.MuteScope
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.ReplyTarget
import com.bydmate.app.assistant.ports.ThreadMessageLine
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.capabilities.messages.MessageTextCleanup
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneMedia
import com.bydmate.app.phonelink.PhoneMessage
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.VoiceLanguage
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Inbox state of one message thread (Section 4.6.2). */
enum class ThreadState(val wire: String) {
    NEW("not played"),
    NOTIFIED("not played"),
    PLAYED("played"),
    DISMISSED("dismissed"),
    HANDLED_ON_PHONE("read on phone"),
    REPLIED("replied"),
}

/**
 * The head unit's messages inbox (Section 4.6, AV-16).
 *
 * Threads live in memory only: `messages.posted` adds new messages, `messages.removed` drops a
 * thread whose phone notification left, and the connect-time `messages.active` catch-up becomes
 * one earlier-messages summary. Messages are de-duplicated by thread, time and text across
 * reconnects and against `messages.active`. Messages with `ts_ms` at or before the last
 * ignition-off (its phone-clock stamp) are inserted as seen (listable, no strip, no chime and no
 * "not played" event).
 *
 * Every thread gets one ref `t<n>` for the service lifetime; entities are snapshots put into the
 * turn's [EntityStore] by the tools. All phone content is cleared by [clearLinkContent] through
 * [LinkContentGate] (ignition off, 10 minutes link down, unpairing) and by [pruneLinkContent]
 * when older than two hours; threads also expire after `messages_keep_min`.
 *
 * What is shown, asked and read, and when, is decided by the message queue ([MessageExchange]):
 * one chat at a time. While a chat has the floor, [unread] and the new-message events hold the
 * other chats back (Q-13); [list] always shows all.
 *
 * Messages of a muted chat are held: stored and listable, but not announced and not in [unread]
 * (M-1). When a mute ends with catch-up on, `messages.active` brings back what still shows on the
 * phone (M-8).
 *
 * @param registerAnswers hands the voice layer the taker of yes/no answers, before the first
 *   question is asked.
 * @param withdrawQuestion stops a spoken question whose offer is gone and closes its window.
 * @param elapsedMs monotonic milliseconds for the queue's timeouts.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one inbox service: ingestion, port, removal and clearing
class MessagesService internal constructor(
    private val settings: AssistantSettings,
    private val linkMessages: LinkMessagesSource,
    private val notifier: Notifier,
    stage: Stage,
    private val contentGate: LinkContentGate,
    private val engine: Provider<AssistantEngine>,
    initiatives: Provider<InitiativeEngine>,
    private val scope: CoroutineScope? = null,
    /** Phone-aligned clock (D-4): message timestamps, keep-unread expiry and last-off compare in phone time (LNK-7/MSG-06). */
    private val phoneTime: PhoneTimeSource,
    /**
     * Off-switch policy (D-1): when messages are off nothing is ingested, stripped, chimed,
     * auto-read, listed, returned in `<context unread>` or recorded in events. Null treats
     * messages as allowed for direct test calls; Hilt always injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
    /** The driver's mutes; Hilt injects the singleton the settings screen changes. */
    private val mutes: MessageMutes = MessageMutes(settings, phoneTime),
    registerAnswers: (MessageAnswerPort) -> Unit = {},
    withdrawQuestion: () -> Unit = {},
    elapsedMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) : MessagesPort, UnreadThreadsSource, LinkContentHolder {

    /** True while the driver allows phone messages (D-1). */
    internal fun allowsMessages(): Boolean = phoneContent?.allows(PhoneContentKind.MESSAGES) ?: true

    private val lock = Any()
    private val startLock = Any()
    private val seq = AtomicLong()

    @Volatile
    private var started = false

    private val threadsByRef = LinkedHashMap<EntityRef, InboxThread>()
    private val refByThreadId = HashMap<String, EntityRef>()
    private val seenKeys = HashSet<MessageKey>()
    private val markedReadByUs = HashMap<String, Set<String>>()
    private val repliedByUs = HashMap<String, Set<String>>()

    /**
     * What happened to messages, kept through content clearing. Heard (played, dismissed or seen)
     * ones are never new again; announced ones (a strip showed them) are not repeated by a
     * catch-up; held ones are owed by a mute.
     */
    private val heardMarks = HashSet<MessageMark>()
    private val announcedMarks = HashSet<MessageMark>()
    private val heldMarks = HashSet<MessageMark>()
    private var appliedMuteIds: Set<String> = emptySet()
    private var earlier: EarlierPresentation? = null
    private val catchUpMutex = Mutex()

    /** Content dropped for its age and not reported to the queue yet. */
    private val expired = ArrayList<Expired>()

    /** Events and strips of a chat (null: of no single chat) that wait for the floor (Q-13). */
    private val waitingForFloor = ArrayList<Pair<String?, () -> Unit>>()
    private var nextThreadOrdinal = 0

    private val exchange = MessageExchange(
        inbox = inboxView(),
        settings = settings,
        stage = stage,
        notifier = notifier,
        engine = engine,
        initiatives = initiatives,
        linkMessages = linkMessages,
        scope = scope,
        phoneTime = phoneTime,
        elapsedMs = elapsedMs,
        registerAnswers = registerAnswers,
        withdrawQuestion = withdrawQuestion,
    )

    /**
     * Starts collecting `messages.posted`, `messages.removed`, `messages.active`, the session
     * signal and the mutes, and registers for AV-16 clearing. Idempotent; without a [scope] only
     * the clearing registration is made.
     */
    fun start() {
        synchronized(startLock) {
            if (started) return
            started = true
        }
        contentGate.register(this, PhoneContentKind.MESSAGES)
        val background = scope ?: return
        background.launch {
            linkMessages.posted.collect { thread -> safely { onPosted(thread) } }
        }
        background.launch {
            linkMessages.removed.collect { removed -> safely { onRemoved(removed) } }
        }
        background.launch {
            linkMessages.activeThreads.collect { threads -> safely { onActive(threads) } }
        }
        background.launch {
            linkMessages.sessionReady.collect { launch { catchUp() } }
        }
        background.launch {
            mutes.active.collect {
                safely(::onMutesChanged)
                launch { catchUp() }
            }
        }
    }

    /**
     * Returns the unplayed, undismissed, unmuted threads for `<context unread>`, oldest chats
     * first (MSG-17, M-1); while a chat has the floor only that one (Q-13). Keep-unread expiry is judged on
     * the phone clock, not on [nowMs], so a caller with a wrong clock can never delete the inbox
     * (D-4).
     */
    override fun unread(nowMs: Long): List<Entity.Thread> = unreadThreads(exchange.floorChatKey)

    override fun unreadOfAllChats(nowMs: Long): List<Entity.Thread> = unreadThreads(onlyRef = null)

    private fun unreadThreads(onlyRef: String?): List<Entity.Thread> {
        val threads = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            if (!allowsMessages()) return@synchronized emptyList()
            settleSeenLocked()
            threadsByRef.values
                .filter { it.state == ThreadState.NEW || it.state == ThreadState.NOTIFIED }
                .filter { onlyRef == null || it.ref.value == onlyRef }
                .filterNot { mutes.isMuted(identityLocked(it)) }
                .sortedWith(compareBy<InboxThread> { it.lastAtMs }.thenBy { it.ref.value })
                .map { snapshotLocked(it, includeMessages = false, turnId = 0L) }
        }
        reportExpired()
        return threads
    }

    /**
     * Lists the inbox threads newest first, putting each snapshot into [entities] so cards and
     * later refs resolve. Threads older than `messages_keep_min` are dropped first.
     */
    override fun list(entities: EntityStore, turnId: Long): List<Entity.Thread> {
        val threads = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            if (!allowsMessages()) return@synchronized emptyList()
            threadsByRef.values
                .sortedWith(compareByDescending<InboxThread> { it.lastAtMs }.thenBy { it.ref.value })
                .map { rec ->
                    val entity = snapshotLocked(rec, includeMessages = true, turnId = turnId)
                    entities.put(entity)
                    entity
                }
        }
        reportExpired()
        return threads
    }

    /** Returns the current snapshot of [ref], puts it into [entities], or null when it isn't in the inbox. */
    override fun resolve(ref: EntityRef, entities: EntityStore, turnId: Long): Entity.Thread? {
        val thread = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            if (!allowsMessages()) return@synchronized null
            val rec = threadsByRef[ref] ?: return@synchronized null
            val entity = snapshotLocked(rec, includeMessages = true, turnId = turnId)
            entities.put(entity)
            entity
        }
        reportExpired()
        return thread
    }

    /** Model-facing masked message texts of thread [ref] (`messages{text}`), or null when absent. */
    override fun textMessages(ref: EntityRef, language: VoiceLanguage, maskCodes: Boolean): List<ThreadMessageLine>? =
        synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            if (!allowsMessages()) return@synchronized null
            val rec = threadsByRef[ref] ?: return@synchronized null
            rec.messages.map { message ->
                val shortCode = if (rec.group) {
                    MessageTextCleanup.isShortCodeSender(message.from, null)
                } else {
                    MessageTextCleanup.isShortCodeSender(
                        message.from,
                        PhoneMessageSender(rec.senderName, rec.senderNumber, rec.senderE164),
                    )
                }
                ThreadMessageLine(
                    from = ContextSanitizer.name(message.from),
                    atMs = message.tsMs,
                    text = MessageTextCleanup.forModel(message.text, language, maskCodes, shortCode),
                )
            }
        }.also { reportExpired() }

    /** The facts needed to build a reply proposal for thread [ref], or null when it isn't in the inbox. */
    override fun replyTarget(ref: EntityRef): ReplyTarget? = synchronized(lock) {
        pruneExpiredLocked(phoneTime.phoneNowMs())
        if (!allowsMessages()) return@synchronized null
        val rec = threadsByRef[ref] ?: return@synchronized null
        ReplyTarget(
            ref = rec.ref,
            threadId = rec.threadId,
            sender = ContextSanitizer.name(displaySenderLocked(rec)),
            app = rec.app,
            appLabel = rec.appLabel,
            group = rec.group,
            groupTitle = if (rec.group) ContextSanitizer.title(rec.title) else null,
            canReply = rec.canReply,
        )
    }.also { reportExpired() }

    /**
     * Reads thread [ref] aloud on the driver's request: it takes the floor at once, goes on where
     * the last part stopped, else reads the unplayed messages, else the stored ones again.
     * Returns false when [ref] isn't in the inbox, nothing of it can be said or speech is
     * unavailable. True means the read-out was handed to speech or its recording is being
     * fetched; messages count as played only once they were heard.
     */
    override fun readAloud(ref: EntityRef): Boolean = allowsMessages() && exchange.requestRead(ref.value)

    /**
     * Dismisses thread [ref] from the screen, the unread list and the queue and records the
     * `dismissed` event: the thread stays in the inbox with state [ThreadState.DISMISSED]
     * (listable, unread count zero) until keep expiry or AV-16 clearing. Returns false when
     * [ref] isn't in the inbox.
     */
    override fun dismiss(ref: EntityRef): Boolean {
        if (!markDismissed(ref)) return false
        exchange.onDismissed(ref.value)
        return true
    }

    private fun markDismissed(ref: EntityRef): Boolean {
        if (!allowsMessages()) return false
        val first = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            val rec = threadsByRef[ref] ?: return@synchronized null
            rec.messages.forEach(::playLocked)
            val changed = rec.state != ThreadState.DISMISSED
            if (rec.state != ThreadState.REPLIED) rec.state = ThreadState.DISMISSED
            changed
        }
        reportExpired()
        if (first == null) return false
        hideMessageStrip(ref)
        dropWaiting(ref)
        if (first) recordEvent(ConversationEvents.messageDismissed(ref), phoneTime.phoneNowMs(), ContentOrigin.PHONE)
        return true
    }

    /**
     * Marks thread [ref] replied after a successful `messages.reply`. Messages that arrived after
     * the last read-out stay unread; otherwise the unread count is cleared and the chat leaves
     * the queue.
     */
    override fun markReplied(ref: EntityRef): Boolean {
        val allAnswered = synchronized(lock) {
            if (!allowsMessages()) return@synchronized null
            val rec = threadsByRef[ref] ?: return@synchronized null
            rec.messages
                .filter { rec.presentedSeq == 0L || it.seq <= rec.presentedSeq }
                .forEach(::playLocked)
            repliedByUs[rec.threadId] = rec.messages.filter { it.played }.map { it.id }.toSet()
            val answered = allPlayedLocked(rec)
            if (answered) rec.state = ThreadState.REPLIED
            answered
        } ?: return false
        if (!allAnswered) return true
        hideMessageStrip(ref)
        exchange.onDismissed(ref.value)
        return true
    }

    /**
     * Drops all inbox content (ignition off, 10 minutes link down, unpairing, messages switched
     * off): the queue is emptied, the message card withdrawn, a read-out or recording stopped and
     * media dropped (plan D-1/MSG-02, Q-8).
     */
    override fun clearLinkContent() {
        synchronized(lock) {
            threadsByRef.clear()
            refByThreadId.clear()
            seenKeys.clear()
            markedReadByUs.clear()
            repliedByUs.clear()
            expired.clear()
            waitingForFloor.clear()
            earlier = null
        }
        hideAllMessageStrips()
        runCatching { exchange.onCleared() }
            .onFailure { error -> Log.w(TAG, "queue clearing failed: ${error.javaClass.simpleName}") }
    }

    private fun hideMessageStrip(ref: EntityRef) {
        runCatching { notifier.hideMessageRef(ref.value) }
    }

    private fun hideAllMessageStrips() {
        runCatching { notifier.hideMessageStrips() }
    }

    /** True while the car is off (D-10): no strip, chime, event or ingestion until the next start. */
    private fun isCarOff(): Boolean = runCatching { notifier.isCarOff() }.getOrDefault(false)

    /**
     * Drops messages received more than [maxAgeMs] (two hours) ago, with their de-duplication
     * keys. A message a catch-up delivered counts from that delivery.
     */
    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        synchronized(lock) {
            val iterator = threadsByRef.values.iterator()
            while (iterator.hasNext()) {
                val rec = iterator.next()
                val removed = rec.messages.filter { nowWallMs - it.receivedMs > maxAgeMs }
                if (removed.isNotEmpty()) {
                    rec.messages.removeAll(removed.toSet())
                    removed.forEach { seenKeys.remove(it.key) }
                }
                if (rec.messages.isEmpty()) {
                    iterator.remove()
                    expired.add(Expired(rec.ref, emptyList()))
                    if (refByThreadId[rec.threadId] == rec.ref) refByThreadId.remove(rec.threadId)
                } else {
                    rec.lastAtMs = rec.messages.maxOf { it.tsMs }
                    if (removed.isNotEmpty()) expired.add(Expired(rec.ref, removed.map { it.id }))
                }
            }
            val stored = threadsByRef.values.flatMap { rec -> rec.messages.map { it.key } }.toSet()
            seenKeys.removeIf { key -> nowWallMs - key.tsMs > maxAgeMs && key !in stored }
            listOf(heardMarks, announcedMarks, heldMarks).forEach { marks ->
                marks.removeIf { nowWallMs - it.tsMs > MARK_KEEP_MS }
            }
        }
        reportExpired()
    }

    /** Tells the queue what aged out, outside the inbox lock. */
    private fun reportExpired() {
        val due = synchronized(lock) { expired.toList().also { expired.clear() } }
        if (due.isEmpty()) return
        val report = {
            due.forEach { exchange.onRemoved(it.ref.value, QueueRemovalReason.EXPIRED, it.messageIds) }
        }
        val background = scope
        if (background == null) report() else background.launch { safely(report) }
    }

    private fun onPosted(thread: PhoneMessageThread) {
        if (!allowsMessages()) return
        // Messages that arrive while the car is off wait for the next start as earlier messages.
        if (isCarOff()) return
        mutes.refresh()
        val lastOff = settings.lastOffPhoneMs()
        val batch = synchronized(lock) { ingestLocked(thread, lastOff, backlog = false) } ?: return
        notifyNew(batch)
    }

    private fun onActive(threads: List<PhoneMessageThread>) {
        if (!allowsMessages() || isCarOff()) return
        if (settings.messagesBacklogMin() <= 0) return
        mutes.refresh()
        val lastOff = settings.lastOffPhoneMs()
        val batches = synchronized(lock) { threads.mapNotNull { backlogBatchLocked(it, lastOff) } }
        if (batches.isEmpty()) return
        presentEarlier(batches, isCatchUp = false)
    }

    private fun summaryOf(batches: List<NewMessageBatch>): BacklogBatch = BacklogBatch(
        count = batches.sumOf { it.messageCount },
        senders = batches.map { it.sender.ifBlank { "?" } }.distinct(),
        modelSenders = batches.map { modelName(it).ifBlank { "?" } }.distinct(),
        refs = batches.map { it.ref }.distinct(),
        texts = batches.flatMap { it.texts },
        messageIds = batches.flatMap { it.messageIds }.toSet(),
        latestMs = batches.maxOfOrNull { it.lastAtMs } ?: 0L,
    )

    /** Ingests one backlog thread; a group set to ignore is only recorded as an event. */
    private fun backlogBatchLocked(thread: PhoneMessageThread, lastOff: Long?): NewMessageBatch? {
        // MSG-07: apply the group setting to the pre-connection backlog too.
        if (thread.group && settings.messagesGroups() == MessagesGroups.IGNORE) {
            ingestLocked(thread, lastOff, backlog = true)?.let(::recordNewEvent)
            return null
        }
        return ingestLocked(thread, lastOff, backlog = true)
    }

    private fun ingestLocked(
        thread: PhoneMessageThread,
        lastOff: Long?,
        backlog: Boolean,
    ): NewMessageBatch? {
        val rec = threadForLocked(thread)
        val before = rec.messages.size
        val eligible = storeMessagesLocked(thread, rec, lastOff)
        // Held messages stay unread, so that the driver can still ask for them (M-1).
        if (rec.messages.drop(before).any { !it.played }) rec.state = ThreadState.NOTIFIED
        // What our own mark_read or reply covered is kept: a message that arrives before the echo
        // stays unread, also if the phone marked it read with the others. Better heard twice.
        if (eligible.isNotEmpty()) {
            rec.state = if (backlog) ThreadState.NOTIFIED else ThreadState.NEW
            return newBatchLocked(rec, eligible)
        }
        if (allPlayedLocked(rec) && rec.state in PLAYBACK_STATES) {
            rec.state = ThreadState.PLAYED
        }
        return null
    }

    private fun threadForLocked(thread: PhoneMessageThread): InboxThread {
        val existingRef = refByThreadId[thread.threadId]
        val existing = existingRef?.let { threadsByRef[it] }
        if (existing != null) {
            applyMetaLocked(existing, thread)
            return existing
        }
        val created = InboxThread(existingRef ?: allocateRefLocked(thread.threadId), thread.threadId)
        applyMetaLocked(created, thread)
        created.state = ThreadState.NEW
        threadsByRef[created.ref] = created
        return created
    }

    /** Stores the messages of [thread] not seen before and returns those to announce. */
    private fun storeMessagesLocked(
        thread: PhoneMessageThread,
        rec: InboxThread,
        lastOff: Long?,
    ): List<StoredMessage> = thread.messages.sortedBy { it.tsMs }.mapNotNull { message ->
        if (!seenKeys.add(keyOf(thread, message))) return@mapNotNull null
        storeNewLocked(thread, rec, message, lastOff)
    }

    /**
     * Stores a message the inbox doesn't hold and returns it when it is to be announced. One heard
     * before, from before the last ignition-off, or from a mute that ended with catch-up off is
     * stored as played; one of a muted chat is held. Both give null.
     */
    private fun storeNewLocked(
        thread: PhoneMessageThread,
        rec: InboxThread,
        message: PhoneMessage,
        lastOff: Long?,
    ): StoredMessage? {
        val stored = appendLocked(thread, rec, message)
        val mark = markOf(stored.key)
        val identity = identityLocked(rec)
        val isSeenBeforeOff = lastOff != null && message.tsMs <= lastOff && mark !in heldMarks &&
            !mutes.isOwed(identity, message.tsMs)
        when {
            mark in heardMarks || isSeenBeforeOff || mutes.isSettledSeen(identity, message.tsMs) ->
                playLocked(stored)
            mutes.isMuted(identity) -> holdLocked(stored)
            else -> return stored
        }
        return null
    }

    private fun appendLocked(thread: PhoneMessageThread, rec: InboxThread, message: PhoneMessage): StoredMessage {
        // Keep the raw sender here for the strip and speech (they may show the full number);
        // every model-facing view masks it through ContextSanitizer.name.
        val from = ContextSanitizer.clean(
            message.from.ifBlank { thread.sender?.name ?: thread.title },
            ContextSanitizer.MAX_NAME_CHARS,
        )
        val stored = StoredMessage(
            seq = seq.incrementAndGet(),
            key = keyOf(thread, message),
            tsMs = message.tsMs,
            from = from,
            text = message.text,
            truncated = message.truncated,
            media = message.media,
            played = false,
        )
        rec.messages.add(stored)
        rec.lastAtMs = maxOf(rec.lastAtMs, message.tsMs)
        return stored
    }

    private fun playLocked(message: StoredMessage) {
        message.played = true
        val mark = markOf(message.key)
        heardMarks.add(mark)
        heldMarks.remove(mark)
    }

    private fun holdLocked(message: StoredMessage) {
        heldMarks.add(markOf(message.key))
    }

    /** A presentation takes over the message: no mute owes it any more. */
    private fun releaseHoldLocked(message: StoredMessage) {
        heldMarks.remove(markOf(message.key))
    }

    private fun keyOf(thread: PhoneMessageThread, message: PhoneMessage) =
        MessageKey(thread.threadId, message.tsMs, message.text)

    private fun markOf(key: MessageKey) = MessageMark(key.threadId, key.tsMs, key.text.hashCode())

    /** A strip shows the unplayed messages [ids] of [ref]. */
    private fun announceLocked(ref: EntityRef, ids: Set<String>) {
        val rec = threadsByRef[ref] ?: return
        rec.messages
            .filter { !it.played && it.id in ids }
            .forEach {
                it.announced = true
                announcedMarks.add(markOf(it.key))
                releaseHoldLocked(it)
            }
    }

    private fun identityLocked(rec: InboxThread): ChatIdentity {
        val number = rec.senderNumber ?: rec.senderE164
        return ChatIdentity(
            threadId = rec.threadId,
            isGroup = rec.group,
            name = if (rec.group) rec.title else displaySenderLocked(rec),
            numbers = listOfNotNull(number?.let { MuteNumber(it, rec.senderE164) }),
        )
    }

    private fun newBatchLocked(rec: InboxThread, eligible: List<StoredMessage>): NewMessageBatch =
        NewMessageBatch(
            ref = rec.ref,
            sender = displaySenderLocked(rec),
            appLabel = rec.appLabel,
            group = rec.group,
            messageCount = eligible.size,
            lastAtMs = rec.lastAtMs,
            texts = eligible.map { it.text },
            messageIds = eligible.map { it.id }.toSet(),
        )

    private fun notifyNew(batch: NewMessageBatch) {
        if (!allowsMessages() || isCarOff()) return
        if (!synchronized(lock) { releaseForOfferLocked(batch.ref) }) return
        // "Ignore" keeps the group out of the queue: no strip, no question, no read-out.
        val isIgnored = batch.group && settings.messagesGroups() == MessagesGroups.IGNORE
        if (!isIgnored) exchange.onArrived(batch.ref.value)
        whenPresentable(batch.ref.value) { recordNewEvent(batch) }
    }

    /**
     * Readies chat [ref] for an offer, which covers all its unplayed messages, also held ones.
     * Returns false when a mute came in between: its unannounced messages are then held.
     */
    private fun releaseForOfferLocked(ref: EntityRef): Boolean {
        val rec = threadsByRef[ref] ?: return true
        val unplayed = rec.messages.filterNot { it.played }
        if (mutes.isMuted(identityLocked(rec))) {
            unplayed.filterNot { it.announced }.forEach(::holdLocked)
            return false
        }
        unplayed.forEach(::releaseHoldLocked)
        return true
    }

    /** Takes what a new mute covers off the screen and out of the queue, and settles ended ones. */
    private fun onMutesChanged() {
        synchronized(lock) { settleSeenLocked() }
        applyNewMutes()
    }

    /** Marks as played what fell in a mute that ended with catch-up off (M-8). */
    private fun settleSeenLocked() {
        for (rec in threadsByRef.values) {
            val identity = identityLocked(rec)
            val seen = rec.messages.filter { !it.played && mutes.isSettledSeen(identity, it.tsMs) }
            if (seen.isEmpty()) continue
            seen.forEach(::playLocked)
            advancePlayedStateLocked(rec)
        }
    }

    /**
     * Holds the unannounced messages of newly muted chats, moves the mute's window back to them
     * and removes those chats from the queue (M-1, M-6). Each mute is applied once, so that a
     * later change leaves a read-out the driver asked of a muted chat alone.
     */
    private fun applyNewMutes() {
        var isEveryone = false
        val waitingSince = HashMap<String, Long>()
        val muted = synchronized(lock) {
            val current = mutes.active.value
            val added = current.filter { it.id !in appliedMuteIds }
            appliedMuteIds = current.map { it.id }.toSet()
            if (added.isEmpty()) return
            isEveryone = added.any { it.kind == MuteKind.EVERYONE }
            val addedIds = added.map { it.id }.toSet()
            val records = threadsByRef.values.filter { mutes.isMuted(identityLocked(it), addedIds) }
            records.forEach { rec -> rec.messages.filter { !it.played && !it.announced }.forEach(::holdLocked) }
            for (id in addedIds) {
                val otherIds = current.map { it.id }.toSet() - id
                val waiting = records.filter {
                    val identity = identityLocked(it)
                    mutes.isMuted(identity, setOf(id)) && !mutes.isMuted(identity, otherIds)
                }
                waitingSinceLocked(waiting)?.let { waitingSince[id] = it }
            }
            val refs = records.map { it.ref }
            val keys = refs.map { it.value }.toSet()
            waitingForFloor.removeAll { it.first in keys || (isEveryone && it.first == null) }
            refs
        }
        waitingSince.forEach { (id, sinceMs) -> mutes.coverSince(id, sinceMs) }
        if (isEveryone) hideAllMessageStrips() else muted.forEach(::hideMessageStrip)
        exchange.withdraw(muted.map { it.value })
    }

    private fun muteFromStrip(ref: EntityRef, muteScope: MuteScope, duration: MuteDuration) {
        if (!allowsMessages()) return
        mutes.refresh()
        when (muteScope) {
            MuteScope.EVERYONE -> {
                val waitingSinceMs = synchronized(lock) { oldestWaitingLocked(except = ref) }
                mutes.muteEveryone(duration, waitingSinceMs)
            }
            MuteScope.CHAT -> {
                val identity = synchronized(lock) { threadsByRef[ref]?.let(::identityLocked) } ?: return
                mutes.muteChat(identity, duration)
            }
        }
        // The strip's own chat was seen, so it counts as dismissed (M-6).
        markDismissed(ref)
        applyNewMutes()
    }

    /** [waitingSinceLocked] of the other chats that no mute covers yet. */
    private fun oldestWaitingLocked(except: EntityRef): Long? =
        waitingSinceLocked(threadsByRef.values.filter { it.ref != except && !mutes.isMuted(identityLocked(it)) })

    /** The time of the oldest message of [chats] still waiting to be announced, or null. */
    private fun waitingSinceLocked(chats: List<InboxThread>): Long? {
        val isGroupIgnored = settings.messagesGroups() == MessagesGroups.IGNORE
        return chats
            .filter { it.state == ThreadState.NEW || it.state == ThreadState.NOTIFIED }
            .filterNot { it.group && isGroupIgnored }
            .flatMap { rec -> rec.messages.filter { !it.played && !it.announced } }
            .minOfOrNull { it.tsMs }
    }

    /**
     * Delivers what arrived during ended mutes and still shows on the phone (M-8). Stays due when
     * the car is off or the phone doesn't answer; it is tried a few times, and again with the next
     * session (M-9).
     */
    private suspend fun catchUp() {
        repeat(CATCH_UP_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(CATCH_UP_RETRY_MS)
            if (tryCatchUp()) return
        }
    }

    /** Returns false when the phone didn't answer, so that asking again can help. */
    @Suppress("TooGenericExceptionCaught") // link boundary: a failed request only keeps the delivery due
    private suspend fun tryCatchUp(): Boolean = catchUpMutex.withLock {
        mutes.refresh()
        val due = mutes.dueDelivery() ?: return@withLock true
        if (!allowsMessages() || isCarOff()) return@withLock true
        val askedAtMs = phoneTime.phoneNowMs()
        // A held message can be older than its mute (pushed late), and `messages.active` counts a
        // chat by the age of its newest message.
        val oldestHeldMs = synchronized(lock) { heldMarks.minOfOrNull { it.tsMs } }
        val sinceMs = minOf(due.sinceMs, oldestHeldMs ?: due.sinceMs)
        val ageMin = ((askedAtMs - sinceMs + MINUTE_MS - 1) / MINUTE_MS).coerceIn(1L, MAX_CATCH_UP_MIN)
        val result = try {
            linkMessages.active(ageMin.toInt())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "catch-up failed: ${error.javaClass.simpleName}")
            return@withLock false
        }
        if (result !is LinkResult.Ok) return@withLock false
        safely { deliver(result.value, due.muteIds, askedAtMs) }
        true
    }

    /**
     * Takes in everything the catch-up returned, since the phone doesn't push it again, and
     * presents what the ended mutes owe together with recent messages the car had not seen.
     */
    private fun deliver(threads: List<PhoneMessageThread>, muteIds: Set<String>, askedAtMs: Long) {
        if (!allowsMessages() || isCarOff()) return
        val lastOff = settings.lastOffPhoneMs()
        val backlogMs = settings.messagesBacklogMin() * MINUTE_MS
        val recentSinceMs = minOf(askedAtMs - AROUND_REQUEST_MS, phoneTime.phoneNowMs() - backlogMs)
        val batches = synchronized(lock) {
            threads.mapNotNull { catchUpBatchLocked(it, muteIds, lastOff, recentSinceMs) }
        }
        mutes.markDelivered(muteIds)
        val (ignored, presented) = batches.partition {
            it.group && settings.messagesGroups() == MessagesGroups.IGNORE
        }
        ignored.forEach(::notifyNew)
        if (presented.isNotEmpty()) presentEarlier(presented, isCatchUp = true)
    }

    /**
     * Stores what [thread] holds that the inbox lacks, under the normal rules, and returns the
     * messages to present, or null when there are none. What this stores or presents is kept from
     * now on, or the keep time would drop an old message at once.
     */
    private fun catchUpBatchLocked(
        thread: PhoneMessageThread,
        muteIds: Set<String>,
        lastOff: Long?,
        recentSinceMs: Long,
    ): NewMessageBatch? {
        val rec = threadForLocked(thread)
        val before = rec.messages.toSet()
        val eligible = thread.messages.sortedBy { it.tsMs }.mapNotNull {
            catchUpMessageLocked(thread, rec, it, muteIds, lastOff, recentSinceMs)
        }
        if (rec.messages.isEmpty()) {
            threadsByRef.remove(rec.ref)
            return null
        }
        val kept = (rec.messages.filter { it !in before } + eligible).filterNot { it.played }
        if (kept.isEmpty()) {
            advancePlayedStateLocked(rec)
            return null
        }
        val now = phoneTime.phoneNowMs()
        rec.keptFromMs = now
        kept.forEach { it.receivedMs = now }
        rec.messages.sortBy { it.tsMs }
        rec.state = ThreadState.NOTIFIED
        if (eligible.isEmpty()) return null
        eligible.forEach(::releaseHoldLocked)
        return newBatchLocked(rec, eligible)
    }

    /**
     * Returns the stored message when the catch-up is to present it: owed by one of [muteIds], or
     * not seen before and from [recentSinceMs] on; never one that a strip already showed.
     */
    @Suppress("LongParameterList", "ReturnCount") // the facts of one delivery; guard clauses
    private fun catchUpMessageLocked(
        thread: PhoneMessageThread,
        rec: InboxThread,
        message: PhoneMessage,
        muteIds: Set<String>,
        lastOff: Long?,
        recentSinceMs: Long,
    ): StoredMessage? {
        val key = keyOf(thread, message)
        val mark = markOf(key)
        val wasHeld = mark in heldMarks
        val isUnseen = seenKeys.add(key)
        if (!isUnseen && !wasHeld) return null
        val existing = rec.messages.firstOrNull { it.key == key }
        val stored = if (existing == null) {
            storeNewLocked(thread, rec, message, lastOff)
        } else {
            existing.takeUnless { it.played || mutes.isMuted(identityLocked(rec)) }
        }
        if (stored == null || mark in announcedMarks) return null
        val identity = identityLocked(rec)
        val isOwed = mutes.isOwed(identity, message.tsMs, muteIds) ||
            (wasHeld && mutes.isCoveredBy(identity, muteIds))
        val isRecent = isUnseen && message.tsMs >= recentSinceMs
        return stored.takeIf { isOwed || isRecent }
    }

    /** Runs [action] now, or once [chatKey] has the floor or nobody has it (Q-13). */
    private fun whenPresentable(chatKey: String?, action: () -> Unit) {
        synchronized(lock) {
            val floor = exchange.floorChatKey
            if (floor != null && floor != chatKey) {
                waitingForFloor.add(chatKey to action)
                return
            }
        }
        action()
    }

    /** A chat that was read or dismissed no longer tells the model about its new messages. */
    private fun dropWaiting(ref: EntityRef) {
        synchronized(lock) { waitingForFloor.removeAll { it.first == ref.value } }
    }

    private fun onFloorChanged(floor: String?) {
        val due = synchronized(lock) {
            val ready = waitingForFloor.filter { floor == null || it.first == floor }
            waitingForFloor.removeAll(ready.toSet())
            ready
        }
        due.forEach { safely(it.second) }
    }

    /** A group title is text others wrote, so an event line names a group by its ref. */
    private fun modelName(batch: NewMessageBatch): String =
        if (batch.group) batch.ref.value else ContextSanitizer.name(batch.sender)

    private fun recordNewEvent(batch: NewMessageBatch) {
        val base = ConversationEvents.newMessage(batch.ref, modelName(batch), batch.appLabel)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, batch.texts, batch.sender)
            else -> base
        }
        recordEvent(line, phoneTime.phoneNowMs(), eventOrigin(base, line))
    }

    /**
     * Origin of a message event [line]: a line that is only its content-free [base] (names, app,
     * count) is phone content; one extended with message text is third-party text and taints.
     */
    private fun eventOrigin(base: String, line: String): ContentOrigin =
        if (line == base) ContentOrigin.PHONE else ContentOrigin.THIRD_PARTY

    /**
     * Presents earlier messages: the connect backlog or a catch-up. The two of one session end in
     * one summary, whichever comes first; a catch-up of one chat on its own gets its normal strip
     * and question.
     */
    private fun presentEarlier(batches: List<NewMessageBatch>, isCatchUp: Boolean) {
        if (!allowsMessages() || isCarOff()) return
        val (presentation, open) = synchronized(lock) { nextEarlierLocked(batches, isCatchUp) }
        if (isCatchUp && open.isEmpty() && batches.size == 1) {
            notifyNew(batches.single())
            return
        }
        recordBacklogEvent(summaryOf(batches))
        val isAutoRead = settings.messagesAutoRead()
        // The summary takes over from the strip and the offer of the chats it now covers.
        if (open.isNotEmpty() && !isAutoRead) {
            exchange.withdraw(open.map { it.ref.value })
            if (exchange.floorChatKey == null) hideAllMessageStrips()
        }
        showSummary(presentation)
        if (isAutoRead) batches.forEach { exchange.onArrived(it.ref.value) }
    }

    /**
     * The presentation of [batches], with what it takes over from the other source's recent one,
     * and those taken-over batches.
     */
    private fun nextEarlierLocked(
        batches: List<NewMessageBatch>,
        isCatchUp: Boolean,
    ): Pair<EarlierPresentation, List<NewMessageBatch>> {
        val now = phoneTime.phoneNowMs()
        val other = earlier?.takeIf { it.isCatchUp != isCatchUp && now - it.atMs <= MERGE_EARLIER_MS }
        val open = other?.let { stillOpenLocked(it.batches) }.orEmpty()
        if (open.isNotEmpty()) other?.isSuperseded = true
        val presentation = EarlierPresentation(isCatchUp, now, open + batches)
        earlier = presentation
        return presentation to open
    }

    /** What of an earlier presentation the driver has neither heard, dismissed nor muted. */
    private fun stillOpenLocked(batches: List<NewMessageBatch>): List<NewMessageBatch> = batches.mapNotNull { batch ->
        val rec = threadsByRef[batch.ref] ?: return@mapNotNull null
        if (rec.state in HANDLED_STATES || mutes.isMuted(identityLocked(rec))) return@mapNotNull null
        val ids = rec.messages.filter { it.id in batch.messageIds && !it.played }.map { it.id }.toSet()
        batch.copy(messageCount = ids.size, messageIds = ids).takeIf { ids.isNotEmpty() }
    }

    private fun recordBacklogEvent(batch: BacklogBatch) {
        val modelSenders = batch.modelSenders.joinToString(",")
        val base = ConversationEvents.backlogMessages(batch.count, modelSenders)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, batch.texts, null)
            else -> base
        }
        val atMs = phoneTime.phoneNowMs()
        whenPresentable(null) { recordEvent(line, atMs, eventOrigin(base, line)) }
    }

    /** Shows the summary strip once the floor is free; its messages count as announced then. */
    private fun showSummary(presentation: EarlierPresentation) {
        val batch = summaryOf(presentation.batches)
        val spec = StripSpec.earlierMessages(
            settings = settings,
            sender = batch.senders.joinToString(", "),
            screenSender = batch.modelSenders.joinToString(", "),
            count = batch.count,
            time = formatTime(batch.latestMs),
            ref = null,
            onPlay = ({
                forgetEarlier(presentation)
                playBacklog(batch.refs)
            }),
            onDismiss = ({
                forgetEarlier(presentation)
                batch.refs.forEach { dismiss(it) }
            }),
            onExpire = ({}),
        )
        whenPresentable(null) {
            // Chats muted while the summary waited for the floor don't bring it up any more.
            if (presentation.isSuperseded || areAllMuted(batch.refs)) return@whenPresentable
            synchronized(lock) { announceSummaryLocked(batch) }
            notifier.show(spec)
        }
    }

    private fun announceSummaryLocked(batch: BacklogBatch) {
        batch.refs
            .filter { ref -> threadsByRef[ref]?.let { mutes.isMuted(identityLocked(it)) } == false }
            .forEach { announceLocked(it, batch.messageIds) }
    }

    /** The driver acted on the summary, so a later one doesn't take it in. */
    private fun forgetEarlier(presentation: EarlierPresentation) {
        synchronized(lock) { if (earlier === presentation) earlier = null }
    }

    private fun areAllMuted(refs: List<EntityRef>): Boolean = synchronized(lock) {
        refs.all { ref -> threadsByRef[ref]?.let { mutes.isMuted(identityLocked(it)) } == true }
    }

    /** Play on the summary strip queues its chats in order, skipping handled ones (Q-12). */
    private fun playBacklog(refs: List<EntityRef>) {
        val waiting = synchronized(lock) {
            refs.filter { ref ->
                val rec = threadsByRef[ref] ?: return@filter false
                rec.state !in HANDLED_STATES && !allPlayedLocked(rec)
            }
        }
        if (waiting.isEmpty()) {
            refs.forEach(::hideMessageStrip)
            return
        }
        exchange.onPlayTapped(waiting.map { it.value })
    }

    private fun withEventText(base: String, texts: List<String>, sender: String?): String {
        if (texts.isEmpty()) return base
        val language = settings.voiceLanguage()
        val senderInfo = PhoneMessageSender(null, sender, null)
        val joined = texts.joinToString(" ") { text ->
            MessageTextCleanup.forModel(
                text,
                language,
                settings.messagesMaskCodes(),
                MessageTextCleanup.isShortCodeSender(sender.orEmpty(), senderInfo),
            )
        }
        // Event lines are rendered inside <events>: never let message text close or open tags
        // (for example </events> or <driver>).
        val framed = joined.replace('<', '‹').replace('>', '›')
        val clean = ContextSanitizer.clean(framed, MAX_EVENT_TEXT_CHARS)
        return if (clean.isEmpty()) base else "$base: $clean"
    }

    private fun markPlayedLocked(rec: InboxThread, ids: Set<String>) {
        rec.messages.filter { it.id in ids }.forEach(::playLocked)
    }

    private fun advancePlayedStateLocked(rec: InboxThread) {
        if (rec.state in PLAYBACK_STATES && rec.messages.all { it.played }) {
            rec.state = ThreadState.PLAYED
        }
    }

    private fun allPlayedLocked(rec: InboxThread): Boolean =
        rec.messages.isNotEmpty() && rec.messages.all { it.played }

    private fun recordPlayedEvent(ref: EntityRef, texts: List<String>, sender: String) {
        val base = ConversationEvents.messagePlayed(ref)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, texts, sender)
            else -> base
        }
        recordEvent(line, phoneTime.phoneNowMs(), eventOrigin(base, line))
    }

    @Suppress("TooGenericExceptionCaught")
    private fun markReadOnPhone(threadId: String) {
        if (!settings.messagesPlayMarksRead() || !allowsMessages()) return
        val background = scope ?: return
        synchronized(lock) {
            val covered = refByThreadId[threadId]?.let { threadsByRef[it] }?.messages.orEmpty()
            markedReadByUs[threadId] = covered.map { it.id }.toSet()
        }
        background.launch {
            val result = try {
                linkMessages.markRead(threadId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "mark read failed: ${error.javaClass.simpleName}")
                null
            }
            if (result !is LinkResult.Ok<*>) {
                synchronized(lock) { markedReadByUs.remove(threadId) }
            }
        }
    }

    private fun onRemoved(removed: PhoneMessagesRemoved) {
        if (!allowsMessages()) return
        val floor = exchange.floorChatKey
        val outcome = synchronized(lock) {
            val ref = refByThreadId[removed.threadId] ?: return@synchronized null
            val rec = threadsByRef[ref] ?: return@synchronized null
            val readByUs = markedReadByUs.remove(removed.threadId)
            val removedByUs = readByUs != null
            val echoedIds = echoedIdsLocked(rec, removed.reason, readByUs, floor)
            val isOwnEcho = echoedIds != null
            // The app's own reading or reply must not hide messages that arrived meanwhile.
            val keepsState = isOwnEcho && !allPlayedLocked(rec)
            val applied = if (keepsState) null else applyRemovedLocked(rec, removed.reason, removedByUs)
            Removal(ref, applied, isOwnEcho, keepsState, echoedIds?.toList() ?: rec.messages.map { it.id })
        } ?: return
        if (!outcome.keepsState) hideMessageStrip(outcome.ref)
        if (!outcome.isOwnEcho) dropWaiting(outcome.ref)
        // Naming the messages spares any that the phone had not sent when the chat left it. An
        // echo names only what our action covered; an empty list would drop the whole chat.
        if (!outcome.isOwnEcho || outcome.messageIds.isNotEmpty()) {
            exchange.onRemoved(outcome.ref.value, queueReason(removed.reason), outcome.messageIds)
        }
        // A muted chat gets no event line (M-1).
        if (!areAllMuted(listOf(outcome.ref))) outcome.applied?.let(::recordRemovedEvent)
    }

    private fun recordRemovedEvent(removed: RemovedEvent) {
        val line = when (removed) {
            is RemovedEvent.Read -> ConversationEvents.messageReadOnPhone(removed.ref)
            is RemovedEvent.Dismissed -> ConversationEvents.messageDismissed(removed.ref)
        }
        recordEvent(line, phoneTime.phoneNowMs(), ContentOrigin.PHONE)
    }

    /**
     * The messages the app's own `mark_read` or reply covered, when this removal push follows
     * from it; null when the phone removed the chat itself. A reply can be reported before
     * [markReplied] ran; messages newer than the last read-out on the floor chat then show that
     * it was the app's.
     */
    private fun echoedIdsLocked(
        rec: InboxThread,
        reason: PhoneRemovedReason,
        readByUs: Set<String>?,
        floor: String?,
    ): Set<String>? = when (reason) {
        PhoneRemovedReason.READ, PhoneRemovedReason.OTHER -> readByUs
        PhoneRemovedReason.REPLIED -> repliedByUs.remove(rec.threadId) ?: unreportedReplyLocked(rec, floor)
        PhoneRemovedReason.DISMISSED -> null
    }

    private fun unreportedReplyLocked(rec: InboxThread, floor: String?): Set<String>? {
        if (rec.presentedSeq == 0L || floor != rec.ref.value) return null
        val hasNewer = rec.messages.any { !it.played && it.seq > rec.presentedSeq }
        if (!hasNewer) return null
        return rec.messages.filter { it.seq <= rec.presentedSeq }.map { it.id }.toSet()
    }

    private fun queueReason(reason: PhoneRemovedReason): QueueRemovalReason = when (reason) {
        PhoneRemovedReason.READ -> QueueRemovalReason.READ
        PhoneRemovedReason.OTHER -> QueueRemovalReason.OTHER
        PhoneRemovedReason.DISMISSED -> QueueRemovalReason.DISMISSED
        PhoneRemovedReason.REPLIED -> QueueRemovalReason.ANSWERED
    }

    /**
     * Applies a `messages.removed` push to the thread's state (Section 4.6.2): the thread stays
     * listable as `read on phone` or `dismissed` (unread count zero) until keep expiry or AV-16
     * clearing; a removal caused by our own `messages.mark_read` records no phone-read event.
     */
    private fun applyRemovedLocked(rec: InboxThread, reason: PhoneRemovedReason, removedByUs: Boolean): RemovedEvent? {
        when (reason) {
            PhoneRemovedReason.READ -> {
                val duplicate = rec.state == ThreadState.HANDLED_ON_PHONE
                if (rec.state != ThreadState.REPLIED) rec.state = ThreadState.HANDLED_ON_PHONE
                return if (removedByUs || duplicate) null else RemovedEvent.Read(rec.ref)
            }
            PhoneRemovedReason.DISMISSED -> {
                val duplicate = rec.state == ThreadState.DISMISSED
                if (rec.state != ThreadState.REPLIED) rec.state = ThreadState.DISMISSED
                return if (duplicate) null else RemovedEvent.Dismissed(rec.ref)
            }
            PhoneRemovedReason.REPLIED -> {
                rec.state = ThreadState.REPLIED
                return null
            }
            PhoneRemovedReason.OTHER -> {
                if (rec.state == ThreadState.NEW || rec.state == ThreadState.NOTIFIED || rec.state == ThreadState.PLAYED) {
                    rec.state = ThreadState.HANDLED_ON_PHONE
                }
                return null
            }
        }
    }

    /** The inbox as the queue's execution sees it. */
    private fun inboxView(): ExchangeInbox = object : ExchangeInbox {
        override fun chat(chatKey: String): ChatSnapshot? {
            val ref = EntityRef.parseOrNull(chatKey) ?: return null
            val snapshot = synchronized(lock) {
                pruneExpiredLocked(phoneTime.phoneNowMs())
                if (!allowsMessages()) return@synchronized null
                threadsByRef[ref]?.let(::chatSnapshotLocked)
            }
            reportExpired()
            return snapshot
        }

        override fun onAnnounced(chatKey: String, messageIds: Set<String>) =
            withThread(chatKey) { rec -> announceLocked(rec.ref, messageIds) }

        override fun onMuteChosen(chatKey: String, scope: MuteScope, duration: MuteDuration) {
            val ref = EntityRef.parseOrNull(chatKey) ?: return
            muteFromStrip(ref, scope, duration)
        }

        override fun onPresented(chatKey: String, messageIds: Set<String>) = withThread(chatKey) { rec ->
            val newest = rec.messages.filter { it.id in messageIds }.maxOfOrNull { it.seq } ?: return@withThread
            rec.presentedSeq = maxOf(rec.presentedSeq, newest)
        }

        override fun onReadOut(chatKey: String, readIds: Set<String>, playedIds: Set<String>) {
            var played: PlayedRead? = null
            withThread(chatKey) { rec ->
                markPlayedLocked(rec, playedIds)
                advancePlayedStateLocked(rec)
                val texts = rec.messages.filter { it.id in readIds }.map { it.text }
                played = PlayedRead(rec.ref, texts, displaySenderLocked(rec))
            }
            val done = played ?: return
            recordPlayedEvent(done.ref, done.texts, done.sender)
        }

        override fun markReadOnPhone(chatKey: String) {
            var threadId: String? = null
            withThread(chatKey) { rec -> if (rec.canMarkRead && allPlayedLocked(rec)) threadId = rec.threadId }
            threadId?.let { this@MessagesService.markReadOnPhone(it) }
        }

        override fun onDeclined(chatKey: String, messageIds: Set<String>) = withThread(chatKey) { rec ->
            markPlayedLocked(rec, messageIds)
            advancePlayedStateLocked(rec)
        }

        override fun onRefused(chatKey: String) {
            EntityRef.parseOrNull(chatKey)?.let(::markDismissed)
        }

        override fun onFloorChanged(chatKey: String?) = this@MessagesService.onFloorChanged(chatKey)

        override fun formatTime(atMs: Long): String? = this@MessagesService.formatTime(atMs)
    }

    private fun withThread(chatKey: String, block: (InboxThread) -> Unit) {
        val ref = EntityRef.parseOrNull(chatKey) ?: return
        synchronized(lock) { threadsByRef[ref]?.let(block) }
    }

    private fun chatSnapshotLocked(rec: InboxThread): ChatSnapshot = ChatSnapshot(
        ref = rec.ref,
        sender = displaySenderLocked(rec),
        appLabel = rec.appLabel,
        isGroup = rec.group,
        title = rec.title,
        canReply = rec.canReply,
        senderName = rec.senderName,
        senderNumber = rec.senderNumber,
        senderE164 = rec.senderE164,
        isSilentGroup = rec.group && settings.messagesGroups() == MessagesGroups.SILENT,
        messages = rec.messages.map {
            ChatMessage(it.id, it.from, it.text, it.tsMs, it.truncated, it.media, it.played)
        },
        isMuted = mutes.isMuted(identityLocked(rec)),
    )

    private fun applyMetaLocked(rec: InboxThread, thread: PhoneMessageThread) {
        rec.app = thread.app.trim()
        rec.appLabel = ContextSanitizer.clean(thread.appLabel.trim().ifEmpty { thread.app.trim() }, ContextSanitizer.MAX_NAME_CHARS)
        rec.group = thread.group
        rec.title = ContextSanitizer.clean(thread.title.trim(), ContextSanitizer.MAX_TITLE_CHARS)
        thread.sender?.name?.trim()?.takeIf { it.isNotEmpty() }?.let {
            rec.senderName = ContextSanitizer.clean(it, ContextSanitizer.MAX_NAME_CHARS)
        }
        thread.sender?.number?.trim()?.takeIf { it.isNotEmpty() }?.let { rec.senderNumber = it }
        thread.sender?.e164?.trim()?.takeIf { it.isNotEmpty() }?.let { rec.senderE164 = it }
        rec.canReply = thread.canReply
        rec.canMarkRead = thread.canMarkRead
    }

    private fun displaySenderLocked(rec: InboxThread): String {
        if (rec.group) return ContextSanitizer.clean(rec.title, ContextSanitizer.MAX_NAME_CHARS)
        rec.senderName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        rec.messages.lastOrNull()?.from?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        ContextSanitizer.clean(rec.title, ContextSanitizer.MAX_NAME_CHARS).takeIf { it.isNotEmpty() }?.let { return it }
        return rec.senderNumber.orEmpty()
    }

    private fun snapshotLocked(rec: InboxThread, includeMessages: Boolean, turnId: Long): Entity.Thread {
        val unread = if (rec.state == ThreadState.NEW || rec.state == ThreadState.NOTIFIED) {
            rec.messages.count { !it.played }
        } else {
            0
        }
        val messages = if (includeMessages) {
            rec.messages.map {
                Entity.Message(
                    sender = ContextSanitizer.name(it.from),
                    text = it.text,
                    atMs = it.tsMs,
                )
            }
        } else {
            emptyList()
        }
        return Entity.Thread(
            ref = rec.ref,
            level = EntityLevel.DETAIL,
            provenance = Provenance(TOOL_NAME, BACKEND, turnId),
            sender = ContextSanitizer.name(displaySenderLocked(rec)),
            app = rec.appLabel,
            isGroup = rec.group,
            groupTitle = if (rec.group) ContextSanitizer.title(rec.title).takeIf { it.isNotEmpty() } else null,
            unreadCount = unread,
            lastAtMs = rec.lastAtMs.takeIf { it > 0L },
            state = rec.state.wire,
            messages = messages,
        )
    }

    private fun allocateRefLocked(threadId: String): EntityRef {
        val ordinal = ++nextThreadOrdinal
        val ref = EntityRef.of(EntityKind.THREAD, ordinal)
        refByThreadId[threadId] = ref
        return ref
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val keepMs = settings.messagesKeepMin().coerceAtLeast(1) * 60_000L
        val iterator = threadsByRef.values.iterator()
        while (iterator.hasNext()) {
            val rec = iterator.next()
            // The ref stays mapped for the conversation: a thread that posts again after its
            // keep expiry reuses the same t<n>, so refs stay stable within the conversation.
            if (nowMs - maxOf(rec.lastAtMs, rec.keptFromMs) <= keepMs) continue
            iterator.remove()
            expired.add(Expired(rec.ref, emptyList()))
        }
    }

    private fun formatTime(atMs: Long): String? =
        if (atMs <= 0L) null else TIME_FORMAT.format(Instant.ofEpochMilli(atMs).atZone(phoneTime.calendarZone()))

    private fun recordEvent(line: String, atMs: Long, origin: ContentOrigin) {
        if (!allowsMessages() || isCarOff()) return
        engine.get().recordSurfaceEvent(ConversationEvent.of(line, atMs, origin))
    }

    @Suppress("TooGenericExceptionCaught") // a failing collector must not kill the other inbox listeners
    private fun safely(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "messages listener failed: ${error.javaClass.simpleName}")
        }
    }

    private data class MessageKey(val threadId: String, val tsMs: Long, val text: String)

    /** [key] holds the text and never leaves this class; the queue only sees [id]. */
    private class StoredMessage(
        val seq: Long,
        val key: MessageKey,
        val tsMs: Long,
        val from: String,
        val text: String,
        val truncated: Boolean,
        val media: PhoneMedia?,
        var played: Boolean,
    ) {
        val id: String = "m$seq"

        /** A strip showed it; an unannounced message of a chat muted now is held (M-6). */
        var announced = false

        /** What the two-hour clearing counts from. */
        var receivedMs: Long = tsMs
    }

    /** A message without its text, for what must outlive the inbox content. */
    private data class MessageMark(val threadId: String, val tsMs: Long, val textHash: Int)

    private class InboxThread(val ref: EntityRef, val threadId: String) {
        var app: String = ""
        var appLabel: String = ""
        var group: Boolean = false
        var title: String = ""
        var senderName: String? = null
        var senderNumber: String? = null
        var senderE164: String? = null
        var canReply: Boolean = false
        var canMarkRead: Boolean = false
        val messages = ArrayList<StoredMessage>()
        var state: ThreadState = ThreadState.NEW
        var lastAtMs: Long = 0L

        /** When a catch-up last delivered into this chat; its keep time runs from then. */
        var keptFromMs: Long = 0L

        /** [StoredMessage.seq] of the newest message a read-out started on; 0 before the first. */
        var presentedSeq: Long = 0L
    }

    private data class NewMessageBatch(
        val ref: EntityRef,
        val sender: String,
        val appLabel: String,
        val group: Boolean,
        val messageCount: Int,
        val lastAtMs: Long,
        val texts: List<String>,
        val messageIds: Set<String>,
    )

    /** One summary or single strip of earlier messages, at [atMs] on the phone clock. */
    private class EarlierPresentation(
        val isCatchUp: Boolean,
        val atMs: Long,
        val batches: List<NewMessageBatch>,
    ) {
        /** A later summary covers these chats, so this one is not shown any more. */
        @Volatile
        var isSuperseded = false
    }

    private data class BacklogBatch(
        val count: Int,
        val senders: List<String>,
        /** [senders] as event lines name them. */
        val modelSenders: List<String>,
        val refs: List<EntityRef>,
        val texts: List<String>,
        val messageIds: Set<String>,
        val latestMs: Long,
    )

    /** [messageIds] is empty when the whole chat aged out. */
    private class Expired(val ref: EntityRef, val messageIds: List<String>)

    private class PlayedRead(val ref: EntityRef, val texts: List<String>, val sender: String)

    private class Removal(
        val ref: EntityRef,
        val applied: RemovedEvent?,
        val isOwnEcho: Boolean,
        val keepsState: Boolean,
        val messageIds: List<String>,
    )

    private sealed interface RemovedEvent {
        data class Read(val ref: EntityRef) : RemovedEvent
        data class Dismissed(val ref: EntityRef) : RemovedEvent
    }

    private companion object {
        const val TAG = "MessagesService"
        const val TOOL_NAME = "messages"
        const val BACKEND = "messages_inbox"
        const val MAX_EVENT_TEXT_CHARS = 500
        const val NANOS_PER_MILLI = 1_000_000L
        const val MINUTE_MS = 60_000L

        /** The longest age `messages.active` takes. */
        const val MAX_CATCH_UP_MIN = 1_440L
        const val MARK_KEEP_MS = MAX_CATCH_UP_MIN * MINUTE_MS
        const val CATCH_UP_ATTEMPTS = 3
        const val CATCH_UP_RETRY_MS = 30_000L

        /** How long before a catch-up request a message still counts as arriving with it. */
        const val AROUND_REQUEST_MS = 60_000L

        /** The backlog and the catch-up of one session, retries included, fall within this. */
        const val MERGE_EARLIER_MS = 2 * MINUTE_MS

        val PLAYBACK_STATES = setOf(ThreadState.NEW, ThreadState.NOTIFIED, ThreadState.PLAYED)
        val HANDLED_STATES = setOf(ThreadState.DISMISSED, ThreadState.HANDLED_ON_PHONE)

        val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    }
}
