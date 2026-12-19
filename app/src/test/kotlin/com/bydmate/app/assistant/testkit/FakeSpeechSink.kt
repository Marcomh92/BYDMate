package com.bydmate.app.assistant.testkit

import com.bydmate.app.voice.TtsEngine

/**
 * Deterministic fake speech sink for assistant v2 tests (P1-T0 kit, Section 4.10).
 *
 * It mirrors the production message-level contract (`TtsEngine.SpeechQueue.MessageListener`):
 * message ids start at `0` and increase by one per enqueued message; each message delivers at
 * most one audio start, then one audio end (only after its start), then a single drained after
 * the queue finishes. Nothing is emitted on its own schedule unless the test advances virtual
 * time: tests either step events manually ([startAudio], [endAudio], [drainQueue]) or schedule
 * playback with [advanceTime] and let the sink fire due events in order.
 *
 * The sink can sit on either side of the production seam:
 *
 * - As the listener: it implements [TtsEngine.SpeechQueue.MessageListener], so a test can hand
 *   it to a real `SpeechQueue` via `setMessageListener` and assert on [events] afterwards.
 * - As the source: a test (or the Stage under test) registers an [Observer] and the sink drives
 *   it when the test advances playback, exactly like the real queue drives the Stage.
 *
 * Manual/simulated misuse (starting an unknown or already-started message, ending a message
 * that never started, draining twice, emitting after [stop]) throws immediately: that is a bug
 * in the test scenario, and failing loudly beats silently feeding the Stage an impossible
 * timeline. Listener (observer) failures are swallowed after recording, mirroring production,
 * where a throwing listener must never break playback.
 *
 * Time comes from the [clock] the test shares with trace/stage code. When no clock is supplied
 * the sink owns one starting at `0`, exposed as [clock], so [advanceTime] works standalone.
 *
 * @property clock Virtual clock stamping enqueued/recorded events and driving schedules.
 * @property interMessagePauseMs Virtual pause inserted between a message end and the next
 *   scheduled start when playback is scheduled by [advanceTime]; `0` by default.
 */
