package com.bydmate.app.voice.online

/** What to do after a streaming request failed. */
enum class RetryDecision {
    /** No audio of this clause was committed: re-request it (free, nothing to repeat). */
    RETRY_CLAUSE,

    /** Reconnect the same provider from the ledger's resume point. */
    RECONNECT,

    /** Bounds exhausted or the provider is unusable: speak the remainder locally. */
    LOCAL,
}

/**
 * Bounded retry accounting for streaming synthesis.
 *
 * A failure before any audio of the clause reached the engine gets one free retry: nothing was
 * heard, so re-requesting the clause costs no repetition and does not consume a reconnect slot.
 * Once audio was committed, failures are reconnects, capped per clause and per reply so a broken
 * network cannot loop forever; past the cap the caller switches to the offline voice with the
 * exact remaining text. The free retry and the reconnect counters are independent, so an unheard
 * clause gets one RETRY_CLAUSE followed by the full reconnect budget.
 *
 * Pure JVM. Not thread-safe (one router turn owns it).
 */
class RetryPolicy(
    private val maxReconnectsPerClause: Int = MAX_PER_CLAUSE,
    private val maxReconnectsTotal: Int = MAX_TOTAL,
) {
    private val reconnectsByClause = mutableMapOf<Int, Int>()
    private val heardClauses = mutableSetOf<Int>()
    private val freeRetryUsed = mutableSetOf<Int>()
    private var totalReconnects = 0

    /** Records that the first audio chunk of [clauseId] was committed to playback. */
    fun onFirstChunk(clauseId: Int) {
        heardClauses += clauseId
    }

    /** Records that another audio chunk of [clauseId] was committed; idempotent per clause. */
    fun onChunk(clauseId: Int) {
        heardClauses += clauseId
    }

    /** Marks [clauseId] as fully played; releases its per-clause accounting. */
    fun onSuccess(clauseId: Int) {
        reconnectsByClause.remove(clauseId)
        heardClauses.remove(clauseId)
        freeRetryUsed.remove(clauseId)
    }

    /** Decides the next step and accounts for the attempt. */
    fun onFailure(clauseId: Int): RetryDecision {
        val heard = clauseId in heardClauses
        if (!heard && freeRetryUsed.add(clauseId)) {
            return RetryDecision.RETRY_CLAUSE
        }
        val attempts = reconnectsByClause[clauseId] ?: 0
        if (attempts >= maxReconnectsPerClause || totalReconnects >= maxReconnectsTotal) {
            return RetryDecision.LOCAL
        }
        reconnectsByClause[clauseId] = attempts + 1
        totalReconnects++
        return RetryDecision.RECONNECT
    }

    /** Delay before the next attempt; grows 150 → 300 → 600 ms as reconnects accumulate. */
    fun backoffMs(clauseId: Int): Long {
        val attempts = (reconnectsByClause[clauseId] ?: 1) - 1
        return minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl attempts.coerceIn(0, 2))
    }

    fun totalReconnects(): Int = totalReconnects

    private companion object {
        const val MAX_PER_CLAUSE = 2
        const val MAX_TOTAL = 3
        const val BASE_BACKOFF_MS = 150L
        const val MAX_BACKOFF_MS = 600L
    }
}
