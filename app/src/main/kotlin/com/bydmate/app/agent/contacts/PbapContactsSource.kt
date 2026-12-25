package com.bydmate.app.agent.contacts

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.phonelink.BtChannelArbiter
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Containment fallback for phone books reachable only through the Bluetooth-connected phone's
 * PBAP server.
 *
 * Tries bonded devices (those seen by the ACL broadcast receiver first) over public RFCOMM
 * sockets using the PBAP PSE service UUID and the fallback PBAP profile UUID, pulls
 * `telecom/pb.vcf` with [PbapObexClient], parses it with [PbapVCardParser] (skipping the owner
 * card) and caches the result in memory. The source is only consulted by [CompositeContactsProvider]
 * after the standard and vendor providers yielded nothing; failures, disabled Bluetooth and
 * timeouts simply produce an empty list. Logs carry counts/exception class names only — never
 * device addresses, names or contact data.
 *
 * The fetch is one app-scoped single-flight job (D1.3): callers share it and stop waiting at
 * their own deadline without cancelling it, so a cold phonebook keeps loading after a lookup
 * gave up and the next lookup hits the cache. Only [clearCache] — called on a Bluetooth ACL
 * change — cancels it. The ACL receiver is registered when the source is constructed, so the
 * singleton must be created at app start for the prewarm triggers to fire (D1.5).
 */
