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
import kotlinx.coroutines.launch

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
     * Starts collecting `messages.posted`, `messages.removed` and `messages.active` and registers
     * for AV-16 clearing. Idempotent; without a [scope] only the clearing registration is made.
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
    }

    /**
     * Returns the unplayed, undismissed threads for `<context unread>`, oldest chats first
     * (MSG-17); while a chat has the floor only that one (Q-13). Keep-unread expiry is judged on
     * the phone clock, not on [nowMs], so a caller with a wrong clock can never delete the inbox
     * (D-4).
     */
    override fun unread(nowMs: Long): List<Entity.Thread> = unreadThreads(exchange.floorChatKey)

    override fun unreadOfAllChats(nowMs: Long): List<Entity.Thread> = unreadThreads(onlyRef = null)

    private fun unreadThreads(onlyRef: String?): List<Entity.Thread> {
        val threads = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            if (!allowsMessages()) return@synchronized emptyList()
            threadsByRef.values
                .filter { it.state == ThreadState.NEW || it.state == ThreadState.NOTIFIED }
                .filter { onlyRef == null || it.ref.value == onlyRef }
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
            rec.messages.forEach { it.played = true }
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
                .forEach { it.played = true }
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

    /** Drops messages and de-duplication keys older than [maxAgeMs] (two hours). */
    override fun pruneLinkContent(nowWallMs: Long, maxAgeMs: Long) {
        synchronized(lock) {
            val iterator = threadsByRef.values.iterator()
            while (iterator.hasNext()) {
                val rec = iterator.next()
                val removed = rec.messages.filter { nowWallMs - it.tsMs > maxAgeMs }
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
            seenKeys.removeIf { key -> nowWallMs - key.tsMs > maxAgeMs }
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
        val lastOff = settings.lastOffPhoneMs()
        val batch = synchronized(lock) { ingestLocked(thread, lastOff, backlog = false) } ?: return
        notifyNew(batch)
    }

    private fun onActive(threads: List<PhoneMessageThread>) {
        if (!allowsMessages() || isCarOff()) return
        if (settings.messagesBacklogMin() <= 0) return
        val lastOff = settings.lastOffPhoneMs()
        val result = synchronized(lock) {
            var total = 0
            val senders = LinkedHashSet<String>()
            val modelSenders = LinkedHashSet<String>()
            val refs = LinkedHashSet<EntityRef>()
            val texts = ArrayList<String>()
            var latestMs = 0L
            for (thread in threads) {
                val batch = backlogBatchLocked(thread, lastOff) ?: continue
                total += batch.messageCount
                senders += batch.sender.ifBlank { "?" }
                modelSenders += modelName(batch).ifBlank { "?" }
                refs += batch.ref
                texts += batch.texts
                latestMs = maxOf(latestMs, batch.lastAtMs)
            }
            BacklogBatch(total, senders.toList(), modelSenders.toList(), refs.toList(), texts, latestMs)
        }
        if (result.count <= 0) return
        notifyBacklog(result)
    }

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
        val eligible = storeMessagesLocked(thread, rec, lastOff)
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

    private fun storeMessagesLocked(
        thread: PhoneMessageThread,
        rec: InboxThread,
        lastOff: Long?,
    ): List<StoredMessage> {
        val eligible = ArrayList<StoredMessage>()
        for (message in thread.messages.sortedBy { it.tsMs }) {
            val key = MessageKey(thread.threadId, message.tsMs, message.text)
            if (!seenKeys.add(key)) continue
            val seenBeforeOff = lastOff != null && message.tsMs <= lastOff
            // Keep the raw sender here for the strip and speech (they may show the full number);
            // every model-facing view masks it through ContextSanitizer.name.
            val from = ContextSanitizer.clean(
                message.from.ifBlank { thread.sender?.name ?: thread.title },
                ContextSanitizer.MAX_NAME_CHARS,
            )
            val stored = StoredMessage(
                seq = seq.incrementAndGet(),
                key = key,
                tsMs = message.tsMs,
                from = from,
                text = message.text,
                truncated = message.truncated,
                media = message.media,
                played = seenBeforeOff,
            )
            rec.messages.add(stored)
            rec.lastAtMs = maxOf(rec.lastAtMs, message.tsMs)
            if (!seenBeforeOff) eligible.add(stored)
        }
        return eligible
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
        )

    private fun notifyNew(batch: NewMessageBatch) {
        if (!allowsMessages() || isCarOff()) return
        // "Ignore" keeps the group out of the queue: no strip, no question, no read-out.
        val isIgnored = batch.group && settings.messagesGroups() == MessagesGroups.IGNORE
        if (!isIgnored) exchange.onArrived(batch.ref.value)
        whenPresentable(batch.ref.value) { recordNewEvent(batch) }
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

    private fun notifyBacklog(batch: BacklogBatch) {
        if (!allowsMessages() || isCarOff()) return
        val modelSenders = batch.modelSenders.joinToString(",")
        val base = ConversationEvents.backlogMessages(batch.count, modelSenders)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, batch.texts, null)
            else -> base
        }
        val atMs = phoneTime.phoneNowMs()
        whenPresentable(null) { recordEvent(line, atMs, eventOrigin(base, line)) }
        val spec = StripSpec.earlierMessages(
            settings = settings,
            sender = batch.senders.joinToString(", "),
            screenSender = batch.modelSenders.joinToString(", "),
            count = batch.count,
            time = formatTime(batch.latestMs),
            ref = null,
            onPlay = ({ playBacklog(batch.refs) }),
            onDismiss = ({ batch.refs.forEach { dismiss(it) } }),
            onExpire = ({}),
        )
        whenPresentable(null) { notifier.show(spec) }
        if (settings.messagesAutoRead()) batch.refs.forEach { exchange.onArrived(it.value) }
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
        rec.messages.filter { it.id in ids }.forEach { it.played = true }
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
        outcome.applied?.let(::recordRemovedEvent)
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
            if (nowMs - rec.lastAtMs <= keepMs) continue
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
    }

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
    )

    private data class BacklogBatch(
        val count: Int,
        val senders: List<String>,
        /** [senders] as event lines name them. */
        val modelSenders: List<String>,
        val refs: List<EntityRef>,
        val texts: List<String>,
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

        val PLAYBACK_STATES = setOf(ThreadState.NEW, ThreadState.NOTIFIED, ThreadState.PLAYED)
        val HANDLED_STATES = setOf(ThreadState.DISMISSED, ThreadState.HANDLED_ON_PHONE)

        val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    }
}
