@file:Suppress("TooManyFunctions") // call-history service, PBAP fallback source and their small shared helpers

package com.bydmate.app.assistant.services

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.agent.contacts.PbapCallEntry
import com.bydmate.app.agent.contacts.PbapCallType
import com.bydmate.app.agent.contacts.PbapContactsSource
import com.bydmate.app.agent.contacts.PbapObexClient
import com.bydmate.app.agent.contacts.PbapVCardParser
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.PhoneContentAccess
import com.bydmate.app.assistant.core.PhoneContentKind
import com.bydmate.app.assistant.core.dialString
import com.bydmate.app.assistant.entities.Entity
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityLevel
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.entities.ModelViews
import com.bydmate.app.assistant.entities.Provenance
import com.bydmate.app.assistant.ports.CallHistoryEntry
import com.bydmate.app.assistant.ports.CallHistoryFilter
import com.bydmate.app.assistant.ports.CallHistoryPort
import com.bydmate.app.assistant.ports.CallHistoryQueryResult
import com.bydmate.app.assistant.ports.MAX_LIMIT
import com.bydmate.app.phonelink.BtChannelArbiter
import com.bydmate.app.phonelink.LinkCapabilities
import com.bydmate.app.phonelink.LinkCallsSource
import com.bydmate.app.phonelink.LinkResult
import com.bydmate.app.phonelink.PhoneCallLogEntry
import com.bydmate.app.phonelink.PhoneCallLogQuery
import com.bydmate.app.phonelink.PhoneCallType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import javax.inject.Named

/** One call-log entry normalised from the link or PBAP source (Section 4.7.1). */
data class CallHistoryRecord(
    val type: PhoneCallType,
    val tsMs: Long,
    val number: String? = null,
    val e164: String? = null,
    val name: String? = null,
    val contactId: String? = null,
)

/** The `call_log.query` call of the link; `LinkCallsSource` implements it in production. */
fun interface LinkCallLogGateway {
    suspend fun query(query: PhoneCallLogQuery): LinkResult<List<PhoneCallLogEntry>>
}

/** Result of a PBAP call-history pull (`telecom/ich.vcf`, `och.vcf`, `mch.vcf`). */
sealed interface PbapCallHistoryRead {
    /**
     * The pull succeeded; [asOfMs] is the wall-clock time the listing was read. [partial] is true
     * when at least one requested listing failed or ran out of budget while others answered.
     */
    data class Loaded(
        val records: List<CallHistoryRecord>,
        val asOfMs: Long,
        val partial: Boolean = false,
    ) : PbapCallHistoryRead

    /** No Bluetooth device answered or no listing could be read. */
    data object Unavailable : PbapCallHistoryRead
}

/** PBAP call-history fallback source (Section 4.7.1); [AndroidPbapCallHistorySource] in production. */
fun interface PbapCallHistorySource {
    /**
     * Reads the listings for [types] within [budgetMs] in total. [PhoneCallType.REJECTED] has no
     * listing of its own and is read from the missed-call listing.
     */
    suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead
}

/**
 * Call history for `call_history` (Section 4.7.1, Appendix A).
 *
 * With the link usable (`link_use_calls` on and the persisted `call_log` capability ready) the
 * newest entries come from `call_log.query` (at most [MAX_SOURCE_ENTRIES] entries, newest first).
 * Otherwise, or when the link query fails — any link error falls back deliberately, including
 * `permission_missing` because the phone app may not be allowed to read its call log
 * (Section 4.7.1) — the PBAP fallback reads the incoming, outgoing and missed call listings
 * within the PBAP budgets and reports the time they were read.
 *
 * Switching calls off (D-1, SET-03) gates every source, link and PBAP alike: [query] answers
 * [CallHistoryQueryResult.Unavailable] without reading the phone's call log when the driver does
 * not allow calls, so no name or number reaches the model while calls are off.
 *
 * Consecutive calls from the same caller with the same entry type are grouped (`count`); a missed
 * call is never merged with an outgoing call to the same person (plan CLL-15). Every caller is
 * registered in the turn's [EntityStore] as an `Entity.Contact` at [EntityLevel.DETAIL] under a
 * deterministic lookup key, so `call{ref}` resolves it like any contact ref: the stored number is
 * kept only when [dialString] accepts it, so an entry without a number (a hidden caller, LP.9
 * omits `number`) yields a ref whose `call{ref}` fails with `no_number`. Entity names are
 * sanitized ([ContextSanitizer.name]); a caller without a contact name is shown as
 * `number ending <last4>` or `unknown caller`, so no raw number reaches the model view.
 *
 * [monotonicMs] measures the time a failed link attempt consumed, so the PBAP fallback runs only
 * with the budget that is left (plan CLL-17).
 */
