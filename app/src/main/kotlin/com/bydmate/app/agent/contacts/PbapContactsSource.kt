package com.bydmate.app.agent.contacts

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 */
@SuppressLint("MissingPermission") // targetSdk 29: legacy BLUETOOTH permission covers these public APIs; SecurityException is contained
@Singleton
@Suppress("TooManyFunctions") // lifecycle, probe and cache helpers stay with the singleton source
class PbapContactsSource @Inject constructor(
    @ApplicationContext context: Context,
    @Named("io") io: CoroutineDispatcher,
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
    internal var fetchTimeoutMs: Long = FETCH_TIMEOUT_MS
    internal var totalTimeoutMs: Long = TOTAL_TIMEOUT_MS
    internal var ioDispatcher: CoroutineDispatcher = io

    private val connected: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val mutex = Mutex()
    @Volatile
    private var cache: CacheEntry? = null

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
                BluetoothDevice.ACTION_ACL_CONNECTED -> connected += normalized
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> connected.removeIf { it.equals(normalized, true) }
                else -> return
            }
            clearCache()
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
     * Returns cached PBAP contacts, refreshing per-device on TTL or Bluetooth connection change.
     *
     * A non-empty phonebook is cached for [CACHE_TTL_MS]; an empty parse or failed fetch is treated
     * as a failure and cached only for [FAILURE_RETRY_MS], so a transient empty reply does not
     * suppress retries for five minutes. Fetches share a [totalTimeoutMs] budget across the
     * per-UUID attempts, each itself bounded by [fetchTimeoutMs].
     */
    suspend fun contacts(): List<Contact> = withContext(ioDispatcher) {
        mutex.withLock {
            val adapter = adapterOrNull() ?: return@withLock emptyList()
            if (!isAdapterEnabled(adapter)) return@withLock emptyList()
            val connectedAddresses = readConnectedAddresses()
            val devices = candidateDevices(adapter, connectedAddresses)
            if (devices.isEmpty()) return@withLock emptyList()
            val now = nowMs()
            val existing = cache
            if (existing != null && isCacheUsable(existing, connectedAddresses, devices, now)) {
                return@withLock existing.contacts
            }
            val fetched = fetchDevices(adapter, devices)
            cache = if (fetched != null) {
                CacheEntry(fetched.first, fetched.second, nowMs(), success = true)
            } else {
                CacheEntry(null, emptyList(), nowMs(), success = false)
            }
            fetched?.second ?: emptyList()
        }
    }

    /** Drops the in-memory PBAP cache (used on Bluetooth ACL changes and by tests). */
    fun clearCache() {
        cache = null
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
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrElse { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "pbap bonded lookup failed: ${error.javaClass.simpleName}")
            emptySet()
        }
        for (device in bonded) {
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
        var socket: BluetoothSocket? = null
        return try {
            val active = socketFactory(device, uuid)
            socket = active
            val result = withTimeoutOrNull(timeoutMs) {
                val exchange = async { blockingFetch(active) }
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
            runCatching { socket?.close() }
        }
    }

    private fun blockingFetch(socket: BluetoothSocket): List<Contact>? {
        socket.connect()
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

        /** Total PBAP budget shared across UUID/device attempts; the composite layer outlives it. */
        internal const val TOTAL_TIMEOUT_MS = 10_000L
        private const val MAX_DEVICE_ATTEMPTS = 3
    }
}
