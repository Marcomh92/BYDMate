package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.capabilities.messages.MessageTextCleanup
import com.bydmate.app.assistant.cards.MessageCardContent
import com.bydmate.app.assistant.cards.MessageCardLine
import com.bydmate.app.assistant.cards.MessageImage
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.assistant.core.PhoneContentPolicy
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.stage.MessageReadOut
import com.bydmate.app.assistant.stage.MessageReadOutResult
import com.bydmate.app.assistant.stage.MessageReadOutStart
import com.bydmate.app.assistant.stage.PhraseCatalog
import com.bydmate.app.assistant.stage.ProgressPolicy
import com.bydmate.app.assistant.stage.ReadOutPart
import com.bydmate.app.assistant.stage.Stage
import com.bydmate.app.phonelink.LinkMessagesSource
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.phonelink.PhoneMediaResult
import com.bydmate.app.phonelink.PhoneMessageSender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceRecording
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Executes the read steps of the message queue: composes a read-out part, fetches its media,
 * drives the message card and reports each step's one outcome. It keeps, per chat, where the
 * last part stopped.
 *
 * Not thread-safe by itself: the owner calls it while holding [lock], and its own asynchronous
 * results take [lock] before they touch anything.
 */
@Suppress("TooManyFunctions", "LongParameterList") // one executor: compose, fetch, card and outcome of one step
internal class MessageReader(
    private val inbox: ExchangeInbox,
    private val settings: AssistantSettings,
    private val stage: Stage,
    private val linkMessages: LinkMessagesSource,
    private val scope: CoroutineScope?,
    private val lock: Any,
    private val send: (QueueEventFactory) -> Unit,
    private val floorChatKey: () -> String?,
    /** Runs the block under the lock once nothing holds speech back; may be at once. */
    private val whenFree: (() -> Unit) -> Unit,
    private val canSpeakCue: () -> Boolean,
    /** True on a thread that holds the voice bridge's turn lock. */
    private val isOnBridgeLock: () -> Boolean,
) {
    private val phrases = PhraseCatalog()
    private val text = MessageReadOutText(phrases)
    private val leftovers = HashMap<String, List<ReadItem>>()

    private var active: ActiveRead? = null
    private var card: ShownCard? = null

    /** Cards of chats that lost the floor to another chat; forgotten once no chat has the floor. */
    private val setAside = HashMap<String, ShownCard>()

    /** [segments] are the pieces not spoken yet, each with at most one recording. */
    private class ActiveRead(
        val step: QueueStep.Read,
        val part: ReadPart,
        val consideredIds: Set<String>,
        val segments: ArrayDeque<List<SpokenPiece>>,
    ) {
        /** True while a segment is with the speech output. */
        var isStarted = false

        /** True once a segment was handed to speech: the card exists from then on. */
        var isHandedOver = false

        /** Recordings the link to the phone didn't deliver. */
        val unfetchedIds = mutableSetOf<String>()

        /** True from the first audio of the read-out. */
        var isPresented = false
        var fetch: Job? = null
        var prefetch: Deferred<PhoneMediaResult?>? = null
        val retries = RetryBudget()
    }

    private class ShownCard(val chatKey: String, val id: String) {
        val messageIds = HashSet<String>()
        var imageFetch: Job? = null

        /** True when the card was already off the screen as its chat lost the floor. */
        var isClosed = false
    }

    private class Composed(val items: List<ReadItem>, val consideredIds: Set<String>)

    /**
     * Starts the read-out of [step], which the caller already reported as delivered. Returns true
     * when it was handed to speech or waits for its recording; false when nothing is heard.
     */
    fun start(step: QueueStep.Read): Boolean {
        val chat = inbox.chat(step.chatKey) ?: return fail(step)
        val language = settings.voiceLanguage()
        val composed = itemsOf(step, chat, language)
        if (composed.items.isEmpty()) {
            if (step.trigger.isAskedFor) announce(phrases.nothingToReadAloud(language))
            return fail(step)
        }
        val cap = settings.messagesReadChars()
            .takeIf { it != AssistantSettings.MESSAGES_READ_CHARS_FULL } ?: Int.MAX_VALUE
        val part = text.takePart(composed.items, cap)
        if (cannotBeSpoken(part, language)) {
            // The messages stay unread; automatic reading stays silent about it.
            if (step.trigger != QueueReadTrigger.AUTOMATIC) announce(phrases.messageAnotherAlphabet(language))
            send { QueueEvent.StepFailed(it, step.token) }
            return step.trigger != QueueReadTrigger.AUTOMATIC
        }
        val segments = segmentsOf(text.compose(part.now, voiceOf(step, chat, language)))
        val read = ActiveRead(step, part, composed.consideredIds, ArrayDeque(segments))
        active = read
        return speakNext(read, chat)
    }

    /**
     * True while a read-out waits for a recording or for the assistant to be free. Read under the
     * shared lock.
     */
    val isAwaitingSpeech: Boolean
        get() = active?.isStarted == false

    /**
     * Runs a Stage callback under the lock. On a thread that holds the voice bridge's turn lock
     * it is deferred instead: the lock's owner may be waiting for that turn lock.
     */
    private fun fromStage(block: () -> Unit) {
        val background = scope
        if (background != null && isOnBridgeLock()) {
            background.launch { synchronized(lock) { block() } }
            return
        }
        synchronized(lock) { block() }
    }

    /** Drops the running read step without an outcome and stops whatever it plays or fetches. */
    fun stop() {
        val read = active ?: return
        active = null
        read.fetch?.cancel()
        read.prefetch?.cancel()
        if (read.isStarted) stage.stopMessageReadOut()
    }

    /** Ends a read step that waits to speak, as if it were interrupted by [cause]. */
    fun abortFetch(cause: QueueInterruption) {
        val read = active?.takeIf { !it.isStarted } ?: return
        stop()
        send { QueueEvent.StepInterrupted(it, read.step.token, cause) }
    }

    /**
     * Ends a read step of which nothing was heard yet, when the driver read or answered
     * [messageIds] of it on the phone; an empty list means the whole chat.
     */
    fun dropUnheard(chatKey: String, messageIds: List<String>) {
        val read = active?.takeIf { !it.isPresented && it.step.chatKey == chatKey } ?: return
        if (messageIds.isNotEmpty() && read.part.now.none { it.messageId in messageIds }) return
        stop()
        send { QueueEvent.StepFailed(it, read.step.token) }
    }

    /** Adds the chat's new messages to its card when that is on screen. */
    fun onArrived(chatKey: String) {
        val shown = card?.takeIf { it.chatKey == chatKey } ?: return
        val chat = inbox.chat(chatKey) ?: return
        val added = chat.messages.filter { !it.isPlayed && it.id !in shown.messageIds }
        if (added.isEmpty()) return
        val image = imageOf(added)
        if (!stage.addToMessageCard(shown.id, linesOf(chat, added), image?.let { MessageImage.Loading })) {
            dropCard()
            return
        }
        shown.messageIds += added.map { it.id }
        image?.let { fetchImage(shown, it) }
    }

    /** Releases the card of a chat that no longer has the floor. */
    fun releaseCard(floorChatKey: String?) {
        if (floorChatKey == null) setAside.clear()
        val shown = card?.takeIf { it.chatKey != floorChatKey } ?: return
        val wasUp = dropCard()
        if (floorChatKey == null) return
        shown.isClosed = !wasUp
        setAside[shown.chatKey] = shown
    }

    /** Forgets where the last part of the chat stopped, and its card. */
    fun forget(chatKey: String) {
        leftovers.remove(chatKey)
        setAside.remove(chatKey)
    }

    /** Stops the read-out and fetches of an expired chat and takes its card off the screen. */
    fun discard(chatKey: String) {
        forget(chatKey)
        if (active?.step?.chatKey == chatKey) stage.stopMessageReadOut()
        if (card?.chatKey != chatKey) return
        stage.withdrawMessageCards()
        dropCard()
    }

    /** Content clearing (AV-16): card withdrawn, read-out and fetches stopped, nothing kept. */
    fun clear() {
        stop()
        leftovers.clear()
        setAside.clear()
        stage.stopMessageReadOut()
        stage.withdrawMessageCards()
        dropCard()
    }

    /** Releases the card; returns false when there was none on screen any more. */
    private fun dropCard(): Boolean {
        val shown = card ?: return false
        card = null
        shown.imageFetch?.cancel()
        return stage.releaseMessageCard(shown.id)
    }

    private fun fail(step: QueueStep.Read): Boolean {
        send { QueueEvent.StepFailed(it, step.token) }
        return false
    }

    /**
     * What [step] reads: the leftover of the last part, then its messages. A request for a chat
     * with nothing new reads the stored messages again.
     */
    private fun itemsOf(step: QueueStep.Read, chat: ChatSnapshot, language: VoiceLanguage): Composed {
        val stored = chat.messages.map { it.id }.toSet()
        val left = leftovers[step.chatKey].orEmpty().filter { it.messageId in stored }
        val leftIds = left.map { it.messageId }.toSet()
        val asked = step.messageKeys.toSet()
        var fresh = chat.messages.filter { it.id in asked && it.id !in leftIds && !it.isPlayed }
        if (fresh.isEmpty() && left.isEmpty() && step.trigger.isAskedFor) fresh = chat.messages
        val items = left + fresh.mapNotNull { itemOf(chat, it, language) }
        return Composed(items, leftIds + fresh.map { it.id })
    }

    /** The message as something to hear, or null when nothing of it can be said. */
    private fun itemOf(chat: ChatSnapshot, message: ChatMessage, language: VoiceLanguage): ReadItem? {
        val author = if (chat.isGroup) message.from.ifBlank { chat.sender } else chat.sender
        val from = author.ifBlank { "?" }
        val media = message.media
        if (media?.kind == PhoneMediaKind.AUDIO) return ReadItem.Voice(message.id, from, media.mediaId)
        val cleaned = MessageTextCleanup.forReadOut(
            message.text,
            language,
            settings.messagesMaskCodes(),
            isShortCode(chat, message),
        )
        if (media?.kind == PhoneMediaKind.IMAGE && isImagePlaceholder(message.text, cleaned)) {
            return ReadItem.Text(message.id, from, photoFrame(chat, language, from), isPhrase = true)
        }
        if (cleaned.isEmpty()) return null
        return ReadItem.Text(message.id, from, cleaned, isCutByPhone = message.isTruncated)
    }

    private fun photoFrame(chat: ChatSnapshot, language: VoiceLanguage, from: String): String {
        if (!chat.isGroup) return phrases.photoSent(language, from)
        return phrases.photoSentInGroup(language, from, spokenTitle(chat.title.ifBlank { "?" }))
    }

    private fun isShortCode(chat: ChatSnapshot, message: ChatMessage): Boolean {
        val sender = PhoneMessageSender(chat.senderName, chat.senderNumber, chat.senderE164)
        return MessageTextCleanup.isShortCodeSender(message.from, sender.takeUnless { chat.isGroup })
    }

    /** True when the forced local voice can't read a text of [part] (SET-12). */
    private fun cannotBeSpoken(part: ReadPart, language: VoiceLanguage): Boolean {
        val hasLocalVoice = TtsVoiceCatalog.ALL.any { it.speaks(language) }
        val isOffline = settings.messagesOfflineVoice() ||
            settings.ttsSource().trim().equals(TTS_SOURCE_OFFLINE, ignoreCase = true)
        if (!hasLocalVoice || !isOffline) return false
        return part.now.any { it is ReadItem.Text && LocalVoiceScript.cannotRead(language, it.text) }
    }

    /** True when [step] only goes on with the text the last part left over. */
    private fun isContinuation(step: QueueStep.Read): Boolean =
        step.messageKeys.isEmpty() && !leftovers[step.chatKey].isNullOrEmpty()

    private fun voiceOf(step: QueueStep.Read, chat: ChatSnapshot, language: VoiceLanguage): ReadOutVoice =
        ReadOutVoice(
            language = language,
            sender = chat.sender.ifBlank { "?" }.let { if (chat.isGroup) spokenTitle(it) else it },
            app = chat.appLabel.ifBlank { "?" },
            group = if (chat.isGroup) spokenTitle(chat.title.ifBlank { "?" }) else null,
            namesSender = step.announcesSender || !isContinuation(step),
        )

    private fun speech(spoken: String): ReadOutPart {
        PhoneContentPolicy.markSensitivePhrase(spoken)
        return ReadOutPart.Speech(spoken)
    }

    private fun announce(phrase: String) {
        runCatching { stage.announceAppPhrase(phrase) }
    }

    // --- Recordings ---

    /**
     * Cuts [pieces] after each recording but the last, so that only one recording has to be
     * fetched before the read-out goes on.
     */
    private fun segmentsOf(pieces: List<SpokenPiece>): List<List<SpokenPiece>> {
        val cuts = pieces.indices.filter { pieces[it] is SpokenPiece.Play }.dropLast(1).map { it + 1 }
        return (listOf(0) + cuts + pieces.size).zipWithNext { from, to -> pieces.subList(from, to) }
    }

    private fun speakNext(read: ActiveRead, chat: ChatSnapshot): Boolean {
        val segment = read.segments.removeFirst()
        val recording = segment.filterIsInstance<SpokenPiece.Play>().firstOrNull()?.item
            ?: return speak(read, chat, segment.map { speech((it as SpokenPiece.Say).text) })
        return fetchThenSpeak(read, chat, segment, recording)
    }

    private fun fetchThenSpeak(
        read: ActiveRead,
        chat: ChatSnapshot,
        segment: List<SpokenPiece>,
        recording: ReadItem.Voice,
    ): Boolean {
        val background = scope ?: return fail(read.step)
        val prefetch = read.prefetch
        read.prefetch = null
        val job = background.launch(start = CoroutineStart.LAZY) {
            val cue = launch { speakWaitCue() }
            val result = if (prefetch != null) prefetch.await() else fetchWhenStored(recording.mediaId, read.retries)
            cue.cancel()
            synchronized(lock) {
                if (isLinkFailure(result)) read.unfetchedIds += recording.messageId
                speakFetched(read, chat, resolve(segment, result))
            }
        }
        read.fetch = job
        job.start()
        return true
    }

    /** Checks again right before speaking: the driver or the car may have claimed attention meanwhile. */
    private fun speakFetched(read: ActiveRead, chat: ChatSnapshot, parts: List<ReadOutPart>) {
        if (active !== read) return
        whenFree { if (active === read) speak(read, chat, parts) }
    }

    /** Fetches the recording of the next segment while this one plays. */
    private fun prefetchNext(read: ActiveRead) {
        val segment = read.segments.firstOrNull() ?: return
        val recording = segment.filterIsInstance<SpokenPiece.Play>().firstOrNull()?.item ?: return
        read.prefetch = scope?.async { fetchWhenStored(recording.mediaId, read.retries) }
    }

    /**
     * Asks for the media, again while the phone answers that it is still pending and [retries]
     * lasts. Each request has its own download limit; returns null when it ran out.
     */
    private suspend fun fetchWhenStored(mediaId: String, retries: RetryBudget): PhoneMediaResult? {
        while (true) {
            val result = request(mediaId)
            if (result !is PhoneMediaResult.Pending) return result
            val wait = (result.retryAfterMs ?: DEFAULT_RETRY_MS).coerceAtLeast(MIN_RETRY_MS)
            if (wait > retries.leftMs) return result
            retries.leftMs -= wait
            delay(wait)
        }
    }

    /** One download; null when it ran out of time or failed. */
    @Suppress("TooGenericExceptionCaught") // link boundary: the step needs an outcome whatever failed
    private suspend fun request(mediaId: String): PhoneMediaResult? = try {
        withTimeoutOrNull(MEDIA_DOWNLOAD_MS) { linkMessages.media(mediaId) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "media request failed: ${error.javaClass.simpleName}")
        null
    }

    private suspend fun speakWaitCue() {
        val after = ProgressPolicy().waitCueDelay(TurnOrigin.VOICE, settings.waitCueEnabled()) ?: return
        delay(after)
        synchronized(lock) {
            if (canSpeakCue()) stage.announceAppPhrase(phrases.waitCue(settings.voiceLanguage()), null) {}
        }
    }

    /** True when the link to the phone failed, so the message has not reached the driver. */
    private fun isLinkFailure(result: PhoneMediaResult?): Boolean =
        result == null || result is PhoneMediaResult.LinkProblem

    /** Puts each recording in its place, or the one sentence that says why it can't be had. */
    private fun resolve(pieces: List<SpokenPiece>, result: PhoneMediaResult?): List<ReadOutPart> =
        pieces.map { piece ->
            when (piece) {
                is SpokenPiece.Say -> speech(piece.text)
                is SpokenPiece.Play -> recordingPart(result)
            }
        }

    private fun recordingPart(result: PhoneMediaResult?): ReadOutPart {
        if (result is PhoneMediaResult.Content) {
            return ReadOutPart.Recording(VoiceRecording(result.bytes, result.mime))
        }
        val language = settings.voiceLanguage()
        val reason = when (result) {
            PhoneMediaResult.Unsupported -> phrases.recordingUnsupported(language)
            PhoneMediaResult.VoiceNotesPermissionMissing -> phrases.recordingNoAccess(language)
            PhoneMediaResult.NotFound -> phrases.recordingNotFound(language)
            null, is PhoneMediaResult.LinkProblem -> phrases.recordingNotFetched(language)
            is PhoneMediaResult.Pending -> phrases.recordingNotDownloaded(language)
            PhoneMediaResult.TooLarge, PhoneMediaResult.Unreadable, is PhoneMediaResult.Content ->
                phrases.recordingUnplayable(language)
        }
        return speech(reason)
    }

    // --- Speech and card ---

    private fun speak(read: ActiveRead, chat: ChatSnapshot, parts: List<ReadOutPart>): Boolean {
        val step = read.step
        val heard = read.part.now.map { it.messageId }.toSet()
        // The card shows the whole text, also the part not read yet.
        // A continuation's card also shows what the card before the other chat showed.
        val earlierIds = setAside[step.chatKey]?.messageIds?.takeIf { isContinuation(step) }.orEmpty()
        val shown = chat.messages.filter { it.id in read.consideredIds || it.id in earlierIds }
        val newCard = if (read.isHandedOver) null else cardFor(step, chat, shown)
        read.isStarted = true
        read.isHandedOver = true
        val displayed = "${ContextSanitizer.name(chat.sender).ifBlank { "?" }} \u00b7 ${chat.appLabel.ifBlank { "?" }}"
        PhoneContentPolicy.markSensitivePhrase(displayed)
        val spoken = MessageReadOut(parts, displayed, newCard, onStarted = { fromStage { onHeard(read, heard) } })
        val ticket = stage.startMessageReadOut(spoken) { result -> fromStage { onResult(read, result) } }
        if (newCard != null) ticket.cardId?.let { adoptCard(step.chatKey, it, shown) }
        if (ticket.start == MessageReadOutStart.STARTED) {
            prefetchNext(read)
            return true
        }
        if (ticket.start == MessageReadOutStart.OFFLINE_VOICE_MISSING) {
            announce(phrases.offlineVoiceMissing(settings.voiceLanguage()))
        }
        if (active === read) active = null
        return fail(step)
    }

    /**
     * The card to create for this read-out, or null when the chat's card on screen covers it. A
     * continuation gets none either when the driver closed the card of this exchange.
     */
    private fun cardFor(step: QueueStep.Read, chat: ChatSnapshot, messages: List<ChatMessage>): MessageCardContent? {
        val shown = card?.takeIf { it.chatKey == step.chatKey }
        if (isContinuation(step) && (shown != null || setAside[step.chatKey]?.isClosed == true)) return null
        if (shown != null) {
            val added = messages.filter { it.id !in shown.messageIds }.takeLast(MAX_CARD_MESSAGES)
            val image = imageOf(added)
            if (stage.addToMessageCard(shown.id, linesOf(chat, added), image?.let { MessageImage.Loading })) {
                shown.messageIds += added.map { it.id }
                image?.let { fetchImage(shown, it) }
                return null
            }
        }
        dropCard()
        return MessageCardContent(
            sender = if (chat.isGroup) messages.lastOrNull()?.from.orEmpty() else chat.sender,
            app = chat.appLabel,
            sentAtMs = messages.maxOfOrNull { it.atMs } ?: 0L,
            lines = linesOf(chat, messages.takeLast(MAX_CARD_MESSAGES)),
            group = chat.title.takeIf { chat.isGroup },
            ref = chat.ref,
            image = imageOf(messages)?.let { MessageImage.Loading },
        )
    }

    private fun adoptCard(chatKey: String, cardId: String, messages: List<ChatMessage>) {
        dropCard()
        setAside.remove(chatKey)
        val adopted = ShownCard(chatKey, cardId)
        adopted.messageIds += messages.map { it.id }
        card = adopted
        imageOf(messages)?.let { fetchImage(adopted, it) }
        // A read-out that already ended may have released the floor before the card was known.
        releaseCard(floorChatKey())
    }

    /** The card's text lines; none when message text is never on screen (T-3). */
    private fun linesOf(chat: ChatSnapshot, messages: List<ChatMessage>): List<MessageCardLine> {
        if (isTextHidden()) return emptyList()
        return messages.filter { it.text.isNotBlank() }
            .map { MessageCardLine(it.text, it.from.takeIf { _ -> chat.isGroup }) }
    }

    /** The media id of the card's picture, or null when there is none to show (T-3). */
    private fun imageOf(messages: List<ChatMessage>): String? {
        if (isTextHidden()) return null
        return messages.lastOrNull { it.media?.kind == PhoneMediaKind.IMAGE }?.media?.mediaId
    }

    private fun isTextHidden(): Boolean = settings.messagesTextDisplay() == MessageTextDisplay.NEVER

    /** Fills in the card's picture whenever it arrives; the read-out never waits for it. */
    private fun fetchImage(shown: ShownCard, mediaId: String) {
        val background = scope ?: return
        shown.imageFetch?.cancel()
        shown.imageFetch = background.launch {
            val result = fetchWhenStored(mediaId, RetryBudget())
            val picture = (result as? PhoneMediaResult.Content)?.let { MessageImage.Picture(it.bytes, it.mime) }
            synchronized(lock) {
                if (card === shown) stage.setMessageCardImage(shown.id, picture)
            }
        }
    }

    // --- Outcome ---

    private fun onHeard(read: ActiveRead, messageIds: Set<String>) {
        if (read.isPresented) return
        read.isPresented = true
        inbox.onPresented(read.step.chatKey, messageIds)
    }

    private fun onResult(read: ActiveRead, result: MessageReadOutResult) {
        if (active !== read) return
        val token = read.step.token
        val isHeard = result == MessageReadOutResult.FINISHED || result == MessageReadOutResult.UNPLAYABLE
        if (result == MessageReadOutResult.UNPLAYABLE) {
            announce(phrases.recordingUnplayable(settings.voiceLanguage()))
        }
        if (isHeard && read.segments.isNotEmpty()) {
            continueRead(read)
            return
        }
        active = null
        when (result) {
            MessageReadOutResult.FINISHED, MessageReadOutResult.UNPLAYABLE -> finish(read)
            MessageReadOutResult.INTERRUPTED_BY_SPEECH ->
                send { QueueEvent.StepInterrupted(it, token, QueueInterruption.BARGE_IN) }
            MessageReadOutResult.INTERRUPTED_BY_CALL ->
                send { QueueEvent.StepInterrupted(it, token, QueueInterruption.CALL) }
            MessageReadOutResult.NOT_SPOKEN -> send { QueueEvent.StepFailed(it, token) }
        }
    }

    private fun continueRead(read: ActiveRead) {
        read.isStarted = false
        val chat = inbox.chat(read.step.chatKey)
        if (chat == null) {
            active = null
            fail(read.step)
            return
        }
        speakNext(read, chat)
    }

    private fun finish(read: ActiveRead) {
        val chatKey = read.step.chatKey
        val rest = read.part.rest
        if (rest.isEmpty()) leftovers.remove(chatKey) else leftovers[chatKey] = rest
        val unfinished = rest.map { it.messageId }.toSet()
        val presented = read.part.now.map { it.messageId }.toSet()
        onHeard(read, presented)
        // A recording that couldn't be fetched stays unread, here and so on the phone.
        val heard = presented - read.unfetchedIds
        inbox.onReadOut(chatKey, heard, read.consideredIds - unfinished - read.unfetchedIds)
        send { QueueEvent.ReadFinished(it, read.step.token, hasLeftover = rest.isNotEmpty()) }
        // After ReadFinished: the queue has to know the app read the chat before the removal push.
        if (rest.isEmpty()) runCatching { inbox.markReadOnPhone(chatKey) }
            .onFailure { error -> Log.w(TAG, "mark read failed: ${error.javaClass.simpleName}") }
    }

    /** Time left for asking again about media the messaging app hasn't stored yet (LP.9). */
    private class RetryBudget(var leftMs: Long = MEDIA_RETRY_MS)

    private companion object {
        const val TAG = "MessageReader"
        const val TTS_SOURCE_OFFLINE = "offline"
        const val MAX_CARD_MESSAGES = 20

        /** Longest download of one media item; a long voice message over Bluetooth is slow. */
        const val MEDIA_DOWNLOAD_MS = 60_000L
        const val MEDIA_RETRY_MS = 20_000L
        const val DEFAULT_RETRY_MS = 2_000L
        const val MIN_RETRY_MS = 500L
    }
}

private const val CAMERA_EMOJI = "\uD83D\uDCF7"

/** Placeholder texts of a picture without a caption: "photo", "foto", "image" and Russian. */
private val PHOTO_WORDS = setOf("photo", "foto", "image", "\u0444\u043e\u0442\u043e")

/** True when [raw], [cleaned] for its use, is no caption but stands for a picture alone. */
internal fun isImagePlaceholder(raw: String, cleaned: String): Boolean {
    if (cleaned.isEmpty()) return true
    val words = raw.trim().split(Regex("\\s+"))
    if (raw.trim().startsWith(CAMERA_EMOJI) && words.size <= 2) return true
    return words.singleOrNull()?.lowercase() in PHOTO_WORDS
}

/** True when the driver asked for the read-out, so silence needs an explanation. */
internal val QueueReadTrigger.isAskedFor: Boolean
    get() = this == QueueReadTrigger.DRIVER_REQUEST || this == QueueReadTrigger.PLAY_TAP

/** Builds a queue event once the sender knows the current monotonic time. */
internal fun interface QueueEventFactory {
    fun at(atMs: Long): QueueEvent
}