class CallHistoryService(
    private val settings: AssistantSettings,
    private val capabilities: () -> LinkCapabilities,
    private val link: LinkCallLogGateway,
    private val pbap: PbapCallHistorySource,
    private val monotonicMs: () -> Long = SystemClock::elapsedRealtime,
    /**
     * Off-switch policy (D-1, SET-03): when calls are off no call-history source is queried.
     * Null treats calls as allowed for direct test calls; Hilt injects the singleton.
     */
    private val phoneContent: PhoneContentAccess? = null,
) : CallHistoryPort {

    /**
     * Reads up to [limit] grouped entries newest first and registers each caller in [entities]
     * for [turnId]. [budgetMs] bounds the PBAP fallback only.
     *
     * Returns [CallHistoryQueryResult.Unavailable] without querying the link or PBAP while calls
     * are switched off (D-1, SET-03).
     */
    override suspend fun query(
        filter: CallHistoryFilter,
        limit: Int,
        entities: EntityStore,
        turnId: Long,
        budgetMs: Long,
    ): CallHistoryQueryResult {
        if (!allowsCalls()) return CallHistoryQueryResult.Unavailable
        val boundedLimit = limit.coerceIn(1, MAX_LIMIT)
        val types = filter.callTypes()
        val startedAtMs = monotonicMs()
        if (usesLink()) {
            val result = link.query(PhoneCallLogQuery(types = types, limit = MAX_SOURCE_ENTRIES))
            if (result is LinkResult.Ok) {
                val records = result.value.filter { it.type in types }.map(::toRecord)
                return CallHistoryQueryResult.Loaded(buildEntries(records, BACKEND_LINK, entities, turnId, boundedLimit))
            }
        }
        val remainingMs = budgetMs - (monotonicMs() - startedAtMs)
        if (remainingMs <= 0L) return CallHistoryQueryResult.Unavailable
        val read = pbap.read(types, remainingMs)
        return when (read) {
            is PbapCallHistoryRead.Loaded -> CallHistoryQueryResult.Loaded(
                buildEntries(read.records.filter { it.type in types }, BACKEND_PBAP, entities, turnId, boundedLimit),
                asOfMs = read.asOfMs,
                partial = read.partial,
            )
            PbapCallHistoryRead.Unavailable -> CallHistoryQueryResult.Unavailable
        }
    }

    /** True while the driver allows phone calls (D-1); direct test calls fall back to the stored switch. */
    private fun allowsCalls(): Boolean = phoneContent?.allows(PhoneContentKind.CALLS) ?: settings.linkUseCalls()

    private fun usesLink(): Boolean =
        settings.linkUseCalls() && capabilities().isReady(LinkCallsSource.CAPABILITY)

    private fun buildEntries(
        records: List<CallHistoryRecord>,
        backend: String,
        entities: EntityStore,
        turnId: Long,
        limit: Int,
    ): List<CallHistoryEntry> {
        val groups = ArrayList<CallGroup>()
        for (record in records.sortedByDescending { it.tsMs }) {
            val key = callerLookupKey(record)
            val type = entryType(record.type)
            val last = groups.lastOrNull()
            if (last != null && continuesGroup(last, key, type)) {
                last.count++
            } else {
                groups += CallGroup(record, key, 1)
            }
        }
        return groups.take(limit).map { group -> toEntry(group, backend, entities, turnId) }
    }

    private fun continuesGroup(group: CallGroup, key: String?, type: String): Boolean =
        key != null && group.lookupKey == key && entryType(group.first.type) == type

    private fun callerLookupKey(record: CallHistoryRecord): String? =
        callContactLookupKey(record.contactId, rawNumber(record), record.name)

    private fun toEntry(
        group: CallGroup,
        backend: String,
        entities: EntityStore,
        turnId: Long,
    ): CallHistoryEntry {
        val record = group.first
        val lookupKey = group.lookupKey ?: callHiddenLookupKey(record.tsMs)
        val number = rawNumber(record)
        val numbers = number?.takeIf { dialString(it) != null }
            ?.let { listOf(Entity.ContactNumber(label = null, number = it)) }
            .orEmpty()
        val name = displayName(record, number)
        val existing = entities.contactByLookupKey(lookupKey)
        val entity = existing?.let { mergeCallerContact(it, name, numbers, entities, record.tsMs) }
            ?: registerCaller(
                entities = entities,
                backend = backend,
                turnId = turnId,
                lookupKey = lookupKey,
                name = name,
                numbers = numbers,
            ).also { stampCallerNumbers(entities, lookupKey, record.tsMs) }
        return CallHistoryEntry(
            ref = entity.ref,
            name = entity.name,
            type = entryType(record.type),
            atMs = record.tsMs,
            count = group.count,
        )
    }

    @Suppress("LongParameterList") // store, backend and the caller fields being registered
    private fun registerCaller(
        entities: EntityStore,
        backend: String,
        turnId: Long,
        lookupKey: String,
        name: String,
        numbers: List<Entity.ContactNumber>,
    ): Entity.Contact {
        val contact = Entity.Contact(
            ref = entities.allocate(EntityKind.CONTACT),
            level = EntityLevel.DETAIL,
            provenance = Provenance(TOOL_NAME, backend, turnId),
            name = name,
            lookupKey = lookupKey,
            numbers = numbers,
        )
        entities.put(contact)
        return contact
    }

    private class CallGroup(val first: CallHistoryRecord, val lookupKey: String?, var count: Int)

    companion object {
        /** Entries requested from a source before grouping; the link protocol carries at most 50. */
        const val MAX_SOURCE_ENTRIES = 50

        private const val TOOL_NAME = "call_history"
        private const val BACKEND_LINK = "link"
        private const val BACKEND_PBAP = "pbap"
    }
}

