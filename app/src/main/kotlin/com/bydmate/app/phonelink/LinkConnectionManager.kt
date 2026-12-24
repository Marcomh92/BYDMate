package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.CarHandshake
import com.bydmate.app.phonelink.protocol.ClosingReason
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.HandshakeFailure
import com.bydmate.app.phonelink.protocol.HandshakeFailureReason
import com.bydmate.app.phonelink.protocol.HandshakeRecovery
import com.bydmate.app.phonelink.protocol.HandshakeResult
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.Operation
import com.bydmate.app.phonelink.protocol.SessionCodecs
import com.bydmate.app.phonelink.protocol.SessionHelloRequest
import com.bydmate.app.phonelink.protocol.SessionKeys
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The ignition power signal the link observes: the content gate clears on its falling edge and
 * the connection manager connects only while the car is powered (AV-16, plan section 4.3.2).
 */
fun interface LinkPowerSignal {
    /** Ignition power state; a falling edge means the car switched off. */
    fun powered(): StateFlow<Boolean>
}

/** What [LinkConnectionManager.unpair] could tell the phone. */
enum class UnpairOutcome {
    /** The car sent `session.unpair` and the phone answered; the phone deleted its pairing. */
    UNPAIRED_PHONE_NOTIFIED,

    /** The car deleted its side only; the phone keeps its pairing until its user removes it. */
    LOCAL_ONLY,
}

/** Opens a transport to the paired phone: RFCOMM normally, debug TCP in debug builds when enabled. */
class LinkTransportFactory(
    private val bluetooth: LinkBluetooth,
    private val debugOptions: LinkDebugOptions,
) {
    /** Opens a connection to [address]; uses the debug TCP transport only in debug builds. */
    @Throws(IOException::class)
    fun open(address: String?): LinkTransportConnection {
        if (debugOptions.isTcpActive()) return TcpLinkTransport.connect()
        val target = address ?: throw IOException("No paired Bluetooth address")
        return bluetooth.openRfcomm(target)
    }
}

