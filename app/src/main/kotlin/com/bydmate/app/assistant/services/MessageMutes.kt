package com.bydmate.app.assistant.services

import android.util.Log
import com.bydmate.app.assistant.capabilities.messages.MessageContacts
import com.bydmate.app.assistant.capabilities.messages.SendNumber
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.ports.ActiveMute
import com.bydmate.app.assistant.ports.MessageMutesPort
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteKind
import com.bydmate.app.assistant.ports.PhoneTimeSource
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** One phone number as mute matching sees it. */
internal data class MuteNumber(val raw: String, val e164: String?) {
    override fun toString(): String = "MuteNumber(redacted)"
}

/** What identifies a chat for mute matching (M-5). */
internal data class ChatIdentity(
    val threadId: String?,
    val isGroup: Boolean,
    /** The contact's name, or the title of a group. */
    val name: String,
    val numbers: List<MuteNumber>,
) {
    override fun toString(): String = "ChatIdentity(isGroup=$isGroup)"
}

/** The ended mutes whose catch-up is still due (M-8), and the start of the oldest one. */
internal data class DueDelivery(val muteIds: Set<String>, val sinceMs: Long)

/**
 * The driver's mutes (rules M-1 to M-11): stored as JSON in [AssistantSettings], matched against
 * chats, and ended on time, by hand or by the end of the trip.
 *
 * An ended mute is kept for a day: its window decides whether a message is still to be delivered
 * or counts as seen. All times are phone-aligned epoch milliseconds.
 *
 * Thread-safe, and calls nothing while it holds its lock. The questions about a chat read only, so
 * they may be asked under other locks; [refresh] and the changes publish [active] and may resume a
 * collector on the calling thread.
 *
 * @param scope runs the clock that ends timed mutes; without one they end at the next [refresh].
 */
