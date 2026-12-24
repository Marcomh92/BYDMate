package com.bydmate.app.assistant.ports

import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.phonelink.PhoneCallType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The `filter` argument of `call_history` (Appendix A). */
enum class CallHistoryFilter(val wire: String) {
    MISSED("missed"),
    INCOMING("incoming"),
    OUTGOING("outgoing"),
    ALL("all"),
    ;

    /** The call types this filter asks a source for. */
    fun callTypes(): List<PhoneCallType> = when (this) {
        MISSED -> listOf(PhoneCallType.MISSED, PhoneCallType.REJECTED)
        INCOMING -> listOf(PhoneCallType.INCOMING)
        OUTGOING -> listOf(PhoneCallType.OUTGOING)
        ALL -> listOf(PhoneCallType.MISSED, PhoneCallType.INCOMING, PhoneCallType.OUTGOING, PhoneCallType.REJECTED)
    }

    companion object {
        /** The filter named [raw], or null when it is not one of the schema values. */
        fun fromWire(raw: String?): CallHistoryFilter? = entries.firstOrNull { it.wire == raw }
    }
}

/** One grouped call-log entry of `call_history` (Appendix A), newest first. */
data class CallHistoryEntry(
    val ref: EntityRef,
    val name: String,
    val type: String,
    val atMs: Long,
    val count: Int,
)

/** Outcome of [CallHistoryPort.query]. */
sealed interface CallHistoryQueryResult {
    /**
     * Calls were read (possibly none). [asOfMs] is the wall-clock time a PBAP listing was read,
     * which the result carries as `as_of`; it is null when the link answered.
     */
    data class Loaded(val entries: List<CallHistoryEntry>, val asOfMs: Long? = null) : CallHistoryQueryResult

    /** Neither the link nor PBAP could be read; `call_history` reports `phone_unavailable`. */
    data object Unavailable : CallHistoryQueryResult
}

/** Largest `limit` the `call_history` schema accepts. */
const val MAX_LIMIT: Int = 10

/**
 * Recent calls from the driver's phone for `call_history` (Section 4.7.1, Appendix A). Implemented
 * by `CallHistoryService`, which prefers the link's `call_log.query` and falls back to PBAP.
 */
interface CallHistoryPort {
    /**
     * Reads up to [limit] grouped entries newest first and registers each caller in [entities]
     * for [turnId]. [budgetMs] bounds the PBAP fallback only.
     */
    suspend fun query(
        filter: CallHistoryFilter,
        limit: Int,
        entities: EntityStore,
        turnId: Long,
        budgetMs: Long = PbapContactsSource.TOTAL_TIMEOUT_MS,
    ): CallHistoryQueryResult
}

private val CLOCK_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

/** Formats an epoch-ms instant as local `HH:mm` (Appendix A `at` and `as_of`). */
internal fun formatClockTime(atMs: Long): String =
    CLOCK_TIME_FORMAT.format(Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault()))
