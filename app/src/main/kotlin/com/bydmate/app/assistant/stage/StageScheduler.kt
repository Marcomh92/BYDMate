package com.bydmate.app.assistant.stage

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One timer scheduled with [StageScheduler]; [cancel] is idempotent and prevents a pending task from running. */
fun interface StageTimer {
    fun cancel()
}

/**
 * Timer seam of the Stage (Section 4.10): every delay of the stage timeline (wait cue, stall
 * fallback, card time, listening windows, call announcement deadlines) is scheduled here.
 *
 * Injected so P2-T1 runs the timelines on virtual time: a fake scheduler reads the same virtual
 * clock the Stage reads through its `clock`, schedules `dueAt = now + delayMs` and runs the due
 * tasks when the test advances that clock.
 */
fun interface StageScheduler {
    /**
     * Schedules [task] to run once after [delayMs] milliseconds (relative to the moment of the
     * call) on the scheduler's own thread; returns the handle that cancels it.
     */
    fun schedule(delayMs: Long, task: () -> Unit): StageTimer
}

/**
 * Production [StageScheduler] over a coroutine scope: each timer is a `delay` on [scope]'s
 * dispatcher. A task that throws is logged and does not reach the scope, so one failing sink
 * never cancels the other Stage timers; cancelling the timer cancels the pending `delay`.
 */
class CoroutineStageScheduler(private val scope: CoroutineScope) : StageScheduler {
    override fun schedule(delayMs: Long, task: () -> Unit): StageTimer {
        val job: Job = scope.launch {
            delay(delayMs)
            runCatching { task() }.onFailure { error -> Log.w(TAG, "stage timer task failed", error) }
        }
        return StageTimer { job.cancel() }
    }

    private companion object {
        const val TAG = "AssistantStage"
    }
}
