package com.bydmate.app.assistant.safety

/** Decision of the memory write guard for one memory write (AV-09). */
enum class MemoryWriteDecision(val wire: String) {
    /** The write may proceed. */
    ALLOWED("allowed"),

    /** The current or the previous turn received untrusted content; refuse the write. */
    BLOCKED_UNTRUSTED("blocked_untrusted"),

    /** Memory writes never run in automation or system turns; both reuse this status (`not_in_automation`). */
    DENIED_AUTOMATION("not_in_automation"),
}

/**
 * The AV-09 write guard for `remember`, `forget` and `set_place` (Section 4.12, HAR-09).
 *
 * A write is refused when the current live driver turn or the turn before it received untrusted
 * content (for example `web_search`, an untrusted trigger block, or injected message text), and
 * denied outright in automation and system turns (Section 4.10 item 1: system turns never write
 * memory). Both denied origins share [MemoryWriteDecision.DENIED_AUTOMATION], so the tool status
 * and wire value stay unchanged.
 *
 * The caller drives the taint window for live **driver** turns only: [onTurnStart] when a driver
 * turn begins, [markTainted] for every untrusted tool result or untrusted text in that turn, and
 * [onTurnComplete] when the driver turn ends (committed, failed or cancelled). A SYSTEM turn does
 * not call those transitions, so it never clears the driver turn's taint (HAR-09 / PRO-08); when a
 * SYSTEM turn carries untrusted trigger blocks the caller reports [onUntrustedTrigger], which
 * taints the following driver turn and the turn after it (D-9): the first following driver turn
 * is the first to carry the untrusted trigger in its history, so it is "the turn" and the next
 * one is "the turn after it". A detached automation turn checks [check] with
 * [ActionOrigin.AUTOMATION] and calls no transitions.
 */
class MemoryWriteGuard {
    private var previousTurnTainted = false
    private var currentTurnTainted = false
    private var untrustedTriggerTainted = false

    /** Starts a live driver turn: the current turn begins untainted; the previous turn is kept. */
    @Synchronized
    fun onTurnStart() {
        currentTurnTainted = false
    }

    /** Marks the current driver turn tainted because it received untrusted content. */
    @Synchronized
    fun markTainted() {
        currentTurnTainted = true
    }

    /**
     * A SYSTEM turn carried untrusted trigger blocks: the following driver turn (and the turn
     * after it, D-9) is tainted even though SYSTEM turns never move the driver-turn window.
     */
    @Synchronized
    fun onUntrustedTrigger() {
        untrustedTriggerTainted = true
    }

    /**
     * Ends the live driver turn: its taint, or a pending untrusted-trigger taint, becomes the
     * previous turn's taint for the next turn.
     */
    @Synchronized
    fun onTurnComplete() {
        previousTurnTainted = currentTurnTainted || untrustedTriggerTainted
        currentTurnTainted = false
        untrustedTriggerTainted = false
    }

    /**
     * Decides a memory write in a turn with [origin]. Automation and system turns are denied;
     * otherwise the write is blocked while the current or the previous turn is tainted or an
     * untrusted SYSTEM trigger awaits its following turn.
     */
    @Synchronized
    fun check(origin: ActionOrigin): MemoryWriteDecision {
        if (origin == ActionOrigin.AUTOMATION || origin == ActionOrigin.SYSTEM) {
            return MemoryWriteDecision.DENIED_AUTOMATION
        }
        return if (currentTurnTainted || previousTurnTainted || untrustedTriggerTainted) {
            MemoryWriteDecision.BLOCKED_UNTRUSTED
        } else {
            MemoryWriteDecision.ALLOWED
        }
    }

    /** Clears every taint flag; called when the conversation ends. */
    @Synchronized
    fun reset() {
        previousTurnTainted = false
        currentTurnTainted = false
        untrustedTriggerTainted = false
    }
}