@Suppress("TooManyFunctions") // one store: changes, matching questions, expiry and persistence
class MessageMutes(
    private val settings: AssistantSettings,
    private val phoneTime: PhoneTimeSource,
    private val scope: CoroutineScope? = null,
) : MessageMutesPort {

    private val lock = Any()
    private var records: List<MuteRecord> = load()
    private var clock: Job? = null
    private val _active = MutableStateFlow<List<ActiveMute>>(emptyList())

    override val active: StateFlow<List<ActiveMute>> = _active.asStateFlow()

    init {
        refresh()
    }

    override fun muteContact(name: String, numbers: List<String>, duration: MuteDuration) {
        val cleaned = numbers.map { it.trim() }.filter { it.isNotEmpty() }.map { MuteNumber(it, null) }
        muteChat(ChatIdentity(null, false, name.trim(), cleaned), duration)
    }

    override fun unmute(id: String) = change { current, now ->
        current.map { if (it.id == id && it.endedMs == null) ended(it, now) else it }
    }

    /** Mutes one contact or group from now on; replaces its earlier mute (M-7). */
    internal fun muteChat(chat: ChatIdentity, duration: MuteDuration) {
        val kind = if (chat.isGroup) MuteKind.GROUP else MuteKind.CONTACT
        add(MuteRecord(newId(), kind, chat.threadId, chat.name, chat.numbers, duration, startMs = 0L), sinceMs = null)
    }

    /**
     * Mutes everyone (M-7). [sinceMs] moves the start of the window back to messages that were
     * waiting and are never announced now (M-6).
     */
    internal fun muteEveryone(duration: MuteDuration, sinceMs: Long?) {
        require(duration in MuteDuration.FOR_EVERYONE) { "no permanent mute for everyone" }
        add(MuteRecord(newId(), MuteKind.EVERYONE, null, "", emptyList(), duration, startMs = 0L), sinceMs)
    }

    /**
     * Moves the start of the mute [id] back to [sinceMs] when that is earlier, so that messages
     * already waiting to be announced fall in its window.
     */
    internal fun coverSince(id: String, sinceMs: Long) = change { current, _ ->
        current.map {
            if (it.id == id && it.endedMs == null && sinceMs < it.startMs) it.copy(startMs = sinceMs) else it
        }
    }

    /** The car switched off: trip mutes are over, as of that moment (M-3). */
    fun endTripMutes() = change { current, now ->
        current.map { if (isTripInForce(it)) ended(it, tripEndMs(it, now)) else it }
    }

    /** Ends the mutes whose time passed and gives up deliveries older than a day (M-9). */
    fun refresh() = change { current, _ -> current }

    /** True while a mute in force covers [chat]; [muteIds] narrows the question to those mutes. */
    internal fun isMuted(chat: ChatIdentity, muteIds: Set<String>? = null): Boolean =
        recordsNow().any { it.endedMs == null && (muteIds == null || it.id in muteIds) && covers(it, chat) }

    /** True when one of [muteIds] covers [chat], in force or not. */
    internal fun isCoveredBy(chat: ChatIdentity, muteIds: Set<String>): Boolean =
        recordsNow().any { it.id in muteIds && covers(it, chat) }

    /**
     * True when a message of [atMs] falls in the window of a mute of [chat] that is in force or
     * still owes its delivery; [muteIds] narrows the question to those mutes.
     */
    internal fun isOwed(chat: ChatIdentity, atMs: Long, muteIds: Set<String>? = null): Boolean =
        recordsNow().any {
            (muteIds == null || it.id in muteIds) && (it.endedMs == null || it.isCatchUp) &&
                isInWindow(it, atMs) && covers(it, chat)
        }

    /** True when a message of [atMs] fell in a mute of [chat] that ended with catch-up off (M-8). */
    internal fun isSettledSeen(chat: ChatIdentity, atMs: Long): Boolean =
        recordsNow().any { it.endedMs != null && !it.isCatchUp && isInWindow(it, atMs) && covers(it, chat) }

    /** The deliveries that are due, or null when there is none. */
    internal fun dueDelivery(): DueDelivery? {
        val due = recordsNow().filter { it.endedMs != null && it.isCatchUp }
        if (due.isEmpty()) return null
        return DueDelivery(due.map { it.id }.toSet(), due.minOf { it.startMs })
    }

    /** The messages of these ended mutes were delivered. */
    internal fun markDelivered(muteIds: Set<String>) = change { current, _ ->
        current.filterNot { it.id in muteIds && it.endedMs != null }
    }

    private fun add(mute: MuteRecord, sinceMs: Long?) = change { current, now ->
        val replaced = current.filter { it.endedMs == null && isSameTarget(it, mute) }
        // The replaced mute's window carries over, so that what it held back is still delivered.
        val startMs = (replaced.map { it.startMs } + listOfNotNull(sinceMs) + now).min()
        val added = mute.copy(
            threadId = mute.threadId ?: replaced.firstNotNullOfOrNull { it.threadId },
            numbers = mute.numbers.ifEmpty { replaced.firstOrNull()?.numbers.orEmpty() },
            startMs = startMs,
            untilMs = mute.duration.lengthMs?.let { now + it },
        )
        current - replaced.toSet() + added
    }

    private fun change(transform: (List<MuteRecord>, Long) -> List<MuteRecord>) {
        synchronized(lock) {
            val now = phoneTime.phoneNowMs()
            val next = transform(settled(records, now), now)
            if (next != records) {
                records = next
                store(next)
            }
            armClockLocked(now)
        }
        _active.update { synchronized(lock) { activeLocked() } }
    }

    private fun recordsNow(): List<MuteRecord> = synchronized(lock) { settled(records, phoneTime.phoneNowMs()) }

    private fun settled(current: List<MuteRecord>, now: Long): List<MuteRecord> = current
        .map { record ->
            val until = record.untilMs
            if (record.endedMs == null && until != null && now >= until) ended(record, until) else record
        }
        .filterNot { record -> record.endedMs?.let { now - it > GIVE_UP_MS } == true }

    private fun ended(record: MuteRecord, atMs: Long): MuteRecord =
        record.copy(endedMs = atMs, isCatchUp = settings.messagesMuteCatchUp())

    private fun isTripInForce(record: MuteRecord): Boolean =
        record.duration == MuteDuration.TRIP && record.endedMs == null

    /**
     * When the trip of [record] ended: the car-off time when that lies in the mute, else [now],
     * as the car-off can be noticed long after it (sleep, restart).
     */
    private fun tripEndMs(record: MuteRecord, now: Long): Long =
        settings.lastOffPhoneMs()?.takeIf { it > record.startMs } ?: maxOf(now, record.startMs)

    /** `delay` stands still in deep sleep, so the end is checked again at least once a minute. */
    private fun armClockLocked(now: Long) {
        clock?.cancel()
        clock = null
        val background = scope ?: return
        val nextEndMs = records.filter { it.endedMs == null }.mapNotNull { it.untilMs }.minOrNull() ?: return
        clock = background.launch {
            delay((nextEndMs - now).coerceIn(0L, RECHECK_MS))
            refresh()
        }
    }

    private fun activeLocked(): List<ActiveMute> = records
        .filter { it.endedMs == null }
        .sortedWith(compareBy<MuteRecord> { it.kind != MuteKind.EVERYONE }.thenBy { normalizedName(it.name) })
        .map { ActiveMute(it.id, it.kind, it.name, it.duration, it.untilMs) }

    private fun isInWindow(record: MuteRecord, atMs: Long): Boolean =
        atMs >= record.startMs && atMs <= (record.endedMs ?: Long.MAX_VALUE)

    private fun covers(record: MuteRecord, chat: ChatIdentity): Boolean = when (record.kind) {
        MuteKind.EVERYONE -> true
        MuteKind.GROUP -> chat.isGroup && record.threadId == chat.threadId
        MuteKind.CONTACT -> !chat.isGroup && isSameContact(record, chat)
    }

    private fun isSameContact(record: MuteRecord, chat: ChatIdentity): Boolean {
        if (record.threadId != null && record.threadId == chat.threadId) return true
        val recordNumbers = record.numbers.filter(::isDialable)
        val chatNumbers = chat.numbers.filter(::isDialable)
        if (recordNumbers.isNotEmpty() && chatNumbers.isNotEmpty()) {
            return recordNumbers.any { left -> chatNumbers.any { right -> isSameNumber(left, right) } }
        }
        val name = normalizedName(record.name)
        return name.isNotEmpty() && name == normalizedName(chat.name)
    }

    /** An SMS sender such as a company name comes as a number without digits; it matches by name. */
    private fun isDialable(number: MuteNumber): Boolean = number.raw.any { it.isDigit() }

    private fun isSameTarget(old: MuteRecord, new: MuteRecord): Boolean {
        if (old.kind != new.kind) return false
        return covers(old, ChatIdentity(new.threadId, new.kind == MuteKind.GROUP, new.name, new.numbers))
    }

    private fun isSameNumber(left: MuteNumber, right: MuteNumber): Boolean =
        MessageContacts.numbersMatch(sendNumber(left), sendNumber(right))

    private fun sendNumber(number: MuteNumber): SendNumber = SendNumber(
        raw = number.raw,
        e164 = number.e164,
        kind = null,
        label = null,
        primary = false,
        entity = Entity.ContactNumber(label = null, number = number.raw),
    )

    private fun normalizedName(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFD)
        .replace(MARKS, "")
        .lowercase(Locale.ROOT)
        .replace(WHITESPACE, " ")
        .trim()

    private fun newId(): String = UUID.randomUUID().toString()

    /** A corrupt value reads as no mutes. A stored trip mute ends here: the app restarted (M-3). */
    private fun load(): List<MuteRecord> {
        val stored = runCatching {
            val raw = settings.messagesMutes()
            if (raw.isBlank()) return emptyList()
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { fromJson(array.getJSONObject(it)) }
        }.getOrElse { error ->
            Log.w(TAG, "mute list unreadable: ${error.javaClass.simpleName}")
            return emptyList()
        }
        val now = phoneTime.phoneNowMs()
        val loaded = stored.map { if (isTripInForce(it)) ended(it, tripEndMs(it, now)) else it }
        if (loaded != stored) store(loaded)
        return loaded
    }

    private fun store(current: List<MuteRecord>) {
        val array = JSONArray()
        current.forEach { array.put(toJson(it)) }
        settings.setMessagesMutes(array.toString())
    }

    private fun toJson(record: MuteRecord): JSONObject {
        val numbers = JSONArray()
        record.numbers.forEach { numbers.put(JSONObject().put("raw", it.raw).putOpt("e164", it.e164)) }
        return JSONObject()
            .put("id", record.id)
            .put("kind", record.kind.wire)
            .putOpt("thread", record.threadId)
            .put("name", record.name)
            .put("numbers", numbers)
            .put("duration", record.duration.wire)
            .put("start", record.startMs)
            .putOpt("until", record.untilMs)
            .putOpt("ended", record.endedMs)
            .put("catch_up", record.isCatchUp)
    }

    /** Null for an entry of an unknown kind or duration. */
    private fun fromJson(json: JSONObject): MuteRecord? {
        val kind = MuteKind.entries.firstOrNull { it.wire == json.optString("kind") } ?: return null
        val duration = MuteDuration.fromWire(json.optString("duration")) ?: return null
        val numbers = json.optJSONArray("numbers") ?: JSONArray()
        return MuteRecord(
            id = json.getString("id"),
            kind = kind,
            threadId = json.optString("thread").takeIf { it.isNotEmpty() },
            name = json.optString("name"),
            numbers = (0 until numbers.length()).map { index ->
                val number = numbers.getJSONObject(index)
                MuteNumber(number.getString("raw"), number.optString("e164").takeIf { it.isNotEmpty() })
            },
            duration = duration,
            startMs = json.getLong("start"),
            untilMs = if (json.has("until")) json.getLong("until") else null,
            endedMs = if (json.has("ended")) json.getLong("ended") else null,
            isCatchUp = json.optBoolean("catch_up"),
        )
    }

    /** One mute; [endedMs] is null while it is in force, [isCatchUp] is decided when it ends. */
    private data class MuteRecord(
        val id: String,
        val kind: MuteKind,
        val threadId: String?,
        val name: String,
        val numbers: List<MuteNumber>,
        val duration: MuteDuration,
        val startMs: Long,
        val untilMs: Long? = null,
        val endedMs: Long? = null,
        val isCatchUp: Boolean = false,
    )

    private companion object {
        const val TAG = "MessageMutes"
        const val RECHECK_MS = 60_000L

        /** `messages.active` reaches no further back (M-9). */
        const val GIVE_UP_MS = 24 * 60 * 60_000L
        val MARKS = Regex("\\p{M}+")
        val WHITESPACE = Regex("\\s+")
    }
}