/**
 * Owns the phone link's connection lifecycle on the head unit (plan section 4.3.2, LP.11):
 *
 * - connects when the paired phone's Bluetooth comes up (`ACTION_ACL_CONNECTED`, or at service
 *   start when the phone is already connected); the connectivity check is only a hint — when it
 *   can't tell, one connect is tried;
 * - retries after 2, 5, 15 and 30 s, then every 60 s while the phone stays connected;
 * - stops automatic reconnecting after `unknown_peer` / `bad_proof` (state
 *   [LinkErrorReason.PAIR_AGAIN]: pair again) and after `version` (state
 *   [LinkErrorReason.UPDATE_PHONE_APP]: until an app is updated);
 * - holds an exclusive pairing lock: while a pairing attempt runs, no other connection opens;
 * - runs the handshake (LP.5) and then the session through [LinkClient], and decides the next
 *   step from `session.closing`: `unpaired` deletes the local pairing, `replaced` and `shutdown`
 *   reconnect per the schedule;
 * - [unpair] sends `session.unpair` when connected, then deletes the key, the record, the
 *   persisted capabilities and all in-memory link content.
 */
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList", "LongMethod", "CyclomaticComplexMethod", "SwallowedException") // one actor; transport and Keystore failures map to fixed trace codes (LP.12)
class LinkConnectionManager internal constructor(
    private val bluetooth: LinkBluetooth,
    private val arbiter: BtChannelArbiter,
    private val pairingStore: LinkPairingStore,
    private val client: LinkClient,
    private val clockSync: LinkClockSync,
    private val trace: LinkTrace,
    private val contentGate: LinkContentGate,
    private val capabilitiesStore: LinkCapabilitiesStore,
    private val transportFactory: LinkTransportFactory,
    private val powerSignal: LinkPowerSignal,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val monotonic: LinkClock,
    private val appVersion: String,
    private val carName: String?,
) {
    private sealed interface Event {
        data object Init : Event
        data class Powered(val on: Boolean) : Event
        data class AclConnected(val address: String) : Event
        data class AclDisconnected(val address: String) : Event
        data object HelloAccepted : Event
        data object RetryDue : Event
        data class SessionEnded(val end: LinkSessionEnd) : Event
        data object ReconnectRequested : Event
        data class AttemptFailed(val generation: Long) : Event
    }

    private sealed interface HandshakeOutcome {
        data class Ready(val keys: SessionKeys) : HandshakeOutcome
        data class Failed(val failure: HandshakeFailure) : HandshakeOutcome
        data object TransportClosed : HandshakeOutcome
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    @Volatile
    private var started = false

    // Actor-owned fields (touched only by [runActor]) unless marked volatile.
    @Volatile
    private var powered: Boolean? = null
    private var hintConnected: Boolean? = null
    private var retryAttempt = 0
    private var retryJob: Job? = null

    @Volatile
    private var pairingActive = false

    @Volatile
    private var unpairing = false

    @Volatile
    private var blockedPairAgain = false

    @Volatile
    private var blockedVersion = false

    @Volatile
    private var blockedPhoneTooOld = false

    @Volatile
    private var activeConnection: LinkTransportConnection? = null

    @Volatile
    private var connectionJob: Job? = null

    /** Incremented whenever an in-flight attempt must be abandoned (power off, ACL drop, pairing). */
    private val attemptGeneration = AtomicLong(0L)

    /** Starts observing power, ACL broadcasts, session ends and hello accepts; safe to call once. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        events.trySend(Event.Init)
        scope.launch { client.sessionEnds.collect { events.trySend(Event.SessionEnded(it)) } }
        scope.launch { client.connectedStatus.collect { events.trySend(Event.HelloAccepted) } }
        scope.launch { powerSignal.powered().collect { events.trySend(Event.Powered(it)) } }
        bluetooth.registerAclObserver(
            onConnected = { address -> events.trySend(Event.AclConnected(address)) },
            onDisconnected = { address -> events.trySend(Event.AclDisconnected(address)) },
        )
        contentGate.start(powerSignal.powered(), client.state.map { it is LinkState.Connected }.distinctUntilChanged())
        scope.launch { runActor() }
    }

    /**
     * Asks the manager to reconnect now (for example after the driver updated the phone app).
     *
     * Clears the "update the phone app" block and resets the retry schedule. When the pairings
     * no longer match (state PAIR_AGAIN), it keeps that state: the driver has to pair again.
     */
    fun requestReconnect() {
        events.trySend(Event.ReconnectRequested)
    }

    /**
     * Unpairs the phone (plan section 4.3.3).
     *
     * When a session is connected, sends `session.unpair` and waits up to [UNPAIR_TIMEOUT_MS]
     * for the answer; then deletes the key, the record, the persisted capabilities and all
     * in-memory link content.
     */
    suspend fun unpair(): UnpairOutcome {
        unpairing = true
        try {
            var notified = false
            if (client.currentStatus() != null) {
                val reply = withTimeoutOrNull(UNPAIR_TIMEOUT_MS) {
                    client.request(Operation.SESSION_UNPAIR, SessionCodecs.encodeEmptyBody())
                }
                notified = reply is SessionReply.Response
            }
            closeActiveConnectionAndWait()
            deleteLocalPairing()
            client.setState(LinkState.Unpaired)
            return if (notified) UnpairOutcome.UNPAIRED_PHONE_NOTIFIED else UnpairOutcome.LOCAL_ONLY
        } finally {
            unpairing = false
        }
    }

    // --- pairing hooks (called by LinkPairingManager) ---

    /** Takes the exclusive pairing lock; returns false when a pairing is already running. */
    @Synchronized
    fun tryBeginPairing(): Boolean {
        if (pairingActive) return false
        pairingActive = true
        cancelRetry()
        invalidateAttempts()
        return true
    }

    /** Releases the pairing lock. */
    fun endPairing() {
        pairingActive = false
    }

    /**
     * Opens a connection for a pairing attempt to [address]: through [BtChannelArbiter], and
     * through the debug TCP transport in debug builds when it is enabled.
     */
    @Throws(IOException::class)
    fun openPairingConnection(address: String): LinkTransportConnection = openTransport(address)

    /**
     * Hands a pairing connection that completed LP.4 to the manager: clears the stop blocks and
     * runs the handshake and session (LP.4 Finishing) on the same connection.
     *
     * A connection handed over while the car is powered off or an unpair is running is closed
     * without a handshake (AV-16: the ignition-off content clear must not be followed by a fresh
     * session).
     */
    fun completePairing(connection: LinkTransportConnection) {
        pairingStore.clearVersionBlock()
        blockedVersion = false
        blockedPhoneTooOld = false
        blockedPairAgain = false
        retryAttempt = 0
        if (powered == false || unpairing) {
            pairingActive = false
            trace.record(OP_CONNECT, LinkTraceDirection.LOCAL, errorCode = "stale_attempt")
            connection.close()
            if (pairingStore.isPaired() && !unpairing) markDisconnected()
            return
        }
        val generation = attemptGeneration.incrementAndGet()
        client.setState(LinkState.Connecting)
        // Install the handover connection before releasing the pairing lock: the actor checks
        // [activeConnection] and [connectionJob], so no second connection can start in between.
        activeConnection = connection
        pairingActive = false
        connectionJob = scope.launch {
            try {
                runHandshakeAndSession(connection, generation)
            } finally {
                if (activeConnection === connection) activeConnection = null
                connection.close()
                if (connectionJob === coroutineContext[Job]) connectionJob = null
            }
        }
    }

    // --- actor ---

    private suspend fun runActor() {
        for (event in events) {
            when (event) {
                Event.Init -> onInit()
                is Event.Powered -> onPowered(event.on)
                is Event.AclConnected -> onAclConnected(event.address)
                is Event.AclDisconnected -> onAclDisconnected(event.address)
                Event.HelloAccepted -> retryAttempt = 0
                Event.RetryDue -> onRetryDue()
                is Event.SessionEnded -> onSessionEnded(event.end)
                Event.ReconnectRequested -> onReconnectRequested()
                is Event.AttemptFailed -> onAttemptFailed(event.generation)
            }
        }
    }

    private fun onInit() {
        if (!pairingStore.isPaired()) {
            client.setState(LinkState.Unpaired)
            return
        }
        val storedVersion = pairingStore.versionBlock()
        blockedVersion = storedVersion != null && storedVersion == appVersion
        if (blockedVersion || blockedPhoneTooOld) {
            client.setState(LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP))
            return
        }
        client.setState(LinkState.Disconnected)
        if (powered == false || pairingActive) return
        val address = pairingStore.record()?.deviceAddress
        val hint = address?.let { bluetooth.connectedHint(it) }
        hintConnected = hint
        if (hint != false) {
            resetBackoff()
            launchAttempt()
        }
    }

    private fun onPowered(on: Boolean) {
        powered = on
        if (!on) {
            cancelRetry()
            invalidateAttempts()
            hintConnected = null
            if (pairingStore.isPaired() && client.state.value !is LinkState.Error) {
                client.setState(LinkState.Disconnected)
            }
            return
        }
        if (!pairingStore.isPaired() || isBlocked()) return
        val address = pairingStore.record()?.deviceAddress
        val hint = address?.let { bluetooth.connectedHint(it) }
        hintConnected = hint
        if (hint != false) {
            resetBackoff()
            launchAttempt()
        }
    }

    private fun onAclConnected(address: String) {
        val pairedAddress = pairingStore.record()?.deviceAddress ?: return
        if (!address.equals(pairedAddress, ignoreCase = true)) return
        hintConnected = true
        if (powered == false || isBlocked()) return
        if (!pairingStore.isPaired()) return
        resetBackoff()
        launchAttempt()
    }

    private fun onAclDisconnected(address: String) {
        val pairedAddress = pairingStore.record()?.deviceAddress ?: return
        if (!address.equals(pairedAddress, ignoreCase = true)) return
        hintConnected = false
        cancelRetry()
        invalidateAttempts()
        if (client.state.value is LinkState.Connecting) client.setState(LinkState.Disconnected)
    }

    private fun onRetryDue() {
        retryJob = null
        if (canConnect()) launchAttempt()
    }

    private fun onReconnectRequested() {
        if (!pairingStore.isPaired()) {
            client.setState(LinkState.Unpaired)
            return
        }
        if (blockedPairAgain) {
            client.setState(LinkState.Error(LinkErrorReason.PAIR_AGAIN))
            return
        }
        pairingStore.clearVersionBlock()
        blockedVersion = false
        blockedPhoneTooOld = false
        resetBackoff()
        if (powered == false) {
            client.setState(LinkState.Disconnected)
            return
        }
        if (pairingActive || unpairing) return
        // A live session or an in-flight attempt is abandoned so the retry starts from scratch.
        invalidateAttempts()
        val address = pairingStore.record()?.deviceAddress
        hintConnected = address?.let { bluetooth.connectedHint(it) } ?: true
        launchAttempt()
    }

    private fun onSessionEnded(end: LinkSessionEnd) {
        when (end) {
            is LinkSessionEnd.Closing -> onSessionClosing(end.reason)
            LinkSessionEnd.ClosedLocally -> {
                if (pairingActive || unpairing) return
                markDisconnected()
                scheduleRetry()
            }
            LinkSessionEnd.HelloFailed, LinkSessionEnd.LivenessTimeout, LinkSessionEnd.TransportClosed,
            LinkSessionEnd.ProtocolViolation -> {
                if (pairingActive || unpairing) {
                    markDisconnected()
                    return
                }
                trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = end.wireName())
                markDisconnected()
                scheduleRetry()
            }
            LinkSessionEnd.PhoneTooOld -> {
                if (pairingActive || unpairing) {
                    markDisconnected()
                    return
                }
                trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = end.wireName())
                cancelRetry()
                blockedPhoneTooOld = true
                client.setState(LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP))
            }
        }
    }

    private fun onSessionClosing(reason: ClosingReason) {
        when (reason) {
            ClosingReason.UNPAIRED -> {
                trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = "unpaired")
                cancelRetry()
                deleteLocalPairing()
                client.setState(LinkState.Unpaired)
            }
            ClosingReason.REPLACED -> {
                trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = "replaced")
                markDisconnected()
                retryAttempt = 0
                if (!pairingActive && !unpairing) scheduleRetry()
            }
            ClosingReason.SHUTDOWN, ClosingReason.OTHER -> {
                trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = reason.wire.orEmpty().ifEmpty { "other" })
                markDisconnected()
                if (!pairingActive && !unpairing) scheduleRetry()
            }
        }
    }

    /** Sets [LinkState.Disconnected] unless the state is already terminal ([LinkState.Error], [LinkState.Unpaired]). */
    private fun markDisconnected() {
        val state = client.state.value
        if (state !is LinkState.Error && state !is LinkState.Unpaired) client.setState(LinkState.Disconnected)
    }

    private fun deleteLocalPairing() {
        pairingStore.deletePairing()
        pairingStore.clearVersionBlock()
        capabilitiesStore.clear()
        client.clearCapabilities()
        contentGate.clearAll()
        clockSync.reset()
        blockedPairAgain = false
        blockedVersion = false
        blockedPhoneTooOld = false
    }

    /** Whether pairing, unpairing or a handshake stop block a new connection. */
    private fun isBlocked(): Boolean =
        pairingActive || unpairing || blockedPairAgain || blockedVersion || blockedPhoneTooOld

    private fun canConnect(): Boolean {
        if (!pairingStore.isPaired()) return false
        if (isBlocked()) return false
        if (powered == false) return false
        return hintConnected != false
    }

    private fun resetBackoff() {
        retryAttempt = 0
    }

    private fun cancelRetry() {
        retryJob?.cancel()
        retryJob = null
    }

    private fun scheduleRetry() {
        if (!canConnect()) return
        val delayMs = RETRY_DELAYS_MS[retryAttempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        retryAttempt++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            events.trySend(Event.RetryDue)
        }
    }

    private fun launchAttempt() {
        if (!canConnect()) return
        if (connectionJob?.isActive == true) return
        if (activeConnection != null) return
        val address = pairingStore.record()?.deviceAddress
        val generation = attemptGeneration.incrementAndGet()
        client.setState(LinkState.Connecting)
        connectionJob = scope.launch {
            try {
                val connection = try {
                    openTransport(address)
                } catch (e: IOException) {
                    trace.record(OP_CONNECT, LinkTraceDirection.LOCAL, errorCode = "connect_failed")
                    events.trySend(Event.AttemptFailed(generation))
                    return@launch
                }
                if (generation != attemptGeneration.get() || !canConnect()) {
                    // Ignition went off, the ACL dropped or pairing started while the socket was
                    // opening: never handshake or open a session on a stale attempt (AV-16, LP.2).
                    trace.record(OP_CONNECT, LinkTraceDirection.LOCAL, errorCode = "stale_attempt")
                    connection.close()
                    if (client.state.value is LinkState.Connecting) client.setState(LinkState.Disconnected)
                    return@launch
                }
                activeConnection = connection
                trace.record(OP_CONNECT, LinkTraceDirection.LOCAL)
                try {
                    runHandshakeAndSession(connection, generation)
                } finally {
                    if (activeConnection === connection) activeConnection = null
                    connection.close()
                }
            } finally {
                if (connectionJob === coroutineContext[Job]) connectionJob = null
            }
        }
    }

    private fun openTransport(address: String?): LinkTransportConnection {
        arbiter.acquireLinkSetup().use {
            return transportFactory.open(address)
        }
    }

    private suspend fun runHandshakeAndSession(connection: LinkTransportConnection, generation: Long) {
        val record = pairingStore.record()
        if (record == null) {
            handleLocalUnpaired()
            return
        }
        val key = try {
            pairingStore.loadPairingKey()
        } catch (e: LinkKeyStoreException) {
            trace.record(OP_HANDSHAKE, LinkTraceDirection.LOCAL, errorCode = "keystore")
            retryAttempt = 0
            client.setState(LinkState.Error(LinkErrorReason.KEYSTORE_UNAVAILABLE))
            return
        }
        if (key == null) {
            handleLocalUnpaired()
            return
        }
        val outcome = try {
            runHandshake(connection, key, pairingStore.carId(), record.phoneId)
        } finally {
            wipeBytes(key)
        }
        when (outcome) {
            HandshakeOutcome.TransportClosed -> {
                trace.record(OP_HANDSHAKE, LinkTraceDirection.LOCAL, errorCode = "closed")
                events.trySend(Event.AttemptFailed(generation))
            }
            is HandshakeOutcome.Failed -> onHandshakeFailed(outcome.failure, generation)
            is HandshakeOutcome.Ready -> runSession(connection, outcome.keys)
        }
    }

    private suspend fun runHandshake(
        connection: LinkTransportConnection,
        key: ByteArray,
        carId: ByteArray,
        phoneId: ByteArray,
    ): HandshakeOutcome {
        val handshake = CarHandshake(key, carId, phoneId)
        val writer = FrameWriter(connection.output)
        val reader = ConnectionFrameReader(connection, scope, ioDispatcher)
        try {
            handshake.start(monotonic.nowMs())
            if (!drainPlainOutbound({ handshake.pollOutbound() }, writer)) return HandshakeOutcome.TransportClosed
            var result: HandshakeResult? = null
            while (result == null) {
                val now = monotonic.nowMs()
                val due = handshake.nextDeadlineMs()
                if (due != null && now >= due) {
                    result = handshake.onDeadline(now)
                    break
                }
                val waitMs = if (due == null) IDLE_WAIT_MS else (due - now).coerceIn(1L, IDLE_WAIT_MS)
                when (val item = reader.read(secure = false, timeoutMs = waitMs)) {
                    null -> Unit
                    is ConnectionFrameReader.Item.Frame -> result = handshake.onPlainFrame(item.body, monotonic.nowMs())
                    ConnectionFrameReader.Item.Eof, ConnectionFrameReader.Item.Error -> return HandshakeOutcome.TransportClosed
                }
                if (!drainPlainOutbound({ handshake.pollOutbound() }, writer)) return HandshakeOutcome.TransportClosed
            }
            if (!drainPlainOutbound({ handshake.pollOutbound() }, writer)) return HandshakeOutcome.TransportClosed
            return when (result) {
                is HandshakeResult.Ready -> HandshakeOutcome.Ready(result.keys)
                is HandshakeResult.Failed -> HandshakeOutcome.Failed(result.failure)
                null -> HandshakeOutcome.TransportClosed
            }
        } finally {
            reader.cancel()
        }
    }

    private suspend fun runSession(connection: LinkTransportConnection, keys: SessionKeys) {
        val hello = SessionHelloRequest(carVersion = appVersion, carName = carName)
        val phoneName = pairingStore.record()?.phoneName
        val end = try {
            client.openAndRun(connection, keys, hello, phoneName)
        } finally {
            // The client copied the keys into its session; wipe the handover copy (LP.5 key storage).
            keys.clear()
        }
        events.trySend(Event.SessionEnded(end))
    }

    private fun onHandshakeFailed(failure: HandshakeFailure, generation: Long) {
        // A result of an attempt that was already abandoned must not set blocks or overwrite the state.
        if (generation != attemptGeneration.get()) return
        trace.record(OP_HANDSHAKE, LinkTraceDirection.LOCAL, errorCode = failure.reason.name.lowercase(Locale.ROOT))
        when (failure.reason.recovery) {
            HandshakeRecovery.STOP_PAIR_AGAIN -> {
                blockedPairAgain = true
                cancelRetry()
                client.setState(LinkState.Error(LinkErrorReason.PAIR_AGAIN))
            }
            HandshakeRecovery.STOP_VERSION -> {
                blockedVersion = true
                pairingStore.setVersionBlock(appVersion)
                cancelRetry()
                client.setState(LinkState.Error(LinkErrorReason.UPDATE_PHONE_APP))
            }
            HandshakeRecovery.RETRY -> events.trySend(Event.AttemptFailed(generation))
        }
    }

    private fun handleLocalUnpaired() {
        deleteLocalPairing()
        client.setState(LinkState.Unpaired)
    }

    private fun onAttemptFailed(generation: Long) {
        if (generation != attemptGeneration.get()) return
        if (hintConnected == null) {
            // The connectivity hint was unknown: the attempt was the plan's "try one connect".
            // Wait for ACTION_ACL_CONNECTED instead of retrying blindly (section 4.3.2).
            hintConnected = false
        }
        markDisconnected()
        scheduleRetry()
    }

    /** Abandons any in-flight attempt or live connection: cancels the job and closes the socket. */
    private fun invalidateAttempts() {
        attemptGeneration.incrementAndGet()
        connectionJob?.cancel()
        connectionJob = null
        closeActiveConnection()
    }

    private fun closeActiveConnection() {
        val connection = activeConnection
        activeConnection = null
        connection?.close()
    }

    private suspend fun closeActiveConnectionAndWait() {
        cancelRetry()
        val job = connectionJob
        invalidateAttempts()
        if (job != null) withTimeoutOrNull(CLOSE_WAIT_MS) { job.join() }
    }

    private fun LinkSessionEnd.wireName(): String = when (this) {
        is LinkSessionEnd.Closing -> "closing_${reason.wire.orEmpty()}"
        LinkSessionEnd.HelloFailed -> "hello_failed"
        LinkSessionEnd.LivenessTimeout -> "liveness_timeout"
        LinkSessionEnd.TransportClosed -> "transport_closed"
        LinkSessionEnd.ProtocolViolation -> "protocol_violation"
        LinkSessionEnd.ClosedLocally -> "closed_locally"
        LinkSessionEnd.PhoneTooOld -> "old_phone"
    }

    companion object {
        /** LP.11: retry delays in milliseconds, then every 60 s. */
        val RETRY_DELAYS_MS: LongArray = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)

        private const val OP_CONNECT = "connect"
        private const val OP_HANDSHAKE = "handshake"
        private const val OP_SESSION = "session"
        private const val IDLE_WAIT_MS = 100L
        private const val CLOSE_WAIT_MS = 2_000L
        private const val UNPAIR_TIMEOUT_MS = 7_000L
    }
}
