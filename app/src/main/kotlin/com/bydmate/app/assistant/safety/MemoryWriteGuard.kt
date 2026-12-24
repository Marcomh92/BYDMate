package com.bydmate.app.assistant.safety

/** Decision of the memory write guard for one memory write (AV-09). */
enum class MemoryWriteDecision(val wire: String) {
    /** The write may proceed. */
    ALLOWED("allowed"),

    /** The current or the previous turn received an untrusted tool result; refuse the write. */
    BLOCKED_UNTRUSTED("blocked_untrusted"),

    /** Memory writes never run in automation or system turns; both reuse this status (`not_in_automation`). */
    DENIED_AUTOMATION("not_in_automation"),
}

/**
 * The AV-09 write guard for `remember`, `forget` and `set_place` (Section 4.12).
 *
 * A write is refused when the current live turn or the turn before it received an untrusted tool
 * result (for example `web_search`), and denied outright in automation and system turns
 * (Section 4.10 item 1: system turns never write memory). Both denied origins share
 * [MemoryWriteDecision.DENIED_AUTOMATION], so the tool status and wire value stay unchanged.
 *
 * The caller drives the live turn lifecycle: [onTurnStart] when a turn begins, [markTainted] for
 * every untrusted tool result in that turn, and [onTurnComplete] when the turn ends (committed,
 * failed or cancelled). A detached automation turn checks [check] with [ActionOrigin.AUTOMATION]
 * and does not call the turn transitions, so it neither taints nor clears the live conversation's
 * state.
 */
class MemoryWriteGuard {
    private var previousTurnTainted = false
    private var currentTurnTainted = false

    /** Starts a live turn: the current turn begins untainted; the completed previous turn is kept. */
    @Synchronized
    fun onTurnStart() {
        currentTurnTainted = false
    }

    /** Marks the current turn tainted because a tool produced untrusted content in it. */
    @Synchronized
    fun markTainted() {
        currentTurnTainted = true
    }

    /** Ends the live turn: its taint becomes the previous turn's taint for the next turn. */
    @Synchronized
    fun onTurnComplete() {
        previousTurnTainted = currentTurnTainted
        currentTurnTainted = false
    }

    /**
     * Decides a memory write in a turn with [origin]. Automation and system turns are denied;
     * otherwise the write is blocked while the current or the previous turn is tainted.
     */
    @Synchronized
    fun check(origin: ActionOrigin): MemoryWriteDecision {
        if (origin == ActionOrigin.AUTOMATION || origin == ActionOrigin.SYSTEM) {
            return MemoryWriteDecision.DENIED_AUTOMATION
        }
        return if (currentTurnTainted || previousTurnTainted) {
            MemoryWriteDecision.BLOCKED_UNTRUSTED
        } else {
            MemoryWriteDecision.ALLOWED
        }
    }

    /** Clears both taint flags; called when the conversation ends. */
    @Synchronized
    fun reset() {
        previousTurnTainted = false
        currentTurnTainted = false
    }
}