/**
 * Deterministic contact lookup key of a caller, shared by `call_history` and the missed-call
 * strip so both reuse one `c<n>` entity per caller: the link contact id, else the dialable
 * stored number, else the caller name (lowercased). Null when the caller is fully hidden.
 */
internal fun callContactLookupKey(contactId: String?, rawNumber: String?, name: String?): String? {
    contactId?.trim()?.takeIf { it.isNotEmpty() }?.let { return "call:link:$it" }
    rawNumber?.let { number -> dialString(number)?.let { return "call:num:$it" } }
    name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { return "call:name:$it" }
    return null
}

/** Lookup key of a hidden caller (no id, number or name); unique per call. */
internal fun callHiddenLookupKey(tsMs: Long): String = "call:hidden:$tsMs"

/** Per store, the time of the call each caller's stored numbers come from, by lookup key. */
private val callerNumberTimes = WeakHashMap<EntityStore, HashMap<String, Long>>()

/** Records that the numbers of the caller [lookupKey] in [entities] come from the call at [atMs]. */
internal fun stampCallerNumbers(entities: EntityStore, lookupKey: String, atMs: Long) {
    synchronized(callerNumberTimes) {
        val times = callerNumberTimes.getOrPut(entities) { HashMap() }
        times[lookupKey] = maxOf(atMs, times[lookupKey] ?: atMs)
    }
}

/** True when a call at [atMs] is older than the one the stored numbers of [lookupKey] come from. */
private fun hasNewerNumbers(entities: EntityStore, lookupKey: String, atMs: Long): Boolean =
    synchronized(callerNumberTimes) {
        (callerNumberTimes[entities]?.get(lookupKey) ?: Long.MIN_VALUE) > atMs
    }

