package com.bydmate.app.voice

/**
 * What [AudioCapture] remembers about STREAM_MUSIC around a phone call, so the level from before it
 * survives a write the head unit ignored or undid, a mute that landed before the call was noticed
 * and a mute lifted late.
 *
 * At most one record, of the last call: the level the stream has to end at, the level our duck or
 * hold had on it then, and whether there is a claim on the former. A stack that ends during the call,
 * or inside the window after it while it had one at the call, leaves a claim. The record lasts until
 * [WINDOW_MS] after the first reading that finds the call over. Plain state without IO: the caller
 * serialises access and passes the time of the call clock.
 */
internal class CallAftermath {
    private class Record(var level: Int, val leftover: Int?, var callNumber: Int) {
        var isOwed = false
        var isMuteUndone = false
        var overSinceMs: Long? = null
    }

    // A level found on the stream that our stack had not written.
    private class Change(val previousRestore: Int, val ownLevel: Int, val found: Int, val atMs: Long)

    // Two readings without a duck, hold or call, at least HISTORY_STEP_MS apart.
    private class IdleHistory {
        private var older: Int? = null
        private var newer: Int? = null
        private var newerAtMs = 0L

        fun note(level: Int, nowMs: Long) {
            if (newer != null && nowMs - newerAtMs < HISTORY_STEP_MS) return
            older = newer
            newer = level
            newerAtMs = nowMs
        }

        // Our own write: nothing older counts any more.
        fun reset(level: Int, nowMs: Long) {
            older = level
            newer = level
            newerAtMs = nowMs
        }

        // A reading old enough not to show a mute of the call that is only now noticed.
        fun levelBefore(nowMs: Long): Int? =
            if (nowMs - newerAtMs >= HISTORY_STEP_MS) newer else older ?: newer
    }

    private var record: Record? = null
    private var recentChange: Change? = null
    private val idle = IdleHistory()

    /** The level claimed for the stream until the window ends, else null. */
    val owedLevel: Int? get() = record?.takeIf { it.isOwed }?.level

    /** The level our stack had on the stream when the call was noticed, or null without a stack. */
    val leftover: Int? get() = record?.leftover

    /** Notes the stream while neither a duck or hold nor a call is live. */
    fun noteIdleLevel(level: Int, nowMs: Long) {
        // The car may still be changing the stream: nothing to learn from it yet. A claimed record
        // is dropped by settle(), so the caller sees the claim end.
        if (record?.isOwed == true || lastingRecord(nowMs) != null) return
        idle.note(level, nowMs)
    }

    /** Notes that a stack with restore level [previousRestore], last writing [ownLevel], read [found]. */
    fun noteChange(previousRestore: Int, ownLevel: Int, found: Int, nowMs: Long) {
        recentChange = Change(previousRestore, ownLevel, found, nowMs)
    }

    /**
     * Records call [callNumber] on its first sighting; later sightings only restart the window.
     * [liveRestore] and [liveLevel] are those of a live stack, else null.
     *
     * A mute found just before belongs to the call: returns the restore level from before it, which a
     * live stack takes back and an ended one still owes. Null otherwise.
     */
    fun onCallSeen(callNumber: Int, liveRestore: Int?, liveLevel: Int?, nowMs: Long): Int? {
        val mute = recentChange?.takeIf {
            it.found <= AudioCapture.DUCK_VOLUME_INDEX && nowMs - it.atMs <= LATE_CALL_MS
        }
        recentChange = null
        // A second call under an open claim keeps the levels of the first, unless a stack since then
        // has its own: a live one, or one that had just read this call's mute.
        record?.takeIf { it.callNumber == callNumber || (it.isOwed && liveRestore == null && mute == null) }?.let {
            // The second call can leave a mute of its own.
            if (it.callNumber != callNumber) it.isMuteUndone = false
            it.callNumber = callNumber
            it.overSinceMs = null
            return null
        }
        val level = mute?.previousRestore ?: liveRestore ?: idle.levelBefore(nowMs)
        record = level?.let { Record(it, mute?.ownLevel ?: liveLevel, callNumber) }
        record?.isOwed = mute != null && liveRestore == null
        return mute?.previousRestore
    }

    /** The stack ended during the call: its restore level stays owed until [settle] decides. */
    fun owe() {
        record?.isOwed = true
    }

    /**
     * The stack ended outside a call with [level] back on the stream. Inside the window of a call
     * that found a stack, [level] is claimed: the head unit may still put its own level back.
     */
    fun onStackEnded(level: Int, nowMs: Long) {
        idle.reset(level, nowMs)
        val recent = lastingRecord(nowMs) ?: return
        recent.level = level
        recent.isOwed = recent.leftover != null
    }

    /** The user set [level]: it replaces the recorded level, and without a live stack the record. */
    fun onExplicitLevel(level: Int, isStackLive: Boolean, nowMs: Long) {
        recentChange = null
        if (isStackLive) {
            record?.level = level
            return
        }
        record = null
        idle.reset(level, nowMs)
    }

    /**
     * Returns the level to write now that the call is over and [live] is on the stream, or null. The
     * claimed level is written over the leftover, and once over a mute, which the car or our own
     * release of a stack that had read it can leave behind; any other level is left alone. The head
     * unit may set its level back a moment after the call, so the claim lasts until the window ends.
     */
    fun settle(live: Int, nowMs: Long): Int? {
        val owed = lastingRecord(nowMs)?.takeIf { it.isOwed } ?: return null
        if (live == owed.level) return null
        if (live == owed.leftover) return owed.level
        // Once only: a knob turned down again after that is the driver's.
        if (live > AudioCapture.DUCK_VOLUME_INDEX || owed.isMuteUndone) return null
        owed.isMuteUndone = true
        return owed.level
    }

    /**
     * Returns the level a new duck or hold has to restore when it finds [current] on the stream.
     * Inside the window, a muted stream or a claimed leftover still shows the call: the recorded
     * level is returned. Any other level is the driver's and replaces the recorded one.
     */
    fun takeBaseline(current: Int, nowMs: Long): Int {
        val recent = lastingRecord(nowMs) ?: return current
        val isStillTheCalls = current <= AudioCapture.DUCK_VOLUME_INDEX ||
            (recent.isOwed && current == recent.leftover)
        if (!isStillTheCalls) recent.level = current
        return recent.level
    }

    /**
     * Returns true when [found], read under a duck or hold inside the window, is the head unit
     * putting back the level that stack had on the stream at the call.
     */
    fun isLateRestore(found: Int, nowMs: Long): Boolean {
        val recent = lastingRecord(nowMs) ?: return false
        return found == recent.leftover && found != recent.level
    }

    // Drops the record once its window ran out. Only called while no call holds the stream.
    private fun lastingRecord(nowMs: Long): Record? {
        val current = record ?: return null
        val since = current.overSinceMs ?: nowMs.also { current.overSinceMs = it }
        if (nowMs - since >= WINDOW_MS) record = null
        return record
    }

    private companion object {
        private const val HISTORY_STEP_MS = 3_000L
        // The call state is polled and relayed by the link: a mute can precede it by this much.
        private const val LATE_CALL_MS = 3_000L
        private const val WINDOW_MS = 10_000L
    }
}
