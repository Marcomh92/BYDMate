package com.bydmate.app.agent.contacts

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.phonelink.BtChannelArbiter
import com.bydmate.app.phonelink.LinkClient
import com.bydmate.app.phonelink.LinkPairingStore
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.isCarAudioProfileConnected
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
 * Asks at most one phone, see [phonesToAsk], and never another one when that phone fails. It
 * connects over public RFCOMM sockets using the PBAP PSE service
 * UUID and the fallback PBAP profile UUID, pulls
 * `telecom/pb.vcf` with [PbapObexClient], parses it with [PbapVCardParser] (skipping the owner
 * card) and caches the result in memory. [CompositeContactsProvider] uses the result only when
 * the standard and vendor providers ranked nothing; [load] tells "no phonebook" apart from an
 * empty one, while [contacts] gives an empty list for both. Logs carry counts/exception class
 * names only — never device addresses, names or contact data.
 *
 * The fetch is one app-scoped single-flight job (D1.3): callers share it and stop waiting at
 * their own deadline without cancelling it, so a cold phonebook keeps loading after a lookup
 * gave up and the next lookup hits the cache.
 *
 * A successfully pulled phonebook belongs to one device address. Past [CACHE_TTL_MS] it is still
 * served while a refresh from that device runs, and a failed refresh keeps it. It is not served
 * while its phone is disconnected, and it is dropped when the phone to ask changes to a phone
 * that connects, when the bond is removed, when the phone answers that contacts access is
 * refused, and by [clearCache]. A connect of a phone that isn't asked leaves it alone.
 * Bluetooth events of devices whose class says they are not a phone are ignored.
 *
 * The receiver is registered when the source is constructed, so the singleton must be created at
 * app start for the prewarm triggers to fire (D1.5).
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
    internal var connectedAddresses: () -> Set<String> = { synchronized(connected) { connected.toSet() } }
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
    internal var totalTimeoutMs: Long = PHONEBOOK_TIMEOUT_MS
    internal var ioDispatcher: CoroutineDispatcher = io
    internal var pairedAddress: () -> String? = { null }
    internal var isLinkConnected: () -> Boolean = { false }

    /** Supplies the paired phone and whether the phone link is connected to it. */
    @Inject
    fun attachPhoneLink(pairing: LinkPairingStore, client: LinkClient) {
        pairedAddress = { pairing.deviceAddress() }
        isLinkConnected = { client.state.value is LinkState.Connected }
    }

    /** Invoked on the main thread after a phone's ACL connect was recorded. */
    internal var onAclConnected: (() -> Unit)? = null

    /**
     * Invoked on the main thread after the ACL disconnect of the phone whose phonebook is kept or
     * loading; also after another phone's disconnect once no phone is connected any more.
     */
    internal var onAclDisconnected: (() -> Unit)? = null

    /** Phones seen connecting and not disconnecting since, the first connected one first. */
    private val connected: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    private val cacheLock = Any()
    private val cacheGeneration = AtomicLong(0L)
    @Volatile
    private var cache: CacheEntry? = null
    private val loadingAddress = AtomicReference<String?>(null)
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
                    if (!mayBePhone(device)) return
                    connected += normalized
                    onPhoneConnected(normalized)
                    notifyAcl(onAclConnected)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    if (!mayBePhone(device)) return
                    connected.removeIf { it.equals(normalized, true) }
                    if (onPhoneDisconnected(normalized)) notifyAcl(onAclDisconnected)
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                    if (state == BluetoothDevice.BOND_NONE) onBondRemoved(normalized)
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
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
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
     * to finish. A kept phonebook answers at once; past its TTL the call also starts a refresh
     * without waiting for it. The wait includes the fetch's wait for the Bluetooth permit (the
     * fetch's own [totalTimeoutMs] budget does not). When the deadline passes while the fetch is
     * still running, the result is [ContactsLayerOutcome.Loading] and the fetch keeps loading in
     * the background. A phone that answers with an empty phonebook is an empty
     * [ContactsLayerOutcome.Loaded]. A disabled adapter, no phone to ask, or a fetch that
     * delivered no phonebook is [ContactsLayerOutcome.Failed] with [PhonebookUnavailable]; an
     * earlier failure never stops a lookup from fetching again.
     */
    suspend fun load(deadlineMs: Long = Long.MAX_VALUE): ContactsLayerOutcome = withContext(ioDispatcher) {
        when (val access = resolveAccess()) {
            is Access.Ready -> ContactsLayerOutcome.Loaded(access.contacts)
            is Access.Stale -> {
                flight.current()
                ContactsLayerOutcome.Loaded(access.contacts)
            }
            Access.Unavailable -> ContactsLayerOutcome.Failed(PhonebookUnavailable())
            is Access.Fetch -> awaitLayerOutcome(flight.current(), deadlineMs, wallClockMs)
        }
    }

    /**
     * Loads or refreshes the phonebook and waits for the fetch to end.
     *
     * Within [FAILURE_RETRY_MS] of a failed fetch it doesn't ask the phone again.
     *
     * @return false when a phone should have delivered a phonebook and did not, so a later retry
     *   is worthwhile; true when a current one is held or there is no phone to ask.
     */
    internal suspend fun prewarm(): Boolean = withContext(ioDispatcher) {
        val access = resolveAccess()
        if (access == Access.Unavailable) {
            Log.i(TAG, "pbap prewarm skipped: no phone to ask")
            return@withContext true
        }
        if (access !is Access.Ready && !hasRecentFailure()) {
            awaitLayerOutcome(flight.current(), Long.MAX_VALUE, wallClockMs)
        }
        cache?.let { it.success && !it.away && isWithinTtl(it) } == true
    }

    private fun hasRecentFailure(): Boolean {
        val entry = cache ?: return false
        if (!entry.success) return isWithinTtl(entry)
        val failedAtMs = entry.refreshFailedAtMs ?: return false
        return nowMs() - failedAtMs in 0..FAILURE_RETRY_MS
    }

    /**
     * Returns cached PBAP contacts, refreshing per-device on TTL or Bluetooth connection change.
     *
     * A non-empty phonebook is fresh for [CACHE_TTL_MS]; an empty one or a failed fetch gives an
     * empty list, isn't kept and only holds back [prewarm] for [FAILURE_RETRY_MS]. Fetches share a [totalTimeoutMs] budget across the per-UUID attempts, each itself bounded by
     * [fetchTimeoutMs].
     */
    suspend fun contacts(): List<Contact> = when (val outcome = load()) {
        is ContactsLayerOutcome.Loaded -> outcome.contacts
        ContactsLayerOutcome.Loading -> emptyList()
        is ContactsLayerOutcome.Failed ->
            if (outcome.error is PhonebookUnavailable) emptyList() else throw outcome.error
    }

    /** True while the cached phonebook (success or brief failure entry) is still within its TTL. */
    fun hasFreshCache(): Boolean {
        val entry = cache ?: return false
        return !entry.away && isWithinTtl(entry)
    }

    /**
     * True when Bluetooth is enabled and a phone is connected: an ACL connect this receiver saw
     * (or an address the [connectedAddresses] seam reports), the phone link's phone, or a car-side
     * audio profile (the only sign after an app start with the phone already connected).
     */
    fun isPhoneConnected(): Boolean {
        val adapter = adapterOrNull() ?: return false
        if (!isAdapterEnabled(adapter)) return false
        return knownConnectedAddresses().isNotEmpty() || isCarAudioProfileConnected(adapter)
    }

    /**
     * Returns the phone on [adapter] that may be asked over PBAP now, as a list of at most one.
     *
     * The phone paired with the phone link, while still bonded, is the only one, connected or
     * not. Without such a pairing it is the connected phone, with several the one that connected
     * first; with none known to be connected, the only bonded phone. Never a device that says it
     * is not a phone, and empty when choosing would be a guess between phones. Every PBAP read of
     * phone data takes its device from here.
     */
    internal fun phonesToAsk(adapter: BluetoothAdapter): List<BluetoothDevice> =
        candidateDevices(adapter, knownConnectedAddresses())

    /**
     * Drops the kept phonebook and cancels an in-flight fetch (contacts access withdrawn, another
     * phone took over, and tests); the next lookup starts a fresh fetch, and a fetch that was
     * already running discards its result instead of writing it back.
     */
    fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration.incrementAndGet()
            cache = null
        }
        flight.cancel()
    }

    /**
     * Ignores a phone that isn't the one to ask. A reconnect of the kept phone makes its
     * phonebook due for a refresh; any other phone to ask takes over. A connect of the device
     * being loaded leaves the load running, because opening the PBAP socket itself can raise the
     * ACL link.
     */
    private fun onPhoneConnected(address: String) {
        val asked = adapterOrNull()?.let(::phonesToAsk)?.firstOrNull()?.let(::addressOf)
        if (asked != null && !asked.equals(address, ignoreCase = true)) return
        synchronized(cacheLock) {
            val entry = cache
            if (entry != null && entry.belongsTo(address)) {
                cache = entry.copy(
                    fetchedAtMs = nowMs() - CACHE_TTL_MS - 1,
                    away = false,
                    refreshFailedAtMs = null,
                )
                return
            }
            if (address.equals(loadingAddress.get(), ignoreCase = true)) {
                cache = null
                return
            }
        }
        clearCache()
    }

    /** Returns whether the disconnect concerns the phonebook, see [onAclDisconnected]. */
    private fun onPhoneDisconnected(address: String): Boolean {
        val isLoading = address.equals(loadingAddress.get(), ignoreCase = true)
        if (isLoading) {
            cacheGeneration.incrementAndGet()
            flight.cancel()
        }
        synchronized(cacheLock) {
            val entry = cache
            if (entry != null && entry.belongsTo(address)) {
                cache = entry.copy(away = true, refreshFailedAtMs = null)
                return true
            }
            if (entry != null && !entry.success) cache = null
        }
        return isLoading || !isPhoneConnected()
    }

    private fun onBondRemoved(address: String) {
        connected.removeIf { it.equals(address, true) }
        val isKept = cache?.belongsTo(address) == true
        if (isKept || address.equals(loadingAddress.get(), ignoreCase = true)) clearCache()
    }

    /** False only for a device that reports a class other than phone; an unknown class counts. */
    private fun mayBePhone(device: BluetoothDevice): Boolean {
        val major = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull() ?: return true
        return major == BluetoothClass.Device.Major.PHONE
    }

    private sealed interface Access {
        data class Ready(val contacts: List<Contact>) : Access

        /** A kept phonebook past its TTL; [devices] holds its own phone only. */
        data class Stale(
            val contacts: List<Contact>,
            val adapter: BluetoothAdapter,
            val devices: List<BluetoothDevice>,
        ) : Access

        data object Unavailable : Access
        data class Fetch(val adapter: BluetoothAdapter, val devices: List<BluetoothDevice>) : Access
    }

    private fun resolveAccess(): Access {
        val adapter = adapterOrNull() ?: return Access.Unavailable
        if (!isAdapterEnabled(adapter)) return Access.Unavailable
        val devices = phonesToAsk(adapter)
        if (devices.isEmpty()) return Access.Unavailable
        val entry = cache?.takeIf { it.success } ?: return Access.Fetch(adapter, devices)
        return resolveKept(entry, adapter, devices)
    }

    private fun resolveKept(entry: CacheEntry, adapter: BluetoothAdapter, devices: List<BluetoothDevice>): Access {
        val own = devices.filter { device -> addressOf(device)?.let(entry::belongsTo) == true }
        if (own.isEmpty() || entry.away) return Access.Fetch(adapter, devices)
        if (isWithinTtl(entry)) return Access.Ready(entry.contacts)
        return Access.Stale(entry.contacts, adapter, own)
    }

    private fun isWithinTtl(entry: CacheEntry): Boolean =
        nowMs() - entry.fetchedAtMs in 0..if (entry.success) CACHE_TTL_MS else FAILURE_RETRY_MS

    private suspend fun fetchPhonebook(): ContactsLayerOutcome {
        // Snapshot before access resolution: a clear during either step makes the commit stale.
        val startedGeneration = cacheGeneration.get()
        return when (val access = resolveAccess()) {
            is Access.Ready -> ContactsLayerOutcome.Loaded(access.contacts)
            is Access.Stale -> fetchAndCache(access.adapter, access.devices, startedGeneration)
            Access.Unavailable -> ContactsLayerOutcome.Failed(PhonebookUnavailable())
            is Access.Fetch -> fetchAndCache(access.adapter, access.devices, startedGeneration)
        }
    }

    private suspend fun fetchAndCache(
        adapter: BluetoothAdapter,
        devices: List<BluetoothDevice>,
        startedGeneration: Long,
    ): ContactsLayerOutcome = try {
        val refused = HashSet<String>()
        val fetched = fetchDevices(adapter, devices, refused)
        currentCoroutineContext().ensureActive()
        commit(fetched, refused, startedGeneration)
        if (fetched != null) {
            ContactsLayerOutcome.Loaded(fetched.second)
        } else {
            ContactsLayerOutcome.Failed(PhonebookUnavailable())
        }
    } catch (cancelled: CancellationException) {
        // A CancellationException raised by the fetch itself becomes a typed failure; cancelling
        // this job (cache clear or ACL change) rethrows through ensureActive().
        currentCoroutineContext().ensureActive()
        ContactsLayerOutcome.Failed(cancelled)
    }

    /**
     * Stores a finished fetch unless the cache was cleared since it started. A failed fetch or an
     * empty phonebook keeps the phonebook held before, unless its own phone refused access.
     */
    private fun commit(fetched: Pair<String, List<Contact>>?, refused: Set<String>, startedGeneration: Long) {
        synchronized(cacheLock) {
            if (cacheGeneration.get() != startedGeneration) return
            val kept = cache?.takeIf { it.success && refused.none(it::belongsTo) }
            cache = when {
                fetched != null && fetched.second.isNotEmpty() -> CacheEntry(fetched.first, fetched.second, nowMs(), success = true)
                kept != null -> kept.copy(refreshFailedAtMs = nowMs())
                else -> CacheEntry(null, emptyList(), nowMs(), success = false)
            }
        }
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
        }.mapTo(LinkedHashSet()) { it.trim().uppercase(Locale.ROOT) }

    /** ACL-connected phones, first connected first, plus the link's phone while it is up; uppercase. */
    private fun knownConnectedAddresses(): Set<String> {
        val linked = linkedAddress() ?: return readConnectedAddresses()
        return readConnectedAddresses() + linked
    }

    private fun linkedAddress(): String? =
        if (isLinkConnected()) pairedAddress()?.uppercase(Locale.ROOT) else null

    private fun candidateDevices(adapter: BluetoothAdapter, connected: Set<String>): List<BluetoothDevice> {
        val bonded = bondedDevices(adapter).filter { addressOf(it) != null }
            .associateBy { addressOf(it)?.uppercase(Locale.ROOT).orEmpty() }
        val phones = bonded.filterValues(::mayBePhone)
        val linkPhone = phones[pairedAddress()?.uppercase(Locale.ROOT)]
        if (linkPhone != null) return listOf(linkPhone)
        if (connected.isEmpty()) return listOfNotNull(phones.values.singleOrNull())
        val firstConnected = connected.firstNotNullOfOrNull { address ->
            val device = bonded[address] ?: runCatching { adapter.getRemoteDevice(address) }.getOrNull()
            device?.takeIf(::mayBePhone)
        }
        return listOfNotNull(firstConnected)
    }

    private fun addressOf(device: BluetoothDevice): String? =
        runCatching { device.address?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Returns the first non-empty phonebook of [devices] (see [phonesToAsk]) with its address,
     * trying each service UUID. When none has contacts, returns an empty one if the phone
     * answered with that, else null.
     */
    private suspend fun fetchDevices(
        adapter: BluetoothAdapter,
        devices: List<BluetoothDevice>,
        refused: MutableSet<String>,
    ): Pair<String, List<Contact>>? {
        var deadline = nowMs() + totalTimeoutMs.coerceAtLeast(1L)
        var emptyAnswer: Pair<String, List<Contact>>? = null
        for (device in devices) {
            currentCoroutineContext().ensureActive()
            val address = addressOf(device)
            for (uuid in PbapObexClient.SERVICE_UUIDS) {
                currentCoroutineContext().ensureActive()
                if (deadline - nowMs() <= 0L) {
                    Log.w(TAG, "pbap fetch budget exhausted")
                    return emptyAnswer
                }
                loadingAddress.set(address)
                val attempt = runCatching {
                    val waitStartedAt = nowMs()
                    channelArbiter.acquirePbapSetup().use { permit ->
                        // Waiting for a connecting link must not use up the phonebook's budget (LNK-11).
                        deadline += nowMs() - waitStartedAt
                        currentCoroutineContext().ensureActive()
                        val timeoutMs = minOf(fetchTimeoutMs, deadline - nowMs()).coerceAtLeast(1L)
                        fetchFromDevice(adapter, device, uuid, permit, timeoutMs)
                    }
                }
                loadingAddress.compareAndSet(address, null)
                val fetched = attempt.getOrElse { error ->
                    if (error is CancellationException) throw error
                    if (error is PbapAccessRefused && address != null) refused += address
                    Log.w(TAG, "pbap device fetch failed: ${error.javaClass.simpleName}")
                    null
                }
                if (fetched != null && fetched.isNotEmpty()) return (address ?: "") to fetched
                if (fetched != null) {
                    Log.d(TAG, "pbap attempt returned an empty phonebook")
                    emptyAnswer = (address ?: "") to fetched
                }
            }
        }
        return emptyAnswer
    }

    private suspend fun fetchFromDevice(
        adapter: BluetoothAdapter,
        device: BluetoothDevice,
        uuid: UUID,
        setupPermit: AutoCloseable,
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
        } catch (error: PbapAccessRefused) {
            throw error // the caller drops the phonebook of a phone that refuses access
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

    private fun blockingFetch(socket: BluetoothSocket, setupPermit: AutoCloseable): List<Contact>? {
        // Channel setup is serialized with the phone link's RFCOMM setup (plan section 4.3.2);
        // once connected, the PBAP channel and the link channel may coexist, so the permit is
        // released right after connect.
        setupPermit.use { socket.connect() }
        val client = obexClientFactory()
        val bytes = client.fetchPhonebook(socket.inputStream, socket.outputStream)
        if (bytes == null) {
            if (client.accessRefused) throw PbapAccessRefused()
            return null
        }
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
        /** Set while the entry's phone is disconnected. */
        val away: Boolean = false,
        val refreshFailedAtMs: Long? = null,
    ) {
        fun belongsTo(address: String): Boolean = address.equals(deviceAddress, ignoreCase = true)
    }

    private class PbapAccessRefused : IOException("pbap access refused")

    companion object {
        private const val TAG = "PbapContacts"
        const val CACHE_TTL_MS = 5 * 60_000L
        const val FAILURE_RETRY_MS = 30_000L
        // No lookup waits for the whole fetch (it has its own deadline), so a large phonebook
        // gets the time to arrive and answer the next one.
        private const val FETCH_TIMEOUT_MS = 30_000L
        private const val PHONEBOOK_TIMEOUT_MS = 40_000L

        /** Total budget of a PBAP call-history pull, whose caller waits for it. */
        internal const val TOTAL_TIMEOUT_MS = 10_000L
    }
}