/**
 * Fills a placeholder name on a caller ref reused from an earlier call in the conversation
 * (a `call_history` entry or a missed-call strip), so a caller first seen as `number ending 1234`
 * or `unknown caller` is upgraded once the name is known. The dialable [numbers] of the call at
 * [atMs] replace the stored ones unless those come from a later call, so calling back uses the
 * number that called last (plan CLL-11).
 * Returns the existing entity unchanged when nothing new is known.
 */
internal fun mergeCallerContact(
    existing: Entity.Contact,
    name: String,
    numbers: List<Entity.ContactNumber>,
    entities: EntityStore,
    atMs: Long,
): Entity.Contact {
    val mergedName = if (isPlaceholderName(existing.name) && !isPlaceholderName(name)) name else existing.name
    val lookupKey = existing.lookupKey.orEmpty()
    val isNewer = numbers.isNotEmpty() && !hasNewerNumbers(entities, lookupKey, atMs)
    if (isNewer) stampCallerNumbers(entities, lookupKey, atMs)
    val mergedNumbers = if (isNewer || existing.numbers.isEmpty()) numbers else existing.numbers
    if (mergedName == existing.name && mergedNumbers == existing.numbers) return existing
    val updated = existing.copy(name = mergedName, numbers = mergedNumbers)
    entities.put(updated)
    return updated
}

/**
 * PBAP call-history fallback on the head unit (Section 4.7.1).
 *
 * Mirrors `PbapContactsSource`: bonded device candidates tried in order over
 * [PbapObexClient.SERVICE_UUIDS], each connect bracketed by the [BtChannelArbiter] PBAP permit
 * and the same budgets (8 s per socket attempt, [PbapContactsSource.TOTAL_TIMEOUT_MS] in total),
 * with the blocking OBEX exchange bounded by [withTimeoutOrNull] and the socket closed on
 * timeout. Listings are fetched through [PbapObexClient.fetchPhonebook] with the call-history
 * path (`telecom/ich.vcf`, `och.vcf`, `mch.vcf`) and parsed with
 * [PbapVCardParser.parseCallHistoryBytes], which keeps the first card (call listings have no
 * owner card). Only the path and entry count are logged; numbers and names stay in memory only.
 * Device candidates order connected addresses first (like `PbapContactsSource.candidateDevices`)
 * so a non-connected bonded device does not spend the PBAP budget before the phone. A pull where
 * some listings answered and others failed or ran out of budget is reported
 * [PbapCallHistoryRead.Loaded.partial] (plan CLL-16).
 */
