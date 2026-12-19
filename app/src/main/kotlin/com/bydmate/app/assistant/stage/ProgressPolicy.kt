package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantBudgets
import com.bydmate.app.assistant.core.TurnOrigin

/**
 * Timing rules for the Stage's progress timers (Section 4.10): the wait cue of a turn with
 * nothing audible yet, and the stall fallback of a surface whose anchor audio never starts.
 */
class ProgressPolicy(
    /** Delay into a turn after which the wait cue may play while a round or tool runs. */
    private val waitCueMs: Long = AssistantBudgets.WAIT_CUE_MS,
    /** Delay after which an anchored surface is shown when its anchor's audio never starts. */
    private val stallFallbackMs: Long = AssistantBudgets.STALL_FALLBACK_MS,
) {
    /**
     * The wait-cue delay for a turn started with [origin], or null when the turn gets no wait
     * cue: typed and automation turns never get one, and the "Wait cue" setting turns it off.
     */
    fun waitCueDelay(origin: TurnOrigin, enabled: Boolean): Long? {
        if (!enabled) return null
        return when (origin) {
            TurnOrigin.TYPED, TurnOrigin.AUTOMATION -> null
            else -> waitCueMs
        }
    }

    /** The delay before an anchored surface is shown when its anchor's audio never starts. */
    fun stallFallbackDelay(): Long = stallFallbackMs
}