@SuppressLint("MissingPermission") // targetSdk 29: legacy BLUETOOTH permission covers these public APIs; SecurityException is contained
@Singleton
@Suppress("TooManyFunctions") // lifecycle, probe and cache helpers stay with the singleton source
class PbapContactsSource @Inject constructor(
    @ApplicationContext context: Context,
    @Named("io") io: CoroutineDispatcher,
    @Named("contacts") private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + io),
    private val channelArbiter: BtChannelArbiter = BtChannelArbiter(),
) {

    internal var adapterProvider: () -> BluetoothAdapter? = { BluetoothAdapter.getDefaultAdapter() }
    internal var connectedAddresses: () -> Set<String> = { connected.toSet() }
    internal var socketFactory: (BluetoothDevice, UUID) -> BluetoothSocket = { device, uuid ->
        device.createRfcommSocketToServiceRecord(uuid)
    }
    internal var obexClientFactory: () -> PbapObexClient = { PbapObexClient() }
    internal var vCardParser: (ByteArray) -> List<Contact> = { bytes ->
        PbapVCardParser.parseBytes(bytes, skipFirstOwner = true)
    }
    internal var nowMs: () -> Long = { SystemClock.elapsedRealtime() }
    internal var wallClockMs: () -> Long = { System.currentTimeMillis() }
    internal var fetchTimeoutMs: Long = FETCH_TIMEOUT_MS
    internal var totalTimeoutMs: Long = TOTAL_TIMEOUT_MS
    internal var ioDispatcher: CoroutineDispatcher = io

    /** Invoked on the main thread after an ACL connect was recorded and the cache dropped. */
    internal var onAclConnected: (() -> Unit)? = null

    /** Invoked on the main thread after an ACL disconnect was recorded and the cache dropped. */
    internal var onAclDisconnected: (() -> Unit)? = null

    private val connected: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val cacheLock = Any()
    private val cacheGeneration = AtomicLong(0L)
    @Volatile
    private var cache: CacheEntry? = null
    private val flight = ContactsSingleFlight<ContactsLayerOutcome>(appScope) { fetchPhonebook() }

    private val aclReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val address = runCatching { device.address }.getOrNull()?.trim().orEmpty()
            if (address.isEmpty()) return
            val normalized = address.uppercase(Locale.ROOT)
            when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    connected += normalized
                    clearCache()
                    notifyAcl(onAclConnected)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    connected.removeIf { it.equals(normalized, true) }
                    clearCache()
                    notifyAcl(onAclDisconnected)
                }
                else -> return
            }
        }
    }

    init {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            context.registerReceiver(aclReceiver, filter)
        }.onFailure { error ->
            Log.w(TAG, "pbap acl receiver register failed: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Returns the PBAP phonebook, awaiting the app-scoped single-flight fetch until [deadlineMs].
     *
     * [deadlineMs] is an absolute epoch-millisecond instant; [Long.MAX_VALUE] waits for the fetch
     * to finish. A usable cache answers at once without starting a fetch (the fetch's own
     * [totalTimeoutMs] budget is unrelated to the caller's deadline). When the deadline passes
     * while the fetch is still running, the result is [ContactsLayerOutcome.Loading] and the
     * fetch keeps loading in the background; a disabled adapter or no bonded/connected device is
     * an empty [ContactsLayerOutcome.Loaded].
     */
    suspend fun load(deadlineMs: Long = Long.MAX_VALUE): ContactsLayerOutcome = withContext(ioDispatcher) {
        when (val access = resolveAccess()) {
            is Access.Ready -> ContactsLayerOutcome.Loaded(access.contacts)
            Access.Unavailable -> ContactsLayerOutcome.Loaded(emptyList())
            is Access.Fetch -> awaitLayerOutcome(flight.current(), deadlineMs, wallClockMs)
        }
    }

    /**
     * Returns cached PBAP contacts, refreshing per-device on TTL or Bluetooth connection change.
     *
     * A non-empty phonebook is cached for [CACHE_TTL_MS]; an empty parse or failed fetch is treated
     * as a failure and cached only for [FAILURE_RETRY_MS], so a transient empty reply does not
     * suppress retries for five minutes. Fetches share a [totalTimeoutMs] budget across the
     * per-UUID attempts, each itself bounded by [fetchTimeoutMs].
     */
    suspend fun contacts(): List<Contact> = when (val outcome = load()) {
        is ContactsLayerOutcome.Loaded -> outcome.contacts
        ContactsLayerOutcome.Loading -> emptyList()
        is ContactsLayerOutcome.Failed -> throw outcome.error
    }

    /** True while the cached phonebook (success or brief failure entry) is still within its TTL. */
    fun hasFreshCache(): Boolean {
        val entry = cache ?: return false
        val age = nowMs() - entry.fetchedAtMs
        if (age < 0) return false
        return age <= if (entry.success) CACHE_TTL_MS else FAILURE_RETRY_MS
    }

    /**
     * True when Bluetooth is enabled and a phone is connected: an ACL connect this receiver saw
     * (or an address the [connectedAddresses] seam reports), or a headset/A2DP profile that
     * [BluetoothAdapter.getProfileConnectionState] reports as `BluetoothAdapter.STATE_CONNECTED`
     * (the hidden `BluetoothDevice.isConnected` member is not available to this build).
     */
    fun isPhoneConnected(): Boolean {
        val adapter = adapterOrNull() ?: return false
        if (!isAdapterEnabled(adapter)) return false
        if (readConnectedAddresses().isNotEmpty()) return true
        val headset = runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED
        }.getOrDefault(false)
        if (headset) return true
        return runCatching {
            adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED
        }.getOrDefault(false)
    }

    /**
     * Drops the in-memory PBAP cache and cancels an in-flight fetch (used on Bluetooth ACL
     * changes and by tests); the next lookup starts a fresh fetch, and a fetch that was already
     * running discards its result instead of writing it back.
     */
    fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration.incrementAndGet()
            cache = null
        }
        flight.cancel()
    }

    private sealed interface Access {
        data class Ready(val contacts: List<Contact>) : Access
        data object Unavailable : Access
        data class Fetch(val adapter: BluetoothAdapter, val devices: List<BluetoothDevice>) : Access
    }

    private fun resolveAccess(): Access {
        val adapter = adapterOrNull() ?: return Access.Unavailable
        if (!isAdapterEnabled(adapter)) return Access.Unavailable
        val addresses = readConnectedAddresses()
        val devices = candidateDevices(adapter, addresses)
        if (devices.isEmpty()) return Access.Unavailable
        val existing = cache
        if (existing != null && isCacheUsable(existing, addresses, devices, nowMs())) {
            return Access.Ready(existing.contacts)
        }
        return Access.Fetch(adapter, devices)
    }

    private suspend fun fetchPhonebook(): ContactsLayerOutcome {
        // Snapshot before access resolution: a clear during either step makes the commit stale.
        val startedGeneration = cacheGeneration.get()
        return when (val access = resolveAccess()) {
            is Access.Ready -> ContactsLayerOutcome.Loaded(access.contacts)
            Access.Unavailable -> ContactsLayerOutcome.Loaded(emptyList())
            is Access.Fetch -> fetchAndCache(access.adapter, access.devices, startedGeneration)
        }
    }

    private suspend fun fetchAndCache(
        adapter: BluetoothAdapter,
        devices: List<BluetoothDevice>,
        startedGeneration: Long,
    ): ContactsLayerOutcome = try {
        val fetched = fetchDevices(adapter, devices)
        currentCoroutineContext().ensureActive()
        val entry = if (fetched != null) {
            CacheEntry(fetched.first, fetched.second, nowMs(), success = true)
        } else {
            CacheEntry(null, emptyList(), nowMs(), success = false)
        }
        synchronized(cacheLock) {
            if (cacheGeneration.get() == startedGeneration) cache = entry
        }
        ContactsLayerOutcome.Loaded(fetched?.second ?: emptyList())
    } catch (cancelled: CancellationException) {
        // A CancellationException raised by the fetch itself becomes a typed failure; cancelling
        // this job (cache clear or ACL change) rethrows through ensureActive().
        currentCoroutineContext().ensureActive()
        ContactsLayerOutcome.Failed(cancelled)
    }

    private fun notifyAcl(listener: (() -> Unit)?) {
        runCatching { listener?.invoke() }.onFailure { error ->
            Log.w(TAG, "pbap acl listener failed: ${error.javaClass.simpleName}")
        }
    }

    private fun bondedDevices(adapter: BluetoothAdapter): Set<BluetoothDevice> =
        runCatching { adapter.bondedDevices.orEmpty() }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap bonded lookup failed: ${error.javaClass.simpleName}")
            emptySet()
        }

    private fun adapterOrNull(): BluetoothAdapter? =
        runCatching { adapterProvider() }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap adapter unavailable: ${error.javaClass.simpleName}")
            null
        }

    private fun isAdapterEnabled(adapter: BluetoothAdapter): Boolean =
        runCatching { adapter.isEnabled }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap adapter state failed: ${error.javaClass.simpleName}")
            false
        }

    private fun readConnectedAddresses(): Set<String> =
        runCatching { connectedAddresses() }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap connected lookup failed: ${error.javaClass.simpleName}")
            emptySet()
        }.mapTo(HashSet()) { it.trim().uppercase(Locale.ROOT) }

    private fun candidateDevices(adapter: BluetoothAdapter, connected: Set<String>): List<BluetoothDevice> {
        val found = LinkedHashMap<String, BluetoothDevice>()
        for (device in bondedDevices(adapter)) {
            val address = addressOf(device) ?: continue
            found[address] = device
        }
        for (address in connected) {
            if (found.keys.none { it.equals(address, ignoreCase = true) }) {
                runCatching { adapter.getRemoteDevice(address) }.getOrNull()?.let { found[address] = it }
            }
        }
        val sortedAddresses = found.keys.sortedWith(
            compareByDescending<String> { it.uppercase(Locale.ROOT) in connected }.thenBy { it },
        )
        return sortedAddresses.mapNotNull { found[it] }
    }

    private fun addressOf(device: BluetoothDevice): String? =
        runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun isCacheUsable(
        entry: CacheEntry,
        connected: Set<String>,
        devices: List<BluetoothDevice>,
        now: Long,
    ): Boolean {
        val age = now - entry.fetchedAtMs
        if (age < 0) return false
        val ttl = if (entry.success) CACHE_TTL_MS else FAILURE_RETRY_MS
        if (age > ttl) return false
        val knownAddresses = devices.mapNotNull { addressOf(it) }
            .mapTo(HashSet()) { it.uppercase(Locale.ROOT) }
        if (entry.deviceAddress != null) {
            val cachedAddress = entry.deviceAddress.uppercase(Locale.ROOT)
            if (cachedAddress !in knownAddresses) return false
            if (connected.isNotEmpty() && cachedAddress !in connected) return false
        }
        return true
    }

    private suspend fun fetchDevices(
        adapter: BluetoothAdapter,
        devices: List<BluetoothDevice>,
    ): Pair<String, List<Contact>>? {
        val deadline = nowMs() + totalTimeoutMs.coerceAtLeast(1L)
        for (device in devices.take(MAX_DEVICE_ATTEMPTS)) {
            currentCoroutineContext().ensureActive()
            val address = addressOf(device)
            for (uuid in PbapObexClient.SERVICE_UUIDS) {
                currentCoroutineContext().ensureActive()
                val remaining = deadline - nowMs()
                if (remaining <= 0L) {
                    Log.w(TAG, "pbap fetch budget exhausted")
                    return null
                }
                val attemptTimeout = minOf(fetchTimeoutMs.coerceAtLeast(1L), remaining)
                val fetched = runCatching { fetchFromDevice(adapter, device, uuid, attemptTimeout) }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "pbap device fetch failed: ${error.javaClass.simpleName}")
                    null
                }
                if (fetched != null && fetched.isNotEmpty()) return (address ?: "") to fetched
                if (fetched != null) Log.d(TAG, "pbap attempt returned an empty phonebook")
            }
        }
        return null
    }

    private suspend fun fetchFromDevice(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        uuid: UUID,
        timeoutMs: Long,
    ): List<Contact>? {
        runCatching { adapter.cancelDiscovery() }.onFailure { error ->
            Log.w(TAG, "pbap cancelDiscovery failed: ${error.javaClass.simpleName}")
        }
        // Take the RFCOMM setup permit before the attempt timer starts (LNK-11): waiting for a
        // concurrently connecting link must not count against the phonebook's own budget.
        val setupPermit = channelArbiter.acquirePbapSetup()
        var socket: BluetoothSocket? = null
        return try {
            val active = socketFactory(device, uuid)
            socket = active
            val result = withTimeoutOrNull(timeoutMs) {
                val exchange = async { blockingFetch(active, setupPermit) }
                try {
                    FetchResult(exchange.await())
                } catch (error: CancellationException) {
                    runCatching { active.close() }
                    throw error
                }
            }
            if (result == null) {
                runCatching { active.close() }
                Log.w(TAG, "pbap fetch timed out")
            } else if (result.contacts == null) {
                Log.d(TAG, "pbap exchange returned no data")
            }
            result?.contacts
        } catch (error: CancellationException) {
            runCatching { socket?.close() }
            throw error
        } catch (error: IOException) {
            Log.w(TAG, "pbap device fetch failed: ${error.javaClass.simpleName}")
            null
        } catch (error: SecurityException) {
            Log.w(TAG, "pbap device fetch denied: ${error.javaClass.simpleName}")
            null
        } finally {
            runCatching { setupPermit.close() }
            runCatching { socket?.close() }
        }
    }

    private fun blockingFetch(socket: BluetoothSocket, setupPermit: AutoCloseable): List<Contact>? {
        // Channel setup is serialized with the phone link's RFCOMM setup (plan section 4.3.2);
        // once connected, the PBAP channel and the link channel may coexist. The permit was
        // taken before the attempt timer started (LNK-11) and is released right after connect.
        setupPermit.use { socket.connect() }
        val client = obexClientFactory()
        val bytes = client.fetchPhonebook(socket.inputStream, socket.outputStream) ?: return null
        val contacts = vCardParser(bytes)
        Log.d(TAG, "pbap contacts count=${contacts.size}")
        return contacts
    }

    private data class FetchResult(val contacts: List<Contact>?)

    private data class CacheEntry(
        val deviceAddress: String?,
        val contacts: List<Contact>,
        val fetchedAtMs: Long,
        val success: Boolean,
    )

    companion object {
        private const val TAG = "PbapContacts"
        const val CACHE_TTL_MS = 5 * 60_000L
        const val FAILURE_RETRY_MS = 30_000L
        // Per-attempt cap keeps the 8 s tolerance for slow RFCOMM phonebooks; the 10 s total
        // budget below bounds multi-device/UUID retries and lets PBAP close its own socket.
        private const val FETCH_TIMEOUT_MS = 8_000L

        /** Total PBAP budget shared across UUID/device attempts of one fetch. */
        internal const val TOTAL_TIMEOUT_MS = 10_000L
        private const val MAX_DEVICE_ATTEMPTS = 3
    }
}