class AndroidPbapCallHistorySource(
    @Named("io") private val io: CoroutineDispatcher,
    private val channelArbiter: BtChannelArbiter,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = SystemClock::elapsedRealtime,
    /** Connected Bluetooth addresses (uppercase), supplied by `PbapContactsSource` in production. */
    private val connectedAddresses: () -> Set<String> = { emptySet() },
) : PbapCallHistorySource {

    internal var adapterProvider: () -> BluetoothAdapter? = { BluetoothAdapter.getDefaultAdapter() }
    internal var socketFactory: (BluetoothDevice, UUID) -> BluetoothSocket = ::defaultSocketFactory
    internal var obexClientFactory: () -> PbapObexClient = { PbapObexClient() }
    internal var fetchTimeoutMs: Long = CALL_FETCH_TIMEOUT_MS
    internal var totalTimeoutMs: Long = PbapContactsSource.TOTAL_TIMEOUT_MS

    override suspend fun read(types: List<PhoneCallType>, budgetMs: Long): PbapCallHistoryRead {
        val paths = callPaths(types)
        if (paths.isEmpty()) return PbapCallHistoryRead.Loaded(emptyList(), wallClock())
        val adapter = adapterProvider() ?: return PbapCallHistoryRead.Unavailable
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return PbapCallHistoryRead.Unavailable
        val devices = bondedDevices(adapter, connectedSnapshot())
        if (devices.isEmpty()) return PbapCallHistoryRead.Unavailable
        val totalBudget = minOf(budgetMs.coerceAtLeast(1L), totalTimeoutMs.coerceAtLeast(1L))
        val deadline = monotonicMs() + totalBudget
        val records = ArrayList<CallHistoryRecord>()
        var succeeded = false
        var failedPaths = 0
        for ((path, fallbackType) in paths) {
            val remaining = deadline - monotonicMs()
            if (remaining <= 0L) {
                failedPaths++
                continue
            }
            val entries = fetchPath(adapter, devices, path, remaining)
            if (entries != null) {
                succeeded = true
                for (entry in entries) records += toRecord(entry, fallbackType)
            } else {
                failedPaths++
            }
        }
        return if (succeeded) {
            PbapCallHistoryRead.Loaded(records, wallClock(), partial = failedPaths > 0)
        } else {
            PbapCallHistoryRead.Unavailable
        }
    }

    /** Listings to read for [types]; rejected calls have no listing and come from the missed one. */
    private fun callPaths(types: List<PhoneCallType>): List<Pair<String, PhoneCallType>> = buildList {
        if (PhoneCallType.INCOMING in types) add(PbapObexClient.PBAP_CALL_INCOMING_PATH to PhoneCallType.INCOMING)
        if (PhoneCallType.OUTGOING in types) add(PbapObexClient.PBAP_CALL_OUTGOING_PATH to PhoneCallType.OUTGOING)
        if (PhoneCallType.MISSED in types || PhoneCallType.REJECTED in types) {
            add(PbapObexClient.PBAP_CALL_MISSED_PATH to PhoneCallType.MISSED)
        }
    }

    @SuppressLint("MissingPermission")
    private fun bondedDevices(adapter: BluetoothAdapter, connected: Set<String>): List<BluetoothDevice> {
        val bonded = runCatching { adapter.bondedDevices.toList() }.getOrDefault(emptyList())
        return bonded.sortedWith(
            compareByDescending<BluetoothDevice> { addressOf(it)?.uppercase(Locale.ROOT) in connected }
                .thenBy { addressOf(it).orEmpty() },
        ).take(MAX_DEVICE_ATTEMPTS)
    }

    private fun connectedSnapshot(): Set<String> =
        runCatching { connectedAddresses() }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap connected lookup failed: ${error.javaClass.simpleName}")
            emptySet()
        }.mapTo(HashSet()) { it.trim().uppercase(Locale.ROOT) }

    private fun addressOf(device: BluetoothDevice): String? =
        runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    @SuppressLint("MissingPermission") // targetSdk 29 legacy BLUETOOTH covers RFCOMM; fetchFromDevice catches SecurityException
    private fun defaultSocketFactory(device: BluetoothDevice, uuid: UUID): BluetoothSocket =
        device.createRfcommSocketToServiceRecord(uuid)

    private suspend fun fetchPath(
        adapter: BluetoothAdapter,
        devices: List<BluetoothDevice>,
        path: String,
        budgetMs: Long,
    ): List<PbapCallEntry>? {
        val deadline = monotonicMs() + budgetMs
        for (device in devices) {
            for (uuid in PbapObexClient.SERVICE_UUIDS) {
                val remaining = deadline - monotonicMs()
                if (remaining <= 0L) return null
                val timeout = minOf(fetchTimeoutMs, remaining)
                val entries = fetchFromDevice(adapter, device, uuid, path, timeout)
                if (entries != null) return entries
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchFromDevice(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        uuid: UUID,
        path: String,
        timeoutMs: Long,
    ): List<PbapCallEntry>? {
        runCatching { adapter.cancelDiscovery() }
        val socket = runCatching { socketFactory(device, uuid) }.getOrNull() ?: return null
        return try {
            val entries = withTimeoutOrNull(timeoutMs) {
                val exchange = async(io) { blockingFetch(socket, path) }
                try {
                    exchange.await()
                } catch (cancel: CancellationException) {
                    runCatching { socket.close() }
                    throw cancel
                }
            }
            if (entries == null) runCatching { socket.close() }
            entries
        } catch (error: CancellationException) {
            runCatching { socket.close() }
            throw error
        } catch (error: IOException) {
            Log.w(TAG, "pbap call history failed: ${error.javaClass.simpleName}")
            null
        } catch (error: SecurityException) {
            Log.w(TAG, "pbap call history permission denied: ${error.javaClass.simpleName}")
            null
        } finally {
            runCatching { socket.close() }
        }
    }

    @SuppressLint("MissingPermission") // targetSdk 29 legacy BLUETOOTH covers socket.connect; fetchFromDevice catches SecurityException
    private fun blockingFetch(socket: BluetoothSocket, path: String): List<PbapCallEntry>? {
        channelArbiter.acquirePbapSetup().use { socket.connect() }
        val bytes = obexClientFactory().fetchPhonebook(socket.inputStream, socket.outputStream, path) ?: return null
        val entries = PbapVCardParser.parseCallHistoryBytes(bytes)
        Log.d(TAG, "pbap call history path=$path entries=${entries.size}")
        return entries
    }

    private fun toRecord(entry: PbapCallEntry, fallbackType: PhoneCallType): CallHistoryRecord =
        CallHistoryRecord(
            type = when (entry.type) {
                PbapCallType.MISSED -> PhoneCallType.MISSED
                PbapCallType.INCOMING -> PhoneCallType.INCOMING
                PbapCallType.OUTGOING -> PhoneCallType.OUTGOING
                PbapCallType.REJECTED -> PhoneCallType.REJECTED
                PbapCallType.UNKNOWN -> fallbackType
            },
            tsMs = entry.calledAtMs,
            number = entry.number,
            name = entry.name,
        )

    companion object {
        private const val TAG = "PbapCallHistory"

        /** Per-attempt socket/OBEX timeout; matches `PbapContactsSource.FETCH_TIMEOUT_MS`. */
        private const val CALL_FETCH_TIMEOUT_MS = 8_000L
        private const val MAX_DEVICE_ATTEMPTS = 3
    }
}

private fun toRecord(entry: PhoneCallLogEntry): CallHistoryRecord = CallHistoryRecord(
    type = entry.type,
    tsMs = entry.tsMs,
    number = entry.number,
    e164 = entry.e164,
    name = entry.name,
    contactId = entry.contactId,
)

/** The stored number string, preferring the phone's display form; null when the caller is hidden. */
private fun rawNumber(record: CallHistoryRecord): String? =
    record.number?.trim()?.takeIf { it.isNotEmpty() } ?: record.e164?.trim()?.takeIf { it.isNotEmpty() }

private const val CALL_UNKNOWN_CALLER = "unknown caller"
private const val CALL_NUMBER_ENDING_PREFIX = "number ending "

/** Sanitized contact name, else `number ending <last4>` or `unknown caller` (ADR-018 masking). */
private fun displayName(record: CallHistoryRecord, number: String?): String {
    record.name?.let { ContextSanitizer.name(it) }?.takeIf { it.isNotEmpty() }?.let { return it }
    val last4 = number?.let { ModelViews.last4(it) }?.takeIf { it.isNotEmpty() }
    return if (last4 != null) "$CALL_NUMBER_ENDING_PREFIX$last4" else CALL_UNKNOWN_CALLER
}

private fun isPlaceholderName(name: String): Boolean =
    name == CALL_UNKNOWN_CALLER || name.startsWith(CALL_NUMBER_ENDING_PREFIX)

/**
 * Wire `type` of entry (Appendix A shows missed/incoming/outgoing). `OTHER` stays `other`: the
 * schema's `type` is a plain string, and dropping or relabelling a call would misreport it.
 */
private fun entryType(type: PhoneCallType): String = when (type) {
    PhoneCallType.MISSED, PhoneCallType.REJECTED -> "missed"
    PhoneCallType.INCOMING -> "incoming"
    PhoneCallType.OUTGOING -> "outgoing"
    PhoneCallType.OTHER -> "other"
}
