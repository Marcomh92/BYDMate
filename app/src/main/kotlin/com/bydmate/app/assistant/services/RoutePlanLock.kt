package com.bydmate.app.assistant.services

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex

/**
 * The single lock serializing mutations of the tracked route plan.
 *
 * Shared by [RouteLegAdvancer] (a whole watcher tick, including its next-leg launch),
 * [RouteStarter]'s `add_stop` path (the plan read, update and launch decision) and
 * [RouteStatusService]'s tracked-plan writes (restore/preview confirmation writes and expiry
 * clears, native passed-stop progress, the `END_PLAN` end and the end-gate revalidation), so
 * an in-flight leg advance can neither lose nor interleave an `add_stop`. Launch paths that
 * never touch an existing plan ([RouteStarter]'s new-route starts and the providers) do not
 * take it, so the advancer can launch the next leg while holding it.
 *
 * The critical sections intentionally span suspension (a next-leg launch, a native preview's
 * wait for the Start press and its confirmation): correctness comes first, and no path a held
 * caller reaches re-enters the lock, so there is no deadlock. A caller that waited for the
 * lock keeps the absolute tool deadline it computed before the call; contention can only
 * shorten its remaining budget (a conservative `preview_shown`), never make it overrun the
 * tool timeout.
 */
@Singleton
class RoutePlanLock @Inject constructor() {
    /** The mutex guarding the tracked route plan. */
    internal val mutex: Mutex = Mutex()
}