@Suppress("TooManyFunctions") // one stepper per message-lifecycle transition
class FakeSpeechSink(
    clock: FakeClock? = null,
    private val interMessagePauseMs: Long = 0L,
) : TtsEngine.SpeechQueue.MessageListener {

    /** Observer of message audio events, shaped exactly like the production listener. */
    interface Observer {
        /** Message [id]'s first audible audio started. */
        fun onMessageAudioStart(id: Int) {}

        /** Message [id]'s audio finished; only delivered for a message that started. */
        fun onMessageAudioEnd(id: Int) {}

        /** The queue finished and all audio drained. */
        fun onDrained() {}
    }

    /** Kinds of recorded sink events, in lifecycle order per message. */
    enum class EventKind { ENQUEUED, AUDIO_START, AUDIO_END, DRAINED, STOPPED }

    /** One recorded sink event at virtual time [atMs]. */
    data class RecordedEvent(val kind: EventKind, val messageId: Int?, val atMs: Long)

    /** One enqueued message and its lifecycle stamps (null until the event happened). */
    data class EnqueuedMessage(
        val id: Int,
        val text: String,
        val enqueuedAtMs: Long,
        val audioDurationMs: Long,
        val startedAtMs: Long? = null,
        val endedAtMs: Long? = null,
    )

    /** The virtual clock of this sink (shared when supplied by the test). */
    val clock: FakeClock = clock ?: FakeClock()

    /** Registered observer driven by manual steps and scheduled playback; null receives nothing. */
    var observer: Observer? = null

    private val lock = Any()
    private val messages = LinkedHashMap<Int, EnqueuedMessage>()
    private val eventLog = ArrayList<RecordedEvent>()
    private val scheduled = ArrayList<ScheduledEvent>()
    private var nextId = 0
    private var drainedSent = false
    private var stopped = false

    private data class ScheduledEvent(val atMs: Long, val messageId: Int, val kind: EventKind)

    /** Snapshot of every event emitted so far, in order. */
    val events: List<RecordedEvent>
        get() = synchronized(lock) { eventLog.toList() }

    /** Snapshot of all enqueued messages, in enqueue order. */
    val enqueuedMessages: List<EnqueuedMessage>
        get() = synchronized(lock) { messages.values.toList() }

    /** Ids of messages enqueued but not yet started (a stopped sink still lists them). */
    val pendingIds: List<Int>
        get() = synchronized(lock) { messages.values.filter { it.startedAtMs == null }.map { it.id } }

    /** Ids of messages whose audio started but has not ended yet. */
    val playingIds: List<Int>
        get() = synchronized(lock) {
            messages.values.filter { it.startedAtMs != null && it.endedAtMs == null }.map { it.id }
        }

    /** True once the drained event was delivered. */
    val isDrained: Boolean
        get() = synchronized(lock) { drainedSent }

    /** True after [stop]: no further events will be delivered. */
    val isStopped: Boolean
        get() = synchronized(lock) { stopped }

    /** The enqueued message with [id], or throws when it was never enqueued. */
    fun message(id: Int): EnqueuedMessage = synchronized(lock) {
        messages[id] ?: throw IllegalArgumentException("FakeSpeechSink: unknown message id $id")
    }

    /**
     * Enqueues [text] and returns its message id (starting at `0`, increasing by one).
     *
     * [audioDurationMs] only matters for scheduled playback: with [advanceTime], the message
     * starts when its turn comes and ends [audioDurationMs] later. Manual stepping ignores it.
     */
    fun enqueue(text: String, audioDurationMs: Long = DEFAULT_AUDIO_DURATION_MS): Int {
        require(audioDurationMs >= 0L) { "audioDurationMs must not be negative: $audioDurationMs" }
        val (id, startAtMs) = synchronized(lock) {
            check(!drainedSent) { "FakeSpeechSink: cannot enqueue after drain" }
            val newId = nextId++
            val now = clock.nowMs()
            messages[newId] = EnqueuedMessage(newId, text, now, audioDurationMs)
            eventLog += RecordedEvent(EventKind.ENQUEUED, newId, now)
            val playbackStart = scheduledPlaybackStartLocked(newId, now)
            newId to playbackStart
        }
        synchronized(lock) {
            scheduled += ScheduledEvent(startAtMs, id, EventKind.AUDIO_START)
            scheduled += ScheduledEvent(startAtMs + audioDurationMs, id, EventKind.AUDIO_END)
        }
        return id
    }

    /**
     * Advances the virtual clock by [deltaMs] and fires every scheduled start/end whose time
     * has come, in time order (starts before ends at equal times, so a zero-duration message
     * still starts before it ends). Call [finishAndDrain] afterwards for the drained event.
     *
     * Events already delivered manually are dropped from the schedule, never re-fired.
     */
    fun advanceTime(deltaMs: Long) {
        require(deltaMs >= 0L) { "advanceTime delta must not be negative: $deltaMs" }
        clock.advance(deltaMs)
        fireDueEvents()
    }

    /** Fires scheduled events due at the clock's current time, without moving the clock. */
    fun fireDueEvents() {
        while (true) {
            val due = pollNextDue() ?: return
            deliver(due)
        }
    }

    /** Delivers the audio start of [id] now. Throws when unknown, already started, or stopped. */
    fun startAudio(id: Int) {
        synchronized(lock) {
            checkDeliverableLocked("startAudio")
            val message = messages[id]
                ?: throw IllegalArgumentException("FakeSpeechSink: unknown message id $id")
            check(message.startedAtMs == null) { "FakeSpeechSink: message $id already started" }
            messages[id] = message.copy(startedAtMs = clock.nowMs())
            eventLog += RecordedEvent(EventKind.AUDIO_START, id, clock.nowMs())
            scheduled.removeAll { it.messageId == id && it.kind == EventKind.AUDIO_START }
        }
        notifyObserver { it.onMessageAudioStart(id) }
    }

    /** Delivers the audio end of [id] now. Throws when the message never started or already ended. */
    fun endAudio(id: Int) {
        synchronized(lock) {
            checkDeliverableLocked("endAudio")
            val message = messages[id]
                ?: throw IllegalArgumentException("FakeSpeechSink: unknown message id $id")
            check(message.startedAtMs != null) { "FakeSpeechSink: message $id ended before it started" }
            check(message.endedAtMs == null) { "FakeSpeechSink: message $id already ended" }
            messages[id] = message.copy(endedAtMs = clock.nowMs())
            eventLog += RecordedEvent(EventKind.AUDIO_END, id, clock.nowMs())
            scheduled.removeAll { it.messageId == id && it.kind == EventKind.AUDIO_END }
        }
        notifyObserver { it.onMessageAudioEnd(id) }
    }

    /** Starts the oldest pending message; returns false when nothing is pending. */
    fun startNextPending(): Boolean {
        val next = synchronized(lock) {
            messages.values.firstOrNull { it.startedAtMs == null }?.id
        } ?: return false
        startAudio(next)
        return true
    }

    /** Ends the oldest playing message; returns false when nothing is playing. */
    fun endNextPlaying(): Boolean {
        val next = synchronized(lock) {
            messages.values.firstOrNull { it.startedAtMs != null && it.endedAtMs == null }?.id
        } ?: return false
        endAudio(next)
        return true
    }

    /** Starts and ends the oldest pending message; returns false when nothing is pending. */
    fun completeNext(): Boolean {
        val next = synchronized(lock) {
            messages.values.firstOrNull { it.startedAtMs == null }?.id
        } ?: return false
        startAudio(next)
        endAudio(next)
        return true
    }

    /** Delivers the single drained event. Throws when already drained or stopped. */
    fun drainQueue() {
        synchronized(lock) {
            checkDeliverableLocked("drainQueue")
            check(!drainedSent) { "FakeSpeechSink: queue already drained" }
            drainedSent = true
            eventLog += RecordedEvent(EventKind.DRAINED, null, clock.nowMs())
            scheduled.clear()
        }
        notifyObserver { it.onDrained() }
    }

    /** Convenience: [drainQueue] under the production name used by Stage contracts. */
    fun finishAndDrain() = drainQueue()

    /**
     * Stops the sink: records a stopped event and suppresses every further delivery, like a
     * production `stop()` after which no message event is dispatched. Manual steps throw after
     * stop; scheduled events are dropped.
     */
    fun stop() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            scheduled.clear()
            eventLog += RecordedEvent(EventKind.STOPPED, null, clock.nowMs())
        }
    }

    /** Clears all messages, events and schedules, and rewinds the sink (not the shared clock by default). */
    fun reset() {
        synchronized(lock) {
            messages.clear()
            eventLog.clear()
            scheduled.clear()
            nextId = 0
            drainedSent = false
            stopped = false
        }
    }

    // --- Production listener seam: a real SpeechQueue driving this sink records identically. ---

    override fun onMessageAudioStart(id: Int) = startAudio(id)

    override fun onMessageAudioEnd(id: Int) = endAudio(id)

    override fun onDrained() = drainQueue()

    /**
     * Earliest scheduled playback start for a newly enqueued message: now, or after the last
     * scheduled end plus the inter-message pause, so scheduled messages never overlap.
     * Caller must hold [lock].
     */
    private fun scheduledPlaybackStartLocked(id: Int, nowMs: Long): Long {
        val lastEnd = messages.values
            .filter { it.id != id }
            .lastOrNull()
            ?.let { previous ->
                val previousEnd = scheduled
                    .filter { it.messageId == previous.id && it.kind == EventKind.AUDIO_END }
                    .maxOfOrNull { it.atMs }
                    ?: previous.endedAtMs
                    ?: (previous.startedAtMs ?: previous.enqueuedAtMs) + previous.audioDurationMs
                previousEnd + interMessagePauseMs
            }
            ?: return nowMs
        return maxOf(nowMs, lastEnd)
    }

    private fun pollNextDue(): ScheduledEvent? = synchronized(lock) {
        if (stopped || drainedSent) {
            scheduled.clear()
            return@synchronized null
        }
        val now = clock.nowMs()
        val due = scheduled
            .filter { it.atMs <= now }
            // Time, then message id (an end of message N precedes the start of N+1 at the
            // same instant, as in production), then start before end within one message.
            .minWithOrNull(
                compareBy<ScheduledEvent> { it.atMs }
                    .thenBy { it.messageId }
                    .thenBy { kindOrder(it.kind) },
            )
            ?: return@synchronized null
        scheduled.remove(due)
        due
    }

    private fun kindOrder(kind: EventKind): Int = if (kind == EventKind.AUDIO_START) 0 else 1

    private fun deliver(event: ScheduledEvent) {
        when (event.kind) {
            EventKind.AUDIO_START -> startAudio(event.messageId)
            EventKind.AUDIO_END -> endAudio(event.messageId)
            else -> Unit
        }
    }

    private fun checkDeliverableLocked(action: String) {
        check(!stopped) { "FakeSpeechSink: $action after stop()" }
        check(!drainedSent) { "FakeSpeechSink: $action after the queue drained" }
    }

    private fun notifyObserver(event: (Observer) -> Unit) {
        val target = synchronized(lock) { observer } ?: return
        // Production swallows listener failures so playback is never affected; the event is
        // already recorded, so a throwing observer cannot corrupt the sink timeline.
        runCatching { event(target) }
    }

    companion object {
        /** Default scheduled playback length of one message (1 s of virtual audio). */
        const val DEFAULT_AUDIO_DURATION_MS: Long = 1_000L
    }
}
