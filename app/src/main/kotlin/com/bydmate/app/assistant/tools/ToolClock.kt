package com.bydmate.app.assistant.tools

/** Monotonic millisecond clock for tool budgets and durations; injectable for tests. */
fun interface ToolClock {
    /** Milliseconds from an arbitrary fixed origin; only differences are meaningful. */
    fun nowMs(): Long

    companion object {
        /** Monotonic clock backed by [java.lang.System.nanoTime]. */
        val System: ToolClock = ToolClock { java.lang.System.nanoTime() / 1_000_000L }
    }
}
