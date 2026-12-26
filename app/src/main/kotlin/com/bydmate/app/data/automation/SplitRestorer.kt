package com.bydmate.app.data.automation

import android.app.usage.UsageStatsManager
import android.content.Context
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.di.AssistantApplicationScope
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long a split start may hang before later launches stop waiting for it. */
private const val RESTORE_LIMIT_MS = 30_000L

private val NAVIGATOR_PACKAGES: Set<String> =
    NavPackages.GOOGLE_MAPS + NavPackages.YANDEX_NAVI + NavPackages.YANDEX_MAPS +
        RouteNavigatorUris.DGIS_PACKAGE + RouteNavigatorUris.WAZE_PACKAGE

/**
 * The split pair launches owe the driver back, shared by the assistant and automation.
 *
 * A launch that leaves split screen claims a [Duty] and restores through it, in [scope], so the
 * pair comes back although the launch returned or was cancelled. A newer launch takes over a
 * duty whose split start has not begun, so no old restore lands on its route, and waits for one
 * that has. A restore is dropped when the driver meanwhile used split screen ([splitState]) or,
 * after the route was sent, brought another app to the front ([resumedSince]).
 */
@Singleton
class SplitRestorer(
    private val scope: CoroutineScope,
    private val splitState: StateFlow<SplitSessionState>? = null,
    /** The package last brought to the front since the epoch-millisecond argument, null when none. */
    private val resumedSince: (Long) -> String? = { null },
) {

    @Inject
    constructor(
        @AssistantApplicationScope scope: CoroutineScope,
        @ApplicationContext context: Context,
        splitSession: SplitSessionManager,
    ) : this(scope, splitSession.state, { sinceMs -> latestResumedPackage(context, sinceMs) })

    /** Result of [claim]. */
    sealed interface Claim {
        /** A split start of an earlier launch is still under way: launching now would collide. */
        data object Busy : Claim

        /** The launch may go on; [duty] is null when there is no pair to restore. */
        data class Free(val duty: Duty?) : Claim
    }

    private var latest: Duty? = null

    /** True while a restore is scheduled or under way. */
    val isRestoring: Boolean
        @Synchronized get() = latest?.isPending == true

    /** Waits at most [timeoutMs] for the pending restore; false when it is still pending then. */
    suspend fun awaitIdle(timeoutMs: Long): Boolean {
        val pending = synchronized(this) { latest?.takeIf { it.isPending } } ?: return true
        return withTimeoutOrNull(timeoutMs) { pending.finished.join() } != null
    }

    /**
     * The duty of a launch that is about to start: for the pair [standing] now or, without one,
     * the pair an earlier launch still owes. Waits at most [waitMs] for a split start under way.
     */
    suspend fun claim(standing: () -> SplitPair?, waitMs: Long): Claim {
        while (true) {
            val underWay = synchronized(this) {
                val owed = latest?.takeUnless { it.finished.isCompleted }
                if (owed?.isStarting != true) return Claim.Free(takeOver(owed, standing()))
                owed
            }
            if (withTimeoutOrNull(waitMs) { underWay.finished.join() } == null) return Claim.Busy
        }
    }

    private fun takeOver(owed: Duty?, standing: SplitPair?): Duty? {
        val inherited = owed?.takeIf { it.isWanted() }?.pair
        owed?.revoke()
        latest = (standing ?: inherited)?.let { Duty(it) }
        return latest
    }

    /** The obligation of one launch to put [pair] back. */
    inner class Duty internal constructor(val pair: SplitPair) {
        internal val finished = Job()
        internal var isStarting = false
            private set
        private var isScheduled = false
        private var isRevoked = false

        @Volatile
        private var isScreenTaken = false
        private var sentAtMs: Long? = null
        private var watching: Job? = null

        internal val isPending: Boolean get() = isScheduled && !finished.isCompleted

        /** Call once split screen has been left: any split session from here on is the driver's. */
        fun onSplitLeft() {
            val state = splitState ?: return
            watching = scope.launch(Dispatchers.Unconfined) {
                state.first { it !is SplitSessionState.Idle }
                isScreenTaken = true
            }
        }

        /** Call once the navigation app was reached. */
        fun onSent() {
            sentAtMs = System.currentTimeMillis()
        }

        /**
         * Runs [settle] and then [start] in [scope], on the caller's dispatcher; cancelling an
         * awaiter stops neither. The result is null when the pair came back or the restore was
         * dropped, otherwise the reason from [start], which must not throw.
         */
        suspend fun restore(
            settle: suspend () -> Unit,
            start: suspend () -> String?,
            log: (String) -> Unit,
        ): Deferred<String?> {
            val context = coroutineContext.minusKey(Job)
            synchronized(this@SplitRestorer) { isScheduled = true }
            val restoring = scope.async(context, CoroutineStart.UNDISPATCHED) {
                settle()
                if (!beginStart()) {
                    log("navigate split: restore=skipped")
                    return@async null
                }
                val attempt = scope.async(context, CoroutineStart.UNDISPATCHED) { start() }
                val isDone = withTimeoutOrNull(RESTORE_LIMIT_MS) { attempt.join() } != null
                if (isDone) attempt.await() else "split screen did not start in time"
            }
            restoring.invokeOnCompletion {
                watching?.cancel()
                finished.complete()
            }
            return restoring
        }

        internal fun isWanted(): Boolean =
            !isScreenTaken && splitState?.value !is SplitSessionState.Active && isNavigationInFront()

        internal fun revoke() {
            isRevoked = true
            watching?.cancel()
            finished.complete()
        }

        private fun beginStart(): Boolean = synchronized(this@SplitRestorer) {
            if (isRevoked || !isWanted()) return false
            // Our own split start must not read as the driver's.
            watching?.cancel()
            isStarting = true
            true
        }

        private fun isNavigationInFront(): Boolean {
            val front = sentAtMs?.let(resumedSince) ?: return true
            return front == pair.narrowPkg || front == pair.widePkg || front in NAVIGATOR_PACKAGES
        }
    }
}

/** A missing usage-stats service or permission reads as "nothing else came to the front". */
private fun latestResumedPackage(context: Context, sinceMs: Long): String? = runCatching {
    val usageStats = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
    usageStats?.let { CameraStateMonitor.latestResumed(it, sinceMs, System.currentTimeMillis() + 1)?.first }
}.getOrNull()
