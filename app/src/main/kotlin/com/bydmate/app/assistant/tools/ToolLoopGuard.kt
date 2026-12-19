package com.bydmate.app.assistant.tools

/**
 * Per-turn loop guard (Section 4.6): the third identical call in one turn returns
 * `repeated_call`, and every such result is a strike; two strikes end the turn.
 */
internal class ToolLoopGuard {

    private val counts = HashMap<String, Int>()

    /** Number of `repeated_call` strikes so far this turn. */
    var strikes: Int = 0
        private set

    /**
     * Records one attempted call identified by [key]. Returns true when the call may run; returns
     * false (and adds a strike) from the third identical call onward.
     */
    fun record(key: String): Boolean {
        val count = (counts[key] ?: 0) + 1
        counts[key] = count
        if (count < REPEATED_CALL_THRESHOLD) return true
        strikes++
        return false
    }

    companion object {
        /** The call number that is rejected as a repeated call. */
        const val REPEATED_CALL_THRESHOLD = 3

        /** Number of strikes that ends the turn. */
        const val MAX_STRIKES = 2
    }
}
