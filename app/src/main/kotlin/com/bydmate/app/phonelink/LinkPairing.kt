package com.bydmate.app.phonelink

import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.phonelink.protocol.CarPairing
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.LinkClock
import com.bydmate.app.phonelink.protocol.PairingFailureReason
import com.bydmate.app.phonelink.protocol.PairingRecord
import com.bydmate.app.phonelink.protocol.PairingResult
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/** Pairing progress shown by [com.bydmate.app.ui.settings.SettingsPhoneLinkPage]. */
sealed interface LinkPairingState {
    /** No pairing attempt is running. */
    data object Idle : LinkPairingState

    /** Connecting to the chosen bonded phone. */
    data class Connecting(val device: PairedBluetoothDevice) : LinkPairingState

    /** Both sides show [code]; the driver compares it and taps [confirm][LinkPairingManager.confirm]. */
    data class ShowCode(val deviceName: String, val peerName: String, val code: String) : LinkPairingState

    /** The driver confirmed the code; the phone still has to confirm it (LNK-13). */
    data object WaitingForPhone : LinkPairingState

    /** Pairing finished; the link runs the handshake on the same connection with [phoneName]. */
    data class Paired(val phoneName: String) : LinkPairingState

    /** The attempt ended with [reason]; the UI shows the matching message (plan section 4.3.3). */
    data class Failed(val reason: LinkPairingFailureReason) : LinkPairingState
}

/** Pairing failure categories of plan section 4.3.3; the UI maps each to its message. */
enum class LinkPairingFailureReason {
    /** `not_in_pairing_mode`: the phone app isn't in pairing mode. */
    NOT_IN_PAIRING_MODE,

    /** `user_rejected` or `timeout`: pairing was cancelled. */
    CANCELLED,

    /** `commit_mismatch`, `bad_confirm`, `invalid_key`, `protocol_error`, or a transport failure. */
    FAILED,

    /** `version`: the phone app doesn't support protocol v1. */
    VERSION,

    /** The Android Keystore cannot wrap the pairing key; pairing is refused, with no fallback. */
    KEY_STORE_UNAVAILABLE,
}

/**
 * Runs the car side of pairing (LP.4, plan section 4.3.3).
 *
 * [start] takes the connection manager's exclusive pairing lock, connects to the chosen bonded
 * phone (no other connection is opened while pairing runs), runs [CarPairing], exposes the SAS
 * code and peer name through [state], and waits for [confirm] or [cancel]. On success it stores
 * the Keystore-wrapped pairing key and hands the same connection to the manager for the
 * handshake (LP.4 Finishing: the handshake follows on the same connection).
 */
