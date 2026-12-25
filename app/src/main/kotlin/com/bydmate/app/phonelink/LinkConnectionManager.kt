package com.bydmate.app.phonelink

import com.bydmate.app.assistant.signals.PowerState
import com.bydmate.app.diagnostics.LinkLog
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
 * The ignition power signal the link observes (D-10): ON, OFF or UNKNOWN.
 *
 * The content gate clears on the fall to [PowerState.OFF] and the connection manager connects
 * unless the car is known [PowerState.OFF]; [PowerState.UNKNOWN] never blocks the link or pairing
 * and never counts as off (AV-16, plan section 4.3.2).
 */
interface LinkPowerSignal {
    /** Current ignition power state. */
    val power: StateFlow<PowerState>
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
    /**
     * True while the debug TCP transport is enabled (debug builds only); the link then needs no
     * Bluetooth ACL connection and the Bluetooth presence hint is unknown (LNK-9).
     */
    fun usesTcp(): Boolean = debugOptions.isTcpActive()

    /** Opens a connection to [address]; uses the debug TCP transport only in debug builds. */
    @Throws(IOException::class)
    fun open(address: String?): LinkTransportConnection {
        if (usesTcp()) return TcpLinkTransport.connect()
        val target = address ?: throw IOException("No paired Bluetooth address")
        return bluetooth.openRfcomm(target)
    }
}

