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
import com.bydmate.app.assistant.initiative.Initiative
import com.bydmate.app.assistant.initiative.InitiativeEngine
import com.bydmate.app.assistant.initiative.InitiativeKind
import com.bydmate.app.assistant.initiative.InitiativePriority
import com.bydmate.app.assistant.initiative.InitiativeReadOut
import com.bydmate.app.assistant.ports.MessagesPort
import com.bydmate.app.assistant.ports.PhoneTimeSource
import com.bydmate.app.assistant.ports.ReplyTarget
import com.bydmate.app.assistant.ports.ThreadMessageLine
import com.bydmate.app.assistant.stage.MessageReadOutStart
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.assistant.capabilities.messages.MessageTextCleanup
import com.bydmate.app.phonelink.LinkContentGate
import com.bydmate.app.phonelink.LinkContentHolder
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.phonelink.PhoneMessageThread
import com.bydmate.app.phonelink.PhoneMessagesRemoved
import com.bydmate.app.phonelink.PhoneRemovedReason
import com.bydmate.app.ui.assistant.strip.Notifier
import com.bydmate.app.ui.assistant.strip.StripSpec
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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
 * The head unit's messages inbox and read-out driver (Section 4.6, AV-16, AV-18).
 *
 * Threads live in memory only: `messages.posted` adds new messages, `messages.removed` drops a
 * thread whose phone notification left, and the connect-time `messages.active` catch-up becomes
 * one earlier-messages summary. Messages are de-duplicated by thread, time and text across
 * reconnects and against `messages.active`. Messages with `ts_ms` at or before the last
 * ignition-off (its phone-clock stamp) are inserted as seen (listable, no strip, no chime and no
 * "not played" event).
 *
 * Every thread gets one ref `t<n>` for the service lifetime; entities are snapshots put into the
 * turn's [EntityStore] by the tools. [unread] feeds `<context unread>`. All phone content is
 * cleared by [clearLinkContent] through [LinkContentGate] (ignition off, 10 minutes link down,
 * unpairing) and by [pruneLinkContent] when older than two hours; threads also expire after
 * `messages_keep_min`.
 *
 * A read-out is spoken through [Stage.announceMessageReadOut] with a `sender · app` dialog
 * placeholder (the message text never shows on screen), marked played, recorded as an event,
 * optionally marked read on the phone (`messages_play_marks_read`) and followed by a template
 * SYSTEM `message_played` turn asking "Reply?". Automatic reading (`messages_auto_read`) submits
 * the same read-out as a P1 initiative so the hold rules decide when it is spoken; queued
 * read-outs are cancelled when the inbox is cleared (AV-16).
 *
 * Strip batches carry the sender, app, count and time only; the link contract sends no app
 * icon, so the strip's optional icon slot stays empty.
 */
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // one inbox service: ingestion, strip, read-out and clearing
class MessagesService internal constructor(
    private val settings: AssistantSettings,
    private val linkMessages: LinkMessagesSource,
    private val notifier: Notifier,
    private val stage: Stage,
    private val contentGate: LinkContentGate,
    private val engine: Provider<AssistantEngine>,
    private val initiatives: Provider<InitiativeEngine>,
    private val scope: CoroutineScope? = null,
    /** Phone-aligned clock (D-4): message timestamps, keep-unread expiry and last-off compare in phone time (LNK-7/MSG-06). */
    private val phoneTime: PhoneTimeSource,
    /**
     * Off-switch policy (D-1): when messages are off nothing is ingested, stripped, chimed,
     * auto-read, listed, returned in `<context unread>` or recorded in events. Null treats
     * messages as allowed for direct test calls; Hilt always injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
) : MessagesPort, UnreadThreadsSource, LinkContentHolder {

    /** True while the driver allows phone messages (D-1). */
    internal fun allowsMessages(): Boolean = phoneContent?.allows(PhoneContentKind.MESSAGES) ?: true

    private val lock = Any()
    private val startLock = Any()
    private val phrases = PhraseCatalog()
    private val seq = AtomicLong()

    @Volatile
    private var started = false

    private val threadsByRef = LinkedHashMap<EntityRef, InboxThread>()
    private val refByThreadId = HashMap<String, EntityRef>()
    private val seenKeys = HashSet<MessageKey>()
    private val markedReadByUs = HashSet<String>()
    private val messageInitiativeIds = LinkedHashSet<String>()
    /** Ids registered but possibly not yet submitted; removing one revokes that submit. */
    private val pendingSubmitIds = HashSet<String>()
    private val autoReadIdByRef = HashMap<EntityRef, String>()
    private val autoReadInFlightByRef = HashMap<EntityRef, String>()
    private val autoReadFollowUpRefs = HashSet<EntityRef>()
    private var nextThreadOrdinal = 0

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
     * (MSG-17). Keep-unread expiry is judged on the phone clock, not on [nowMs], so a caller
     * with a wrong clock can never delete the inbox (D-4).
     */
    override fun unread(nowMs: Long): List<Entity.Thread> = synchronized(lock) {
        pruneExpiredLocked(phoneTime.phoneNowMs())
        if (!allowsMessages()) return@synchronized emptyList()
        threadsByRef.values
            .filter { it.state == ThreadState.NEW || it.state == ThreadState.NOTIFIED }
            .sortedWith(compareBy<InboxThread> { it.lastAtMs }.thenBy { it.ref.value })
            .map { snapshotLocked(it, includeMessages = false, turnId = 0L) }
    }

    /**
     * Lists the inbox threads newest first, putting each snapshot into [entities] so cards and
     * later refs resolve. Threads older than `messages_keep_min` are dropped first.
     */
    override fun list(entities: EntityStore, turnId: Long): List<Entity.Thread> = synchronized(lock) {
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

    /** Returns the current snapshot of [ref], puts it into [entities], or null when it isn't in the inbox. */
    override fun resolve(ref: EntityRef, entities: EntityStore, turnId: Long): Entity.Thread? = synchronized(lock) {
        pruneExpiredLocked(phoneTime.phoneNowMs())
        if (!allowsMessages()) return@synchronized null
        val rec = threadsByRef[ref] ?: return@synchronized null
        val entity = snapshotLocked(rec, includeMessages = true, turnId = turnId)
        entities.put(entity)
        entity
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
        }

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
    }

    /**
     * Speaks thread [ref]'s unplayed messages aloud (or its stored messages when nothing is
     * unplayed). Once the audio finished, marks them played, records the `played` event, marks
     * the thread read on the phone when `messages_play_marks_read` is on and asks "Reply?"
     * through a template SYSTEM turn; an interrupted read-out stays unread. Returns false when
     * [ref] isn't in the inbox, no readable text remains, or the Stage could not speak the
     * read-out (spoken output off); in those cases nothing is marked played and no event is
     * recorded. True means the read-out was handed to the Stage for speech.
     */
    override fun readAloud(ref: EntityRef): Boolean = readAloudAll(listOf(ref), skipHandled = false)

    /**
     * Speaks several threads in order as one read-out, for the earlier-messages summary strip
     * (Section 4.6.1): each thread keeps its own read-out frame and length cap. Play
     * ([interruptFirst]) interrupts a running turn or read-out first (MSG-03); handled threads
     * are skipped when [skipHandled]. When no thread is left to read (handled or expired) nothing
     * is interrupted and Play only removes the stale strips. Nothing speakable announces
     * `PhraseCatalog.nothingToReadAloud` (MSG-15), and a missing forced offline voice announces
     * `PhraseCatalog.offlineVoiceMissing` (SET-12). Returns false when none of the threads has
     * readable messages or the Stage could not speak.
     */
    private fun readAloudAll(
        refs: List<EntityRef>,
        skipHandled: Boolean = true,
        interruptFirst: Boolean = false,
    ): Boolean {
        if (!allowsMessages()) return false
        val plans = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            readPlansLocked(refs, skipHandled)
        }
        if (plans.isEmpty()) {
            if (interruptFirst) refs.forEach(::hideMessageStrip)
            return false
        }
        if (interruptFirst) stage.interruptForMessagePlay()
        val language = settings.voiceLanguage()
        val readable = readablePlans(plans, language)
        if (readable.isEmpty()) {
            // MSG-15: nothing speakable remains (for example only emojis); say so instead of silence.
            runCatching { stage.announceAppPhrase(phrases.nothingToReadAloud(language)) }
            return false
        }
        return announceReadOut(readable, language)
    }

    private fun readPlansLocked(refs: List<EntityRef>, skipHandled: Boolean): List<ReadPlan> =
        refs.mapNotNull { ref ->
            val rec = threadsByRef[ref] ?: return@mapNotNull null
            if (skipHandled && (rec.state == ThreadState.DISMISSED || rec.state == ThreadState.HANDLED_ON_PHONE)) {
                return@mapNotNull null
            }
            val unplayed = rec.messages.filter { !it.played }
            val target = if (skipHandled) unplayed else unplayed.ifEmpty { rec.messages }
            if (target.isEmpty()) null else readPlanLocked(rec, target)
        }

    private fun readablePlans(plans: List<ReadPlan>, language: VoiceLanguage): List<Pair<ReadPlan, ReadOutText>> =
        plans.mapNotNull { plan ->
            val text = buildReadOut(plan, language)
            if (text.spoken.isBlank()) null else plan to text
        }

    private fun announceReadOut(readable: List<Pair<ReadPlan, ReadOutText>>, language: VoiceLanguage): Boolean {
        val spoken = readable.joinToString(" ") { it.second.spoken }
        val displayed = readable.map { it.second.displayed }.distinct().joinToString(", ")
        val committedDone = AtomicBoolean(false)
        // A message replaced by the "another alphabet" phrase was never read: it stays unread.
        val readPlans = readable.filterNot { it.second.anotherAlphabet }.map { it.first }
        val onDrained = {
            if (committedDone.compareAndSet(false, true)) {
                val committed = commitReadOuts(readPlans)
                committed.forEach { plan ->
                    recordPlayedEvent(plan.ref, plan.messages.map { it.text }, plan.sender)
                    if (settings.messagesPlayMarksRead() && plan.canMarkRead) markReadOnPhone(plan.threadId)
                }
                committed.filter { it.canReply }.lastOrNull()?.let(::askReply)
            }
        }
        return when (stage.announceMessageReadOutOutcome(spoken, displayed, onDrained = onDrained)) {
            MessageReadOutStart.STARTED -> true
            MessageReadOutStart.OFFLINE_VOICE_MISSING -> {
                // SET-12: tell the driver instead of silently falling back to an online voice.
                announceOfflineVoiceMissing(language)
                false
            }
            MessageReadOutStart.SPEECH_UNAVAILABLE -> {
                // SET-12: with the offline voice forced, a read-out that could not start means the
                // local voice is unavailable; announce it rather than staying silent. With spoken
                // output off nothing is missing.
                if (settings.messagesOfflineVoice() && settings.ttsEnabled()) announceOfflineVoiceMissing(language)
                false
            }
        }
    }

    /** SET-12: announces that the forced offline voice is missing; the phrase never carries message text. */
    private fun announceOfflineVoiceMissing(language: VoiceLanguage) {
        runCatching { stage.announceAppPhrase(phrases.offlineVoiceMissing(language)) }
    }

    /**
     * Marks the announced read-out plans played, dropping any thread cleared while speech
     * started. A thread becomes [ThreadState.PLAYED] only when all its messages are played, so
     * a message that arrived during the announcement stays unread.
     */
    private fun commitReadOuts(plans: List<ReadPlan>): List<ReadPlan> = synchronized(lock) {
        plans.mapNotNull { plan ->
            val rec = threadsByRef[plan.ref] ?: return@mapNotNull null
            markPlayedLocked(rec, plan.messages.map { it.key }.toSet())
            advancePlayedStateLocked(rec)
            plan
        }
    }

    private fun markPlayedLocked(rec: InboxThread, keys: Set<MessageKey>): Boolean {
        var changed = false
        for (message in rec.messages) {
            if (message.key !in keys || message.played) continue
            message.played = true
            changed = true
        }
        return changed
    }

    private fun advancePlayedStateLocked(rec: InboxThread) {
        if (rec.state in PLAYBACK_STATES && rec.messages.all { it.played }) {
            rec.state = ThreadState.PLAYED
        }
    }

    private fun allPlayedLocked(rec: InboxThread): Boolean =
        rec.messages.isNotEmpty() && rec.messages.all { it.played }

    /**
     * Dismisses thread [ref] from the screen and unread list and records the `dismissed` event:
     * the thread stays in the inbox with state [ThreadState.DISMISSED] (listable, unread count
     * zero) until keep expiry or AV-16 clearing. Returns false when [ref] isn't in the inbox.
     */
    override fun dismiss(ref: EntityRef): Boolean {
        if (!allowsMessages()) return false
        val first = synchronized(lock) {
            pruneExpiredLocked(phoneTime.phoneNowMs())
            val rec = threadsByRef[ref] ?: return@synchronized null
            rec.messages.forEach { it.played = true }
            val changed = rec.state != ThreadState.DISMISSED
            if (rec.state != ThreadState.REPLIED) rec.state = ThreadState.DISMISSED
            changed
        } ?: return false
        hideMessageStrip(ref)
        if (first) recordEvent(ConversationEvents.messageDismissed(ref), phoneTime.phoneNowMs(), ContentOrigin.PHONE)
        return true
    }

    /** Marks thread [ref] replied after a successful `messages.reply`; clears its unread count. */
    override fun markReplied(ref: EntityRef): Boolean {
        val marked = synchronized(lock) {
            if (!allowsMessages()) return@synchronized false
            val rec = threadsByRef[ref] ?: return@synchronized false
            rec.messages.forEach { it.played = true }
            rec.state = ThreadState.REPLIED
            true
        }
        if (marked) hideMessageStrip(ref)
        return marked
    }

    /**
     * Drops all inbox content (ignition off, 10 minutes link down, unpairing, messages switched
     * off) and its queued read-outs, and stops a read-out phrase that is still speaking (plan
     * D-1/MSG-02): message bodies never keep playing after the content was cleared. The stopped
     * read-out stays unread (MSG-03).
     */
    override fun clearLinkContent() {
        val ids = synchronized(lock) {
            threadsByRef.clear()
            refByThreadId.clear()
            seenKeys.clear()
            markedReadByUs.clear()
            autoReadIdByRef.clear()
            autoReadInFlightByRef.clear()
            autoReadFollowUpRefs.clear()
            val queued = messageInitiativeIds.toList()
            messageInitiativeIds.clear()
            pendingSubmitIds.clear()
            queued
        }
        hideAllMessageStrips()
        runCatching { stage.stopMessageReadOut() }
            .onFailure { error -> Log.w(TAG, "read-out stop failed: ${error.javaClass.simpleName}") }
        ids.forEach { id ->
            runCatching { initiatives.get().cancel(id, REASON_LINK_CONTENT_CLEARED) }
                .onFailure { error -> Log.w(TAG, "read-out cancel failed: ${error.javaClass.simpleName}") }
        }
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
                    if (refByThreadId[rec.threadId] == rec.ref) refByThreadId.remove(rec.threadId)
                } else {
                    rec.lastAtMs = rec.messages.maxOf { it.tsMs }
                }
            }
            seenKeys.removeIf { key -> nowWallMs - key.tsMs > maxAgeMs }
        }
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
            val refs = LinkedHashSet<EntityRef>()
            val texts = ArrayList<String>()
            var latestMs = 0L
            for (thread in threads) {
                val batch = backlogBatchLocked(thread, lastOff) ?: continue
                total += batch.messageCount
                senders += batch.sender.ifBlank { "?" }
                refs += batch.ref
                texts += batch.texts
                latestMs = maxOf(latestMs, batch.lastAtMs)
            }
            BacklogBatch(total, senders.toList(), refs.toList(), texts, latestMs)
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
        val before = rec.messages.size
        val eligible = storeMessagesLocked(thread, rec, lastOff)
        if (rec.messages.size > before) markedReadByUs.remove(thread.threadId)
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
            val stored = StoredMessage(key, message.tsMs, from, message.text, played = seenBeforeOff)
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
            unreadCount = rec.messages.count { !it.played },
            lastAtMs = rec.lastAtMs,
            texts = eligible.map { it.text },
        )

    private fun notifyNew(batch: NewMessageBatch) {
        if (!allowsMessages() || isCarOff()) return
        val groupMode = if (batch.group) settings.messagesGroups() else MessagesGroups.SHOW
        if (batch.group && groupMode == MessagesGroups.IGNORE) {
            // "Ignore" suppresses both the strip and automatic reading for the group.
            recordNewEvent(batch)
            return
        }
        // No app icon on the strip: the link contract sends labels only, not icons.
        val spec = StripSpec.message(
            settings = settings,
            sender = batch.sender,
            app = batch.appLabel,
            count = batch.unreadCount,
            time = formatTime(batch.lastAtMs),
            ref = batch.ref.value,
            onPlay = ({ readAloudAll(listOf(batch.ref), skipHandled = false, interruptFirst = true) }),
            onDismiss = ({ dismiss(batch.ref) }),
            onExpire = ({}),
            throttleChime = batch.group,
        )
        val effective = if (batch.group && groupMode == MessagesGroups.SILENT) spec.copy(chime = false) else spec
        notifier.show(effective)
        recordNewEvent(batch)
        if (settings.messagesAutoRead()) submitAutoRead(batch.ref)
    }

    private fun recordNewEvent(batch: NewMessageBatch) {
        val base = ConversationEvents.newMessage(batch.ref, ContextSanitizer.name(batch.sender), batch.appLabel)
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
        val modelSenders = batch.senders.joinToString(",") { ContextSanitizer.name(it) }
        val base = ConversationEvents.backlogMessages(batch.count, modelSenders)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, batch.texts, null)
            else -> base
        }
        recordEvent(line, phoneTime.phoneNowMs(), eventOrigin(base, line))
        val spec = StripSpec.earlierMessages(
            settings = settings,
            sender = batch.senders.joinToString(", "),
            count = batch.count,
            time = formatTime(batch.latestMs),
            ref = null,
            onPlay = ({ readAloudAll(batch.refs, interruptFirst = true) }),
            onDismiss = ({ batch.refs.forEach { dismiss(it) } }),
            onExpire = ({}),
        )
        notifier.show(spec)
        if (settings.messagesAutoRead()) batch.refs.forEach(::submitAutoRead)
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

    private fun submitAutoRead(ref: EntityRef) {
        if (!allowsMessages()) return
        val plan = synchronized(lock) {
            val rec = threadsByRef[ref] ?: return@synchronized null
            if (rec.state == ThreadState.DISMISSED || rec.state == ThreadState.HANDLED_ON_PHONE) {
                return@synchronized null
            }
            val target = rec.messages.filter { !it.played }
            if (target.isEmpty()) return@synchronized null
            readPlanLocked(rec, target)
        } ?: return
        val language = settings.voiceLanguage()
        val text = buildReadOut(plan, language)
        if (text.anotherAlphabet || text.spoken.isBlank()) return
        val keys = plan.messages.map { it.key }.toSet()
        val id = "auto-read-${ref.value}-${seq.incrementAndGet()}"
        val initiative = Initiative(
            id = id,
            kind = InitiativeKind.MESSAGE_READING,
            text = "",
            priority = InitiativePriority.P1,
            readOut = InitiativeReadOut(
                spoken = text.spoken,
                displayed = text.displayed,
                onDelivered = { silent -> completeAutoRead(ref, keys, id, silent) },
                isStillValid = { hasUnplayed(ref, keys) },
            ),
        )
        val engine = initiatives.get()
        if (!replacePendingAutoRead(ref, engine)) return
        synchronized(lock) {
            if (!hasUnplayedLocked(ref, keys)) return
            autoReadFollowUpRefs.remove(ref)
            autoReadIdByRef[ref] = id
            registerInitiativeLocked(id)
        }
        submitRegistered(engine, initiative)
    }

    private fun registerInitiativeLocked(id: String) {
        messageInitiativeIds.add(id)
        pendingSubmitIds.add(id)
    }

    /**
     * Submits a registered [initiative] without holding the inbox lock: the engine calls back into
     * the inbox, so submitting under the lock can deadlock. When the registration was revoked
     * meanwhile (inbox cleared or read-out superseded) the initiative is cancelled again, so
     * clearing never misses one (AV-16).
     */
    private fun submitRegistered(engine: InitiativeEngine, initiative: Initiative) {
        val accepted = engine.submit(initiative)
        val revoked = synchronized(lock) {
            val wasRevoked = !pendingSubmitIds.remove(initiative.id)
            if (!accepted) {
                messageInitiativeIds.remove(initiative.id)
                autoReadIdByRef.values.remove(initiative.id)
            }
            wasRevoked
        }
        if (!accepted || !revoked) return
        runCatching { engine.cancel(initiative.id, REASON_SUBMIT_REVOKED) }
            .onFailure { error -> Log.w(TAG, "revoked submit cancel failed: ${error.javaClass.simpleName}") }
    }

    /**
     * MSG-09: one pending auto-read per chat. A queued read-out is cancelled and replaced with
     * the current unplayed set; while audio is already being spoken the new message waits for a
     * follow-up read-out after that audio drains, so earlier messages are never repeated.
     */
    private fun replacePendingAutoRead(ref: EntityRef, engine: InitiativeEngine): Boolean {
        var previous: String? = null
        synchronized(lock) {
            val id = autoReadIdByRef[ref] ?: return true
            if (autoReadInFlightByRef[ref] == id) {
                autoReadFollowUpRefs.add(ref)
                return false
            }
            previous = id
            autoReadIdByRef.remove(ref)
            messageInitiativeIds.remove(id)
            pendingSubmitIds.remove(id)
        }
        val replacedId = previous ?: return true
        runCatching { engine.cancel(replacedId, REASON_AUTO_READ_SUPERSEDED) }
            .onFailure { error -> Log.w(TAG, "auto-read supersede failed: ${error.javaClass.simpleName}") }
        return true
    }

    private fun hasUnplayed(ref: EntityRef, keys: Set<MessageKey>): Boolean = synchronized(lock) {
        hasUnplayedLocked(ref, keys)
    }

    private fun hasUnplayedLocked(ref: EntityRef, keys: Set<MessageKey>): Boolean {
        val rec = threadsByRef[ref] ?: return false
        if (rec.state == ThreadState.DISMISSED || rec.state == ThreadState.HANDLED_ON_PHONE) return false
        return rec.messages.any { it.key in keys && !it.played }
    }

    private fun completeAutoRead(ref: EntityRef, keys: Set<MessageKey>, id: String, silent: Boolean) {
        if (!allowsMessages()) return
        if (silent) {
            finishAutoRead(ref, keys, id, silent = true)
            return
        }
        synchronized(lock) {
            if (autoReadIdByRef[ref] == id) autoReadInFlightByRef[ref] = id
        }
        // MSG-03: mark played, record and mark read only after the read-out audio finished; an
        // interrupted read-out never drains, so its messages stay unread. Its interrupted
        // callback clears the in-flight auto-read state instead, so a later auto-read is not
        // blocked and a queued follow-up can run (MSG-09).
        val attached = runCatching {
            stage.attachReadOutDrained(
                callback = { finishAutoRead(ref, keys, id, silent = false) },
                onInterrupted = { onAutoReadInterrupted(ref, id) },
            )
        }.getOrDefault(false)
        if (!attached) {
            synchronized(lock) {
                if (autoReadInFlightByRef[ref] == id) autoReadInFlightByRef.remove(ref)
            }
            scheduleAutoReadFollowUp(ref)
        }
    }

    /**
     * A read-out that stopped before draining (barge-in, session end, another phrase or messages
     * switched off) never marks its messages played (MSG-03); this clears the in-flight
     * auto-read state so future auto-reads are not blocked and a message that arrived meanwhile
     * still gets its follow-up read-out (MSG-09).
     */
    private fun onAutoReadInterrupted(ref: EntityRef, id: String) {
        if (!allowsMessages()) return
        synchronized(lock) {
            messageInitiativeIds.remove(id)
            if (autoReadInFlightByRef[ref] == id) autoReadInFlightByRef.remove(ref)
            if (autoReadIdByRef[ref] == id) autoReadIdByRef.remove(ref)
        }
        scheduleAutoReadFollowUp(ref)
    }

    private fun finishAutoRead(ref: EntityRef, keys: Set<MessageKey>, id: String, silent: Boolean) {
        if (!allowsMessages()) return
        val completed = completeAutoReadStateLocked(ref, keys, id) ?: return
        val done = completed.first
        recordPlayedEvent(ref, completed.second, done.sender)
        // Under "be quiet" the read-out was handled silently: marked played and recorded, but
        // nothing spoken, nothing marked read and no "Reply?" question (Section 4.8.4, MSG-19).
        if (!silent) markReadAndAskReply(done)
        scheduleAutoReadFollowUp(ref)
    }

    private fun scheduleAutoReadFollowUp(ref: EntityRef) {
        val again = synchronized(lock) { autoReadFollowUpRefs.remove(ref) }
        if (again && settings.messagesAutoRead()) submitAutoRead(ref)
    }

    private fun completeAutoReadStateLocked(
        ref: EntityRef,
        keys: Set<MessageKey>,
        id: String,
    ): Pair<ReadPlan, List<String>>? = synchronized(lock) {
        messageInitiativeIds.remove(id)
        if (autoReadIdByRef[ref] == id) autoReadIdByRef.remove(ref)
        if (autoReadInFlightByRef[ref] == id) autoReadInFlightByRef.remove(ref)
        val rec = threadsByRef[ref] ?: return@synchronized null
        if (!markPlayedLocked(rec, keys)) return@synchronized null
        advancePlayedStateLocked(rec)
        val plan = readPlanLocked(rec, emptyList()).copy(canMarkRead = rec.canMarkRead)
        val texts = rec.messages.filter { it.key in keys }.map { it.text }
        plan to texts
    }

    private fun markReadAndAskReply(plan: ReadPlan) {
        if (settings.messagesPlayMarksRead() && plan.canMarkRead) markReadOnPhone(plan.threadId)
        if (isReplyStillValid(plan.ref)) askReply(plan)
    }

    private fun recordPlayedEvent(ref: EntityRef, texts: List<String>, sender: String) {
        val base = ConversationEvents.messagePlayed(ref)
        val line = when (settings.messagesAiText()) {
            MessagesAiText.ALWAYS -> withEventText(base, texts, sender)
            else -> base
        }
        val origin = if (line == base) ContentOrigin.PHONE else ContentOrigin.THIRD_PARTY
        recordEvent(line, phoneTime.phoneNowMs(), origin)
    }

    private fun askReply(plan: ReadPlan) {
        val language = settings.voiceLanguage()
        val modelSender = ContextSanitizer.name(plan.sender.ifBlank { "?" })
        // A chat title is text others wrote, so it stays out of the trusted trigger text.
        val summary = if (plan.group) {
            "The app read the group chat messages aloud and asked whether to reply."
        } else {
            "The app read $modelSender's new ${plan.appLabel} messages aloud and asked whether to reply."
        }
        val id = "message-reply-${plan.ref.value}-${seq.incrementAndGet()}"
        val deadlineMs = phoneTime.phoneNowMs() + REPLY_ASK_TTL_MS
        val initiative = Initiative(
            id = id,
            kind = InitiativeKind.MESSAGE_READING,
            text = phrases.replyPrompt(language),
            triggerText = ContextSanitizer.clean(summary, MAX_TRIGGER_CHARS),
            triggerAttributes = mapOf("ref" to plan.ref.value),
            priority = InitiativePriority.P1,
            expiresAtMs = deadlineMs,
            // The engine never drops a P1 item by age, so the deadline is part of the validity.
            isStillValid = { phoneTime.phoneNowMs() < deadlineMs && isReplyStillValid(plan.ref) },
            // Sender and app names only, no message text: phone content that doesn't taint.
            origin = ContentOrigin.PHONE,
        )
        val engine = initiatives.get()
        synchronized(lock) {
            val rec = threadsByRef[plan.ref] ?: return
            if (!isReplyStillValidLocked(rec)) return
            registerInitiativeLocked(id)
        }
        submitRegistered(engine, initiative)
    }

    private fun isReplyStillValid(ref: EntityRef): Boolean = synchronized(lock) {
        threadsByRef[ref]?.let(::isReplyStillValidLocked) == true
    }

    private fun isReplyStillValidLocked(rec: InboxThread): Boolean =
        rec.canReply && rec.state !in NO_REPLY_STATES

    @Suppress("TooGenericExceptionCaught")
    private fun markReadOnPhone(threadId: String) {
        if (!settings.messagesPlayMarksRead() || !allowsMessages()) return
        val background = scope ?: return
        synchronized(lock) { markedReadByUs.add(threadId) }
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
        val event = synchronized(lock) {
            val ref = refByThreadId[removed.threadId] ?: return@synchronized null
            val rec = threadsByRef[ref] ?: return@synchronized null
            val removedByUs = markedReadByUs.remove(removed.threadId) == true
            val applied = applyRemovedLocked(rec, removed.reason, removedByUs)
            Pair(ref, applied)
        }
        if (event != null) {
            hideMessageStrip(event.first)
            when (val applied = event.second) {
                is RemovedEvent.Read ->
                    recordEvent(ConversationEvents.messageReadOnPhone(applied.ref), phoneTime.phoneNowMs(), ContentOrigin.PHONE)
                is RemovedEvent.Dismissed ->
                    recordEvent(ConversationEvents.messageDismissed(applied.ref), phoneTime.phoneNowMs(), ContentOrigin.PHONE)
                null -> Unit
            }
        }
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

    private fun readPlanLocked(rec: InboxThread, target: List<StoredMessage>): ReadPlan = ReadPlan(
        ref = rec.ref,
        threadId = rec.threadId,
        sender = displaySenderLocked(rec),
        appLabel = rec.appLabel,
        group = rec.group,
        title = rec.title,
        canReply = rec.canReply,
        canMarkRead = rec.canMarkRead,
        senderName = rec.senderName,
        senderNumber = rec.senderNumber,
        senderE164 = rec.senderE164,
        messages = target.map { ReadCopy(it.key, it.from, it.text) },
    )

    private fun buildReadOut(plan: ReadPlan, language: VoiceLanguage): ReadOutText {
        val displayed = displayedPlaceholder(plan)
        val cleaned = cleanMessages(plan, language)
        if (cleaned.isEmpty()) return ReadOutText(spoken = "", displayed = displayed, anotherAlphabet = false)
        // SET-12: with the offline-voice setting on (or the offline TTS source selected),
        // read-outs use the local engine only when the assistant language has a local voice.
        val usesLocalVoice = hasLocalVoice(language) && (settings.messagesOfflineVoice() || isOfflineTtsSource())
        if (usesLocalVoice && cleaned.any { LocalVoiceScript.cannotRead(language, it.second) }) {
            return ReadOutText(
                spoken = phrases.messageAnotherAlphabet(language),
                displayed = displayed,
                anotherAlphabet = true,
            )
        }
        val cap = settings.messagesReadChars().coerceAtLeast(1)
        val body = if (plan.group) {
            buildGroupBody(plan, cleaned.map { it.first.from to it.second }, cap, language)
        } else {
            buildSingleBody(cleaned.map { it.second }, cap, language)
        }
        return ReadOutText(frame(plan, body, language), displayed, anotherAlphabet = false)
    }

    /**
     * Cleans each message for speech (URLs to "a link", code masking, shared sanitizer); a
     * message that cleans to nothing (for example only emojis) is dropped.
     */
    private fun cleanMessages(plan: ReadPlan, language: VoiceLanguage): List<Pair<ReadCopy, String>> {
        val maskCodes = settings.messagesMaskCodes()
        val senderInfo = PhoneMessageSender(plan.senderName, plan.senderNumber, plan.senderE164)
        return plan.messages.mapNotNull { message ->
            val shortCode = if (plan.group) {
                MessageTextCleanup.isShortCodeSender(message.from, null)
            } else {
                MessageTextCleanup.isShortCodeSender(message.from, senderInfo)
            }
            val text = MessageTextCleanup.forReadOut(message.text, language, maskCodes, shortCode)
            if (text.isEmpty()) null else message to text
        }
    }

    private fun frame(plan: ReadPlan, body: String, language: VoiceLanguage): String =
        if (plan.group) {
            body
        } else {
            phrases.messageReadOut(
                language,
                sender = plan.sender.ifBlank { "?" },
                app = plan.appLabel.ifBlank { "?" },
                text = body,
            )
        }

    private fun buildSingleBody(texts: List<String>, cap: Int, language: VoiceLanguage): String {
        val out = StringBuilder()
        var remaining = cap
        var cut = false
        var index = 0
        while (index < texts.size && !cut) {
            val text = texts[index++]
            if (remaining <= 0) {
                cut = true
            } else {
                if (text.length > remaining) cut = true
                val part = cutText(text, remaining)
                if (out.isNotEmpty() && part.isNotEmpty()) out.append(' ')
                out.append(part)
                remaining -= part.length + 1
            }
        }
        return appendRest(out.toString(), cut, language)
    }

    private fun buildGroupBody(
        plan: ReadPlan,
        texts: List<Pair<String, String>>,
        cap: Int,
        language: VoiceLanguage,
    ): String {
        val runs = ArrayList<Pair<String, StringBuilder>>()
        var remaining = cap
        var cut = false
        var index = 0
        while (index < texts.size && !cut) {
            val (rawSender, text) = texts[index++]
            if (remaining <= 0) {
                cut = true
            } else {
                val sender = rawSender.ifBlank { plan.sender }.ifBlank { "?" }
                if (text.length > remaining) cut = true
                val part = cutText(text, remaining)
                appendGroupPart(runs, sender, part)
                remaining -= part.length + 1
            }
        }
        if (cut) appendGroupRest(runs, phrases.messageRestOnPhone(language))
        val group = plan.title.ifBlank { "?" }
        return runs.joinToString(" ") { (sender, text) ->
            phrases.groupMessageReadOut(language, sender, group, text.toString())
        }
    }

    private fun appendGroupPart(runs: MutableList<Pair<String, StringBuilder>>, sender: String, part: String) {
        val existing = runs.lastOrNull()?.takeIf { it.first == sender }?.second
        if (existing == null) {
            runs.add(sender to StringBuilder(part))
            return
        }
        if (existing.isNotEmpty() && part.isNotEmpty()) existing.append(' ')
        existing.append(part)
    }

    private fun appendGroupRest(runs: MutableList<Pair<String, StringBuilder>>, rest: String) {
        val last = runs.lastOrNull()?.second
        if (last == null) {
            runs.add("?" to StringBuilder(rest))
            return
        }
        if (last.isNotEmpty()) last.append(' ')
        last.append(rest)
    }

    private fun displayedPlaceholder(plan: ReadPlan): String {
        val who = if (plan.group) plan.title else plan.sender
        val name = ContextSanitizer.name(who).ifBlank { "?" }
        val app = plan.appLabel.ifBlank { "?" }
        return "$name \u00b7 $app"
    }

    private fun appendRest(body: String, cut: Boolean, language: VoiceLanguage): String {
        if (!cut) return body
        val rest = phrases.messageRestOnPhone(language)
        return if (body.isEmpty()) rest else "$body $rest"
    }

    private fun cutText(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end).trimEnd()
    }

    private fun hasLocalVoice(language: VoiceLanguage): Boolean = TtsVoiceCatalog.ALL.any { it.speaks(language) }

    private fun isOfflineTtsSource(): Boolean =
        settings.ttsSource().trim().equals(TTS_SOURCE_OFFLINE, ignoreCase = true)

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
            if (nowMs - rec.lastAtMs > keepMs) iterator.remove()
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

    private class StoredMessage(
        val key: MessageKey,
        val tsMs: Long,
        val from: String,
        val text: String,
        var played: Boolean,
    )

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
    }

    private data class NewMessageBatch(
        val ref: EntityRef,
        val sender: String,
        val appLabel: String,
        val group: Boolean,
        val messageCount: Int,
        val unreadCount: Int,
        val lastAtMs: Long,
        val texts: List<String>,
    )

    private data class BacklogBatch(
        val count: Int,
        val senders: List<String>,
        val refs: List<EntityRef>,
        val texts: List<String>,
        val latestMs: Long,
    )

    private data class ReadCopy(val key: MessageKey, val from: String, val text: String)

    private data class ReadPlan(
        val ref: EntityRef,
        val threadId: String,
        val sender: String,
        val appLabel: String,
        val group: Boolean,
        val title: String,
        val canReply: Boolean,
        val canMarkRead: Boolean,
        val senderName: String?,
        val senderNumber: String?,
        val senderE164: String?,
        val messages: List<ReadCopy>,
    )

    private data class ReadOutText(val spoken: String, val displayed: String, val anotherAlphabet: Boolean)

    private sealed interface RemovedEvent {
        data class Read(val ref: EntityRef) : RemovedEvent
        data class Dismissed(val ref: EntityRef) : RemovedEvent
    }

    private companion object {
        const val TAG = "MessagesService"
        const val TOOL_NAME = "messages"
        const val BACKEND = "messages_inbox"
        const val MAX_EVENT_TEXT_CHARS = 500
        const val MAX_TRIGGER_CHARS = 160
        const val TTS_SOURCE_OFFLINE = "offline"
        const val REASON_LINK_CONTENT_CLEARED = "link_content_cleared"
        const val REASON_AUTO_READ_SUPERSEDED = "auto_read_superseded"
        const val REASON_SUBMIT_REVOKED = "message_initiative_revoked"
        const val REPLY_ASK_TTL_MS = 30_000L

        val PLAYBACK_STATES = setOf(ThreadState.NEW, ThreadState.NOTIFIED, ThreadState.PLAYED)
        val NO_REPLY_STATES = setOf(ThreadState.REPLIED, ThreadState.DISMISSED, ThreadState.HANDLED_ON_PHONE)

        val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    }
}

/**
 * Script check for forced-local read-outs (Section 4.6.4): a message in a script the local
 * assistant voice can't read (for example Cyrillic with a Dutch voice) is replaced by the
 * "another alphabet" phrase instead of being spoken by the wrong voice.
 */
internal object LocalVoiceScript {

    fun cannotRead(language: VoiceLanguage, text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            val script = Character.UnicodeScript.of(codePoint)
            if (Character.isLetter(codePoint) && isOtherScript(script) && !allowed(language, script)) return true
        }
        return false
    }

    /** Scripts that carry letters (COMMON, INHERITED and UNKNOWN are punctuation, digits or marks). */
    private fun isOtherScript(script: Character.UnicodeScript): Boolean =
        script != Character.UnicodeScript.COMMON && script != Character.UnicodeScript.INHERITED &&
            script != Character.UnicodeScript.UNKNOWN

    private fun allowed(language: VoiceLanguage, script: Character.UnicodeScript): Boolean = when (script) {
        Character.UnicodeScript.LATIN -> true
        Character.UnicodeScript.CYRILLIC -> language == VoiceLanguage.RU || language == VoiceLanguage.UK
        Character.UnicodeScript.ARABIC -> language == VoiceLanguage.AR
        else -> false
    }
}
