package com.bydmate.app.agent

import com.bydmate.app.agent.choice.ChoiceClock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext

/**
 * Thread-safe coordinator for interactive surfaces that await the driver's action: an actionable
 * card, a confirmation overlay, a pending option list or a pending two-step call confirmation.
 *
 * While at least one lease is active, [AgentOrchestrator] neither clears the live session on the
 * idle-window expiry nor renews it over budget, so a delayed answer to a visible surface still
 * reaches the conversation it belongs to. Every [acquire] returns a [Token] that callers release
 * on their surface's dismissal, action, timeout, cancellation, replacement or error path. Release
 * is idempotent: an already-released token is never re-activated, and one already pruned at its
 * TTL returns `false` from [Token.release]. State is memory-only: process death discards both the
 * surfaces and the session.
 *
 * TTLs run on the same monotonic [ChoiceClock] (`elapsedRealtime`) as the choice and selection
 * surfaces, so a device suspend cannot leave a lease outliving or expiring before its surface.
 */
@Singleton
class SessionSurfaceLease @Inject constructor(
    clock: ChoiceClock,
) {
    /** Test seam — monotonic millis in the same domain as the choice/selection TTL clocks. */
    internal var nowMs: () -> Long = { clock.nowMs() }

    private val lock = Any()
    private val tokens = LinkedHashMap<String, Token>()
    private var epoch = 0L

    /**
     * One acquired surface lease. [release] is idempotent and safe from any thread; it returns
     * true only for the call that actually removed the token from the active lease set.
     */
    class Token internal constructor(
        private val owner: SessionSurfaceLease,
        /** Caller-chosen key for the surface; a new acquire with the same id replaces this token. */
        val surfaceId: String,
        internal val expiresAtMs: Long,
    ) {
        internal var released: Boolean = false

        /** True while this token is still the active lease for its surface. */
        val isActive: Boolean get() = owner.isTokenActive(this)

        /** Releases the lease if it is still held; idempotent. */
        fun release(): Boolean = owner.release(this)
    }

    /**
     * Single-owner lease slot for a surface manager. [acquire] asks the coordinator for the new
     * token before dropping the previous one, so replacing a token for the same surface id is
     * atomic inside the coordinator and the active count never dips to zero between two surfaces
     * of one handoff; [release] is the single audit point for the release-then-forget invariant.
     * Not synchronized itself: callers hold their own lock.
     */
    class Slot internal constructor(private val lease: SessionSurfaceLease?) {
        private var token: Token? = null

        /**
         * Acquires or replaces the lease for [surfaceId], releasing any prior token afterward.
         * A null [ttlMs] (the default) holds the lease until [release]; callers whose surface has
         * its own hide timer should use it so a delayed timer cannot outlive a shorter TTL.
         */
        fun acquire(surfaceId: String, ttlMs: Long? = null) {
            val next = lease?.acquire(surfaceId, ttlMs)
            val previous = token
            token = next
            if (previous !== next) previous?.release()
        }

        /** Releases the held token, if any; idempotent. */
        fun release() {
            token?.release()
            token = null
        }
    }

    /** Creates a [Slot] bound to this coordinator. */
    internal fun slot(): Slot = Slot(this)

    /**
     * Acquires (or replaces) the lease for [surfaceId] and returns its token.
     *
     * A null [ttlMs] holds until [Token.release]; a non-null value bounds a surface whose own
     * cleanup failed, lazily expired on the next query or acquire. A huge [ttlMs] whose deadline
     * would overflow saturates at [Long.MAX_VALUE] instead of wrapping into the past. Inside an
     * automation-origin tool call ([asAutomationOrigin]) the returned token is already released
     * and never counts as active; driver-origin acquisitions on other threads are unaffected.
     */
    fun acquire(surfaceId: String, ttlMs: Long? = null): Token {
        synchronized(lock) {
            val now = nowMs()
            pruneLocked(now)
            if (!allowsAcquire()) {
                return Token(this, surfaceId, Long.MIN_VALUE).apply { released = true }
            }
            val replaced = tokens.remove(surfaceId)
            if (replaced != null) replaced.released = true
            val expiresAt = ttlMs?.let { rawTtl ->
                val ttl = rawTtl.coerceAtLeast(1L)
                if (now > Long.MAX_VALUE - ttl) Long.MAX_VALUE else now + ttl
            } ?: Long.MAX_VALUE
            val token = Token(this, surfaceId, expiresAt)
            tokens[surfaceId] = token
            epoch++
            return token
        }
    }

    /** True unless the calling thread/coroutine is executing an automation-origin tool call. */
    fun allowsAcquire(): Boolean = (automationDepth.get() ?: 0) == 0

    /**
     * Runs [block] marked as an automation-origin tool execution: surface acquisitions inside it
     * (on any dispatcher the coroutine hops to) return inert tokens, while a concurrent driver
     * gesture on another thread keeps acquiring normally. The marker propagates through coroutine
     * context, so it also follows tool code that switches dispatchers.
     */
    suspend fun <T> asAutomationOrigin(block: suspend () -> T): T =
        withContext(AutomationOriginElement) { block() }

    /**
     * True while any surface is awaiting the driver's action. Production guards use this to defer
     * stale-session clearing and budget renewal.
     */
    fun isActive(): Boolean = synchronized(lock) {
        pruneLocked(nowMs())
        tokens.isNotEmpty()
    }

    /** Diagnostic/test seam — number of distinct surfaces currently holding a lease. */
    fun activeCount(): Int = synchronized(lock) {
        pruneLocked(nowMs())
        tokens.size
    }

    /** Diagnostic/test seam — monotonic epoch advanced on every effective acquire, release or expiry. */
    fun generation(): Long = synchronized(lock) {
        pruneLocked(nowMs())
        epoch
    }

    internal fun isTokenActive(token: Token): Boolean = synchronized(lock) {
        pruneLocked(nowMs())
        !token.released && tokens[token.surfaceId] === token
    }

    internal fun release(token: Token): Boolean {
        synchronized(lock) {
            if (token.released) return false
            token.released = true
            val current = tokens[token.surfaceId] === token
            if (current) tokens.remove(token.surfaceId)
            epoch++
            return current
        }
    }

    private fun pruneLocked(now: Long) {
        if (tokens.isEmpty()) return
        val expired = tokens.values.filter { now >= it.expiresAtMs }
        if (expired.isEmpty()) return
        for (token in expired) {
            token.released = true
            tokens.remove(token.surfaceId)
        }
        epoch++
    }

    private object AutomationOriginElement : ThreadContextElement<Int>,
        AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<AutomationOriginElement>

        override val key: CoroutineContext.Key<*> get() = Key

        override fun updateThreadContext(context: CoroutineContext): Int {
            val previous = automationDepth.get() ?: 0
            automationDepth.set(previous + 1)
            return previous
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: Int) {
            automationDepth.set(oldState)
        }
    }

    private companion object {
        val automationDepth: ThreadLocal<Int?> = ThreadLocal.withInitial { 0 }
    }
}