/**
 * Owns the phone link's connection lifecycle on the head unit (plan section 4.3.2, LP.11):
 *
 * - connects when the paired phone's Bluetooth comes up (`ACTION_ACL_CONNECTED`, or at service
 *   start); the connectivity check is only a hint — `null` (unknown) stays unknown and only
 *   Bluetooth reporting the phone gone (ACL disconnected, Bluetooth off) stops connecting;
 * - retries after 2, 5, 15 and 30 s, then every 60 s until Bluetooth reports the phone gone
 *   (LNK-1); an accepted hello or a finished pairing marks the phone present;
 * - treats ignition power as ON, OFF or UNKNOWN (D-10): UNKNOWN never blocks the link or pairing
 *   and never counts as off, and a driver-started pairing always completes its handshake (LNK-3);
 *   once a confirmed OFF is latched, only a confirmed ON resumes automatic connecting, so an
 *   OFF→UNKNOWN report cannot restart the link while the car is off;
 * - with the debug TCP transport enabled (debug builds only) the Bluetooth presence hint is
 *   ignored for connecting and connection hints, since TCP needs no Bluetooth ACL link (LNK-9);
 * - stops automatic reconnecting after `unknown_peer` / `bad_proof` (state
 *   [LinkErrorReason.PAIR_AGAIN]: pair again) and after `version` (state
 *   [LinkErrorReason.UPDATE_PHONE_APP]: until an app is updated);
 * - holds an exclusive pairing lock: while a pairing attempt runs, no other connection opens,
 *   and a failed or cancelled pairing resumes the old pairing's connect schedule (LNK-4);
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
        data class PowerChanged(val state: PowerState) : Event
        data class AclConnected(val address: String) : Event
        data class AclDisconnected(val address: String) : Event
        data object HelloAccepted : Event
        data object RetryDue : Event
        data class SessionEnded(val end: LinkSessionEnd) : Event
        data object ReconnectRequested : Event
        data object PairingEnded : Event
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
    private var power: PowerState = PowerState.UNKNOWN

    /** Latched once a confirmed [PowerState.OFF] is seen; cleared only by a confirmed ON (LNK-3). */
    @Volatile
    private var knownOff = false

    @Volatile
    private var hintConnected: Boolean? = null
    @Volatile
    private var retryAttempt = 0
    private var retryJob: Job? = null

    @Volatile
    private var pairingActive = false

    /** True once [completePairing] took the pairing connection; touched by the pairing coroutine. */
    @Volatile
    private var pairingHandedOver = false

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

    init {
        // LNK-5: a new pairing (or a pairing cleared from the store) owns none of the old
        // phone's in-memory capabilities, held content or clock offset.
        pairingStore.addPairingChangedListener(::onPairingChanged)
    }

    private fun onPairingChanged() {
        client.clearCapabilities()
        contentGate.clearAll()
        clockSync.reset()
        // A problem of the previous pairing says nothing about this one.
        LinkLog.resetProblem()
    }

    /** Starts observing power, ACL broadcasts and hello accepts; safe to call once. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        events.trySend(Event.Init)
        scope.launch { client.connectedStatus.collect { events.trySend(Event.HelloAccepted) } }
        scope.launch { powerSignal.power.collect { events.trySend(Event.PowerChanged(it)) } }
        bluetooth.registerAclObserver(
            onConnected = { address -> events.trySend(Event.AclConnected(address)) },
            onDisconnected = { address -> events.trySend(Event.AclDisconnected(address)) },
        )
        // UNKNOWN never counts as off; only a fall to OFF clears link content (AV-16, D-10).
        contentGate.start(
            powerSignal.power.map { it != PowerState.OFF }.distinctUntilChanged(),
            client.state.map { it is LinkState.Connected }.distinctUntilChanged(),
        )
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
        pairingHandedOver = false
        cancelRetry()
        invalidateAttempts()
        markDisconnected()
        return true
    }

    /**
     * Releases the pairing lock.
     *
     * Unless [completePairing] took the connection over, the old pairing's connect schedule
     * resumes (LNK-4): a failed or cancelled pairing must not leave the link down.
     */
    fun endPairing() {
        pairingActive = false
        if (!pairingHandedOver) events.trySend(Event.PairingEnded)
        pairingHandedOver = false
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
     * [reader] is the pairing reader that owns the connection: the handshake reuses it, so no
     * second reader starts over the same socket and no buffered frame is swallowed (LNK-2).
     *
     * A driver-started pairing always completes its handshake, even while the car reports
     * [PowerState.OFF] (LNK-3); the session itself is not opened while the car is off (AV-16). A
     * connection handed over while an unpair is running is closed without a handshake.
     */
    internal fun completePairing(connection: LinkTransportConnection, reader: ConnectionFrameReader? = null) {
        pairingHandedOver = true
        pairingStore.clearVersionBlock()
        blockedVersion = false
        blockedPhoneTooOld = false
        blockedPairAgain = false
        retryAttempt = 0
        if (unpairing) {
            pairingActive = false
            trace.record(OP_CONNECT, LinkTraceDirection.LOCAL, errorCode = "stale_attempt")
            reader?.cancel()
            connection.close()
            if (pairingStore.isPaired()) markDisconnected()
            return
        }
        // A finished pairing marks the phone as present (LNK-1).
        hintConnected = true
        val generation = attemptGeneration.incrementAndGet()
        client.setState(LinkState.Connecting)
        // Install the handover connection before releasing the pairing lock: the actor checks
        // [activeConnection] and [connectionJob], so no second connection can start in between.
        activeConnection = connection
        pairingActive = false
        connectionJob = scope.launch {
            try {
                runHandshakeAndSession(connection, generation, reader)
            } finally {
                reader?.cancel()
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
                is Event.PowerChanged -> onPowerChanged(event.state)
                is Event.AclConnected -> onAclConnected(event.address)
                is Event.AclDisconnected -> onAclDisconnected(event.address)
                Event.HelloAccepted -> onHelloAccepted()
                Event.RetryDue -> onRetryDue()
                is Event.SessionEnded -> onSessionEnded(event.end)
                Event.ReconnectRequested -> onReconnectRequested()
                Event.PairingEnded -> onPairingEnded()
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
        if (isKnownOff() || pairingActive) return
        launchFromHint(resetBackoffFirst = true)
    }

    /**
     * Handles one ignition power state change. A confirmed OFF latches the known-off state and
     * only a confirmed ON clears it: an OFF→UNKNOWN report never resumes connecting (LNK-3).
     * UNKNOWN otherwise neither blocks nor counts as off (D-10).
     */
    private fun onPowerChanged(state: PowerState) {
        power = state
        when (state) {
            PowerState.OFF -> {
                knownOff = true
                stopForPowerOff()
            }
            PowerState.ON -> {
                // A confirmed drive start: restart the connect schedule from scratch.
                knownOff = false
                resetBackoff()
                resumeConnection()
            }
            PowerState.UNKNOWN -> Unit
        }
    }

    private fun isKnownOff(): Boolean = power == PowerState.OFF || knownOff

    private fun stopForPowerOff() {
        cancelRetry()
        invalidateAttempts()
        hintConnected = null
        if (pairingStore.isPaired() && client.state.value !is LinkState.Error) {
            client.setState(LinkState.Disconnected)
        }
    }

    /** Tries to connect when no attempt is running, the link is not blocked and the hint isn't false. */
    private fun resumeConnection() {
        if (!pairingStore.isPaired() || isBlocked()) return
        if (connectionJob?.isActive == true || activeConnection != null) return
        launchFromHint(resetBackoffFirst = false)
    }

    private fun launchFromHint(resetBackoffFirst: Boolean) {
        val address = pairingStore.record()?.deviceAddress
        val hint = currentHint(address)
        hintConnected = hint
        if (hint == false) return
        if (resetBackoffFirst) resetBackoff()
        launchAttempt()
    }

    /**
     * The Bluetooth presence hint for [address]: unknown (null) while the debug TCP transport is
     * active, because TCP needs no Bluetooth ACL link (LNK-9); otherwise the phone's Bluetooth
     * state.
     */
    private fun currentHint(address: String?): Boolean? =
        if (transportFactory.usesTcp()) null else address?.let { bluetooth.connectedHint(it) }

    /**
     * An accepted hello proves the phone is present: the retry schedule restarts (LNK-1) and
     * earlier link problems are over.
     */
    private fun onHelloAccepted() {
        hintConnected = true
        retryAttempt = 0
        LinkLog.resetProblem()
    }

    private fun onAclConnected(address: String) {
        val pairedAddress = pairingStore.record()?.deviceAddress ?: return
        if (!address.equals(pairedAddress, ignoreCase = true)) return
        hintConnected = true
        if (isKnownOff() || isBlocked()) return
        if (!pairingStore.isPaired()) return
        resetBackoff()
        launchAttempt()
    }

    private fun onAclDisconnected(address: String) {
        // With TCP the link does not use Bluetooth: an ACL drop must not clear the hint or
        // abandon the loopback connection (LNK-9).
        if (transportFactory.usesTcp()) return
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
        if (isKnownOff()) {
            client.setState(LinkState.Disconnected)
            return
        }
        if (pairingActive || unpairing) return
        // A live session or an in-flight attempt is abandoned so the retry starts from scratch.
        invalidateAttempts()
        val address = pairingStore.record()?.deviceAddress
        hintConnected = if (transportFactory.usesTcp()) {
            null
        } else {
            address?.let { bluetooth.connectedHint(it) } ?: true
        }
        launchAttempt()
    }

    /** A failed or cancelled pairing resumes the old pairing's connect schedule (LNK-4). */
    private fun onPairingEnded() {
        if (pairingActive || unpairing) return
        if (!pairingStore.isPaired()) return
        markDisconnected()
        if (canConnect()) scheduleRetry()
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
                // Only a removal by the phone is news to the driver; it is recorded after the
                // delete, which resets the shown problem.
                val removedByPhone = !unpairing && pairingStore.isPaired()
                cancelRetry()
                deleteLocalPairing()
                if (removedByPhone) trace.record(OP_SESSION, LinkTraceDirection.LOCAL, errorCode = "unpaired")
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
        // UNKNOWN never blocks connecting and never counts as off (D-10, LNK-3); after a
        // confirmed OFF only a confirmed ON resumes (LNK-3).
        if (isKnownOff()) return false
        // Only a known-disconnected hint stops connecting; null stays unknown (LNK-1).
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

    private suspend fun runHandshakeAndSession(
        connection: LinkTransportConnection,
        generation: Long,
        suppliedReader: ConnectionFrameReader? = null,
    ) {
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
            runHandshake(connection, key, pairingStore.carId(), record.phoneId, suppliedReader)
        } finally {
            wipeBytes(key)
        }
        when (outcome) {
            HandshakeOutcome.TransportClosed -> {
                trace.record(OP_HANDSHAKE, LinkTraceDirection.LOCAL, errorCode = "closed")
                events.trySend(Event.AttemptFailed(generation))
            }
            is HandshakeOutcome.Failed -> onHandshakeFailed(outcome.failure, generation)
            is HandshakeOutcome.Ready -> onHandshakeReady(connection, outcome.keys)
        }
    }

    /**
     * Starts the session after a ready handshake, unless the car is known off: a driver-started
     * pairing completes its handshake even then, but the ignition-off content clear must not be
     * followed by a fresh session (AV-16, LNK-3).
     */
    private suspend fun onHandshakeReady(connection: LinkTransportConnection, keys: SessionKeys) {
        if (isKnownOff()) {
            trace.record(OP_CONNECT, LinkTraceDirection.LOCAL, errorCode = "stale_attempt")
            keys.clear()
            markDisconnected()
            return
        }
        runSession(connection, keys)
    }

    private suspend fun runHandshake(
        connection: LinkTransportConnection,
        key: ByteArray,
        carId: ByteArray,
        phoneId: ByteArray,
        suppliedReader: ConnectionFrameReader? = null,
    ): HandshakeOutcome {
        val handshake = CarHandshake(key, carId, phoneId)
        val writer = FrameWriter(connection.output)
        // The pairing reader may already hold a pending read on this socket; reuse it so the
        // phone's first handshake frame is not swallowed (LNK-2).
        val reader = suppliedReader ?: ConnectionFrameReader(connection, scope, ioDispatcher)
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
        // An unknown hint stays unknown: retries continue on the 2/5/15/30/60 s schedule until
        // Bluetooth reports the phone gone (LNK-1).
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