@Suppress("TooManyFunctions", "LongParameterList", "LongMethod", "CyclomaticComplexMethod", "SwallowedException") // pairing failures map to fixed trace codes (LP.12) and UI states
class LinkPairingManager internal constructor(
    private val connectionManager: LinkConnectionManager,
    private val pairingStore: LinkPairingStore,
    private val keyStore: LinkKeyStore,
    private val monotonic: LinkClock,
    private val trace: LinkTrace,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val carName: String?,
) {
    private val _state = MutableStateFlow<LinkPairingState>(LinkPairingState.Idle)

    /** Current pairing progress. */
    val state: StateFlow<LinkPairingState> = _state.asStateFlow()

    private val command = AtomicReference<PairCommand?>(null)
    private var job: Job? = null

    /** Completed by [cancel], so a blocking connect doesn't hold the driver's cancel back. */
    @Volatile
    private var cancelRequested = CompletableDeferred<Unit>()

    /** Starts pairing with the bonded [device]; ignored while an attempt is running. */
    fun start(device: PairedBluetoothDevice) {
        if (job?.isActive == true) return
        command.set(null)
        cancelRequested = CompletableDeferred()
        _state.value = LinkPairingState.Connecting(device)
        job = scope.launch(ioDispatcher) { runPairing(device) }
    }

    /** The driver confirmed that both screens show the same code. */
    fun confirm() {
        if (_state.value is LinkPairingState.ShowCode) command.set(PairCommand.CONFIRM)
    }

    /** The driver cancelled the attempt. */
    fun cancel() {
        val state = _state.value
        if (state is LinkPairingState.Idle || state is LinkPairingState.Failed || state is LinkPairingState.Paired) return
        command.set(PairCommand.CANCEL)
        cancelRequested.complete(Unit)
    }

    /** Dismisses a [LinkPairingState.Failed] or [LinkPairingState.Paired] state back to [LinkPairingState.Idle]. */
    fun reset() {
        val state = _state.value
        if (state is LinkPairingState.Failed || state is LinkPairingState.Paired) _state.value = LinkPairingState.Idle
    }

    private enum class PairCommand { CONFIRM, CANCEL }

    private sealed interface PairOutcome {
        data class Completed(val phoneName: String) : PairOutcome
        data class Failed(val reason: LinkPairingFailureReason) : PairOutcome
    }

    private suspend fun runPairing(device: PairedBluetoothDevice) {
        var connection: LinkTransportConnection? = null
        var reader: ConnectionFrameReader? = null
        var adopted = false
        var locked = false
        try {
            if (!keyStore.isAvailable()) {
                trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "keystore")
                _state.value = LinkPairingState.Failed(LinkPairingFailureReason.KEY_STORE_UNAVAILABLE)
                return
            }
            if (!connectionManager.tryBeginPairing()) {
                _state.value = LinkPairingState.Failed(LinkPairingFailureReason.FAILED)
                return
            }
            locked = true
            val opened = openUnlessCancelled(device.address) ?: return
            connection = opened
            trace.record(OP_PAIR, LinkTraceDirection.LOCAL)
            // One reader owns the connection from pairing through the handshake (LNK-2).
            val activeReader = ConnectionFrameReader(opened, scope, ioDispatcher)
            reader = activeReader
            when (val outcome = runPairingLoop(device, opened, activeReader)) {
                is PairOutcome.Failed -> {
                    trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "pair_failed")
                    _state.value = LinkPairingState.Failed(outcome.reason)
                }
                is PairOutcome.Completed -> {
                    adopted = true
                    _state.value = LinkPairingState.Paired(outcome.phoneName)
                    connectionManager.completePairing(opened, activeReader)
                    // The handshake owns the reader now.
                    reader = null
                }
            }
        } finally {
            if (!adopted) {
                reader?.cancel()
                connection?.close()
            }
            if (locked) connectionManager.endPairing()
        }
    }

    /**
     * Connects to [address]. Returns null, with [state] set to the matching failure, when the
     * connect failed or the driver cancelled it. A connect can't be interrupted, so after a cancel
     * its socket is closed whenever it returns.
     */
    private suspend fun openUnlessCancelled(address: String): LinkTransportConnection? {
        val cancelled = cancelRequested
        val opening = scope.async(ioDispatcher) {
            try {
                connectionManager.openPairingConnection(address)
            } catch (e: IOException) {
                null
            }
        }
        val opened = select<LinkTransportConnection?> {
            cancelled.onAwait { null }
            opening.onAwait { it }
        }
        if (cancelled.isCompleted) {
            scope.launch(ioDispatcher) { opening.await()?.close() }
            trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "cancelled")
            _state.value = LinkPairingState.Failed(LinkPairingFailureReason.CANCELLED)
            return null
        }
        if (opened == null) {
            trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "connect_failed")
            _state.value = LinkPairingState.Failed(LinkPairingFailureReason.FAILED)
        }
        return opened
    }

    @Suppress("NestedBlockDepth") // one pass per poll: command, deadline, frame, outbound and result step
    private suspend fun runPairingLoop(
        device: PairedBluetoothDevice,
        connection: LinkTransportConnection,
        reader: ConnectionFrameReader,
    ): PairOutcome {
        val pairing = CarPairing(pairingStore.carId(), carName ?: DEFAULT_CAR_NAME)
        val writer = FrameWriter(connection.output)
        var outcome: PairOutcome? = null
        var inDecision = false
        var lastPeerName = ""
        pairing.start(monotonic.nowMs())
        while (outcome == null) {
            val now = monotonic.nowMs()
            var result: PairingResult? = null
            val pendingCommand = command.getAndSet(null)
            if (pendingCommand == PairCommand.CONFIRM) {
                result = confirmSafely(pairing)
            } else if (pendingCommand == PairCommand.CANCEL) {
                if (inDecision) {
                    result = rejectSafely(pairing)
                } else {
                    trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "cancelled")
                    outcome = PairOutcome.Failed(LinkPairingFailureReason.CANCELLED)
                }
            }
            if (result == null && outcome == null) {
                val due = pairing.nextDeadlineMs()
                if (due != null && now >= due) result = pairing.onDeadline(now)
            }
            if (result == null && outcome == null) {
                when (val item = reader.read(secure = false, timeoutMs = POLL_MS)) {
                    null -> Unit
                    is ConnectionFrameReader.Item.Frame -> result = pairing.onPlainFrame(item.body, monotonic.nowMs())
                    ConnectionFrameReader.Item.Eof, ConnectionFrameReader.Item.Error -> {
                        trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "transport")
                        outcome = PairOutcome.Failed(LinkPairingFailureReason.FAILED)
                    }
                }
            }
            if (outcome == null && !drainPlainOutbound({ pairing.pollOutbound() }, writer)) {
                trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "write_failed")
                outcome = PairOutcome.Failed(LinkPairingFailureReason.FAILED)
            }
            if (outcome == null && result != null) {
                when (result) {
                    is PairingResult.CodeReady -> {
                        inDecision = true
                        lastPeerName = result.peerName
                        _state.value = LinkPairingState.ShowCode(device.name, result.peerName, result.sasDisplayed)
                    }
                    is PairingResult.Completed -> {
                        outcome = storeCompleted(device, result.record, lastPeerName)
                    }
                    is PairingResult.Failed -> {
                        // Only a locally mapped reason name: the peer's raw reason text is
                        // unauthenticated and must never reach diagnostics (LP.12).
                        val code = when (result.failure.reason) {
                            PairingFailureReason.PEER_REFUSED -> TRACE_PEER_REFUSED
                            else -> result.failure.reason.name.lowercase(Locale.ROOT)
                        }
                        trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = code)
                        outcome = PairOutcome.Failed(mapFailure(result.failure.reason))
                    }
                }
            }
        }
        return outcome
    }

    /**
     * The driver confirmed the code: sends `pair_confirm`, and moves to
     * [LinkPairingState.WaitingForPhone] while the phone's confirmation is still outstanding
     * (LNK-13). Returns null on an illegal state or while waiting.
     */
    private fun confirmSafely(pairing: CarPairing): PairingResult? = try {
        val result = pairing.confirmByUser()
        if (result == null) _state.value = LinkPairingState.WaitingForPhone
        result
    } catch (e: IllegalStateException) {
        null
    }

    private fun rejectSafely(pairing: CarPairing): PairingResult? = try {
        pairing.rejectByUser()
    } catch (e: IllegalStateException) {
        null
    }

    private fun storeCompleted(
        device: PairedBluetoothDevice,
        record: PairingRecord,
        peerName: String,
    ): PairOutcome {
        val key = record.pairingKeyCopy()
        val phoneId = record.peerIdCopy()
        val stored = try {
            pairingStore.storePairing(key, phoneId, record.peerName, device.address)
        } finally {
            wipeBytes(key, phoneId)
            record.clear()
        }
        if (!stored) {
            trace.record(OP_PAIR, LinkTraceDirection.LOCAL, errorCode = "keystore")
            return PairOutcome.Failed(LinkPairingFailureReason.KEY_STORE_UNAVAILABLE)
        }
        val displayName = peerName.ifBlank { device.name.ifBlank { device.address } }
        return PairOutcome.Completed(displayName)
    }

    private fun mapFailure(reason: PairingFailureReason): LinkPairingFailureReason = when (reason) {
        PairingFailureReason.NOT_IN_PAIRING_MODE -> LinkPairingFailureReason.NOT_IN_PAIRING_MODE
        PairingFailureReason.VERSION -> LinkPairingFailureReason.VERSION
        PairingFailureReason.USER_REJECTED, PairingFailureReason.TIMEOUT -> LinkPairingFailureReason.CANCELLED
        PairingFailureReason.COMMIT_MISMATCH, PairingFailureReason.BAD_CONFIRM, PairingFailureReason.INVALID_KEY,
        PairingFailureReason.PROTOCOL_ERROR, PairingFailureReason.PEER_REFUSED -> LinkPairingFailureReason.FAILED
    }

    companion object {
        private const val OP_PAIR = "pair"
        private const val TRACE_PEER_REFUSED = "peer_refused"
        private const val POLL_MS = 25L
        private const val DEFAULT_CAR_NAME = "BYDMate"
    }
}
