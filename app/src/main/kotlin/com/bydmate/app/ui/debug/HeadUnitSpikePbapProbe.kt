package com.bydmate.app.ui.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import com.bydmate.app.agent.contacts.PbapObexClient
import com.bydmate.app.agent.contacts.PbapVCardParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

/**
 * Checks 8 and 11: raw PBAP call-history pulls and an RFCOMM coexistence probe.
 *
 * Only the existing [PbapObexClient] packet builders and [PbapObexClient.parseHeaders] are used:
 * the production `fetchPhonebook` hard-codes `telecom/pb.vcf`, and P12-U2 adds a path parameter
 * later, so this probe drives CONNECT -> GET(path) -> continuation GETs -> DISCONNECT itself with
 * the client's public packet methods and never touches `agent/contacts/`.
 *
 * Results carry counts, property names, raw `X-IRMC-CALL-DATETIME` values and flags only —
 * never contact names or phone numbers.
 */
@Suppress("TooManyFunctions") // one cohesive OBEX probe: pull, coexistence and their socket helpers
internal object HeadUnitSpikePbapProbe {

    const val PATH_MCH = "telecom/mch.vcf"
    const val PATH_ICH = "telecom/ich.vcf"
    const val PATH_OCH = "telecom/och.vcf"
    val CALL_HISTORY_PATHS = listOf(PATH_MCH, PATH_ICH, PATH_OCH)

    private const val PER_PATH_TIMEOUT_MS = 8_000L
    private const val COEXISTENCE_TIMEOUT_MS = 12_000L

    /** Pulls [PATH_MCH], [PATH_ICH] and [PATH_OCH] in order, one RFCOMM connection per path. */
    suspend fun pullCallHistory(
        device: BluetoothDevice,
        timeoutMs: Long = PER_PATH_TIMEOUT_MS,
    ): List<SpikePbapReport> = CALL_HISTORY_PATHS.map { path -> pullOnePath(device, path, timeoutMs) }

    /**
     * Opens a second RFCOMM channel while the first one is open and pulls on both, reporting
     * whether the two channels coexist. The real link channel needs a contract v1.0 phone app
     * (P9-U3), so without one this check moves to G6.
     */
    suspend fun coexistence(
        device: BluetoothDevice,
        timeoutMs: Long = COEXISTENCE_TIMEOUT_MS,
    ): SpikeRfcommReport {
        val started = SystemClock.elapsedRealtime()
        val holder = SocketHolder()
        val result = runBlockingWithTimeout(holder, timeoutMs) { blockingCoexistence(device, holder) }
        return result ?: SpikeRfcommReport(
            aConnected = false,
            bConnected = false,
            aPullOk = false,
            bPullOk = false,
            elapsedMs = elapsed(started),
            error = "timeout ${timeoutMs}ms",
        )
    }

    private suspend fun pullOnePath(device: BluetoothDevice, path: String, timeoutMs: Long): SpikePbapReport {
        val started = SystemClock.elapsedRealtime()
        val holder = SocketHolder()
        val result = runBlockingWithTimeout(holder, timeoutMs) { blockingPullPath(device, path, holder) }
        return result ?: SpikePbapReport(path = path, ok = false, elapsedMs = elapsed(started), error = "timeout ${timeoutMs}ms")
    }

    /**
     * Runs the blocking [block] on the IO dispatcher under [timeoutMs]. The blocking job stays a
     * child of this call: on timeout the tracked sockets are closed to unblock it and the job is
     * cancelled, so the call cannot return while a probe socket is still owned by nobody.
     */
    private suspend fun <T> runBlockingWithTimeout(
        holder: SocketHolder,
        timeoutMs: Long,
        block: () -> T,
    ): T? = coroutineScope {
        val exchange = async(Dispatchers.IO) { block() }
        try {
            withTimeoutOrNull(timeoutMs) { exchange.await() }
        } finally {
            if (!exchange.isCompleted) {
                // Closing the sockets unblocks connect()/read(): a BluetoothSocket read ignores
                // coroutine cancellation, so the close has to happen before cancel().
                holder.closeAll()
                exchange.cancel()
            }
        }
    }

    @SuppressLint("MissingPermission") // BLUETOOTH is declared; targetSdk 29 legacy permission covers RFCOMM
    private fun blockingPullPath(device: BluetoothDevice, path: String, holder: SocketHolder): SpikePbapReport {
        val started = SystemClock.elapsedRealtime()
        var lastError = "no RFCOMM socket"
        for (uuid in PbapObexClient.SERVICE_UUIDS) {
            if (holder.aborted) return SpikePbapReport(path, ok = false, elapsedMs = elapsed(started), error = "aborted")
            val socket = openSocket(device, uuid, holder) ?: continue
            try {
                socket.connect()
                val outcome = socket.use { active ->
                    ObexCallHistorySession(active.inputStream, active.outputStream).pull(path)
                }
                return when (outcome) {
                    is ObexBodyOutcome.Ok -> CallHistoryVCardAnalyzer.analyze(path, outcome.bytes, started)
                    is ObexBodyOutcome.Error ->
                        SpikePbapReport(path, ok = false, elapsedMs = elapsed(started), error = outcome.detail)
                }
            } catch (error: IOException) {
                lastError = "${error.javaClass.simpleName}: ${error.message}"
            } catch (error: SecurityException) {
                lastError = "${error.javaClass.simpleName}: ${error.message}"
            } finally {
                holder.untrack(socket)
                runCatching { socket.close() }
            }
        }
        return SpikePbapReport(path, ok = false, elapsedMs = elapsed(started), error = lastError)
    }

    private fun blockingCoexistence(device: BluetoothDevice, holder: SocketHolder): SpikeRfcommReport {
        val started = SystemClock.elapsedRealtime()
        val socketA = connectFirst(device, holder)
            ?: return SpikeRfcommReport(false, false, false, false, elapsed(started), "channel A connect failed")
        var socketB: BluetoothSocket? = null
        try {
            val sessionA = ObexCallHistorySession(socketA.inputStream, socketA.outputStream)
            val connectionA = when (val outcome = sessionA.connect()) {
                is ObexConnectOutcome.Ok -> outcome.connection
                is ObexConnectOutcome.Rejected -> return SpikeRfcommReport(
                    true, false, false, false, elapsed(started), "channel A PBAP CONNECT ${outcome.detail}",
                )
            }
            val connectedB = connectSecond(device, holder)
                ?: return SpikeRfcommReport(true, false, false, false, elapsed(started), "channel B connect failed while A is open")
            socketB = connectedB
            val sessionB = ObexCallHistorySession(connectedB.inputStream, connectedB.outputStream)
            val connectionB = when (val outcome = sessionB.connect()) {
                is ObexConnectOutcome.Ok -> outcome.connection
                is ObexConnectOutcome.Rejected -> return SpikeRfcommReport(
                    true, true, false, false, elapsed(started), "channel B PBAP CONNECT ${outcome.detail}",
                )
            }
            val outcomeA = sessionA.getPath(connectionA, PATH_MCH)
            val outcomeB = sessionB.getPath(connectionB, PATH_ICH)
            sessionA.disconnect(connectionA)
            sessionB.disconnect(connectionB)
            val errors = listOfNotNull(
                (outcomeA as? ObexBodyOutcome.Error)?.detail?.let { "a: $it" },
                (outcomeB as? ObexBodyOutcome.Error)?.detail?.let { "b: $it" },
            ).joinToString("; ").ifEmpty { null }
            return SpikeRfcommReport(
                aConnected = true,
                bConnected = true,
                aPullOk = outcomeA is ObexBodyOutcome.Ok,
                bPullOk = outcomeB is ObexBodyOutcome.Ok,
                elapsedMs = elapsed(started),
                error = errors,
            )
        } catch (error: IOException) {
            return SpikeRfcommReport(
                true, socketB != null, false, false, elapsed(started),
                "${error.javaClass.simpleName}: ${error.message}",
            )
        } catch (_: SecurityException) {
            return SpikeRfcommReport(true, socketB != null, false, false, elapsed(started), "SecurityException")
        } finally {
            holder.untrack(socketB)
            runCatching { socketB?.close() }
            holder.untrack(socketA)
            runCatching { socketA.close() }
        }
    }

    private fun connectFirst(device: BluetoothDevice, holder: SocketHolder): BluetoothSocket? =
        PbapObexClient.SERVICE_UUIDS.firstNotNullOfOrNull { uuid ->
            if (holder.aborted) null else connectChannel(device, uuid, holder)
        }

    /** Channel B tries the profile UUID first so it does not reuse channel A's service record. */
    private fun connectSecond(device: BluetoothDevice, holder: SocketHolder): BluetoothSocket? =
        PbapObexClient.SERVICE_UUIDS.reversed().firstNotNullOfOrNull { uuid ->
            if (holder.aborted) null else connectChannel(device, uuid, holder)
        }

    @SuppressLint("MissingPermission") // BLUETOOTH is declared; targetSdk 29 legacy permission covers RFCOMM
    private fun openSocket(device: BluetoothDevice, uuid: UUID, holder: SocketHolder): BluetoothSocket? {
        if (holder.aborted) return null
        val socket = runCatching { device.createRfcommSocketToServiceRecord(uuid) }.getOrNull() ?: return null
        if (!holder.track(socket)) {
            // The timeout closed the holder while this socket was being created: never leave it open.
            runCatching { socket.close() }
            return null
        }
        return socket
    }

    @SuppressLint("MissingPermission") // BLUETOOTH is declared; targetSdk 29 legacy permission covers RFCOMM
    private fun connectChannel(device: BluetoothDevice, uuid: UUID, holder: SocketHolder): BluetoothSocket? {
        val socket = openSocket(device, uuid, holder) ?: return null
        return try {
            socket.connect()
            socket
        } catch (_: IOException) {
            holder.untrack(socket)
            runCatching { socket.close() }
            null
        } catch (_: SecurityException) {
            holder.untrack(socket)
            runCatching { socket.close() }
            null
        }
    }

    private fun elapsed(started: Long): Long = SystemClock.elapsedRealtime() - started

    /**
     * Tracks every open socket so a timeout can close them and unblock the capture thread.
     * [track] and [closeAll] share one lock: once [closeAll] ran, a late socket is rejected and
     * closed by [openSocket] instead of being added to a cleared list.
     */
    private class SocketHolder {
        private val lock = Any()
        private val sockets = mutableListOf<BluetoothSocket>()

        @Volatile
        var aborted: Boolean = false
            private set

        /** Registers [socket]; returns false when the holder was already closed. */
        fun track(socket: BluetoothSocket): Boolean = synchronized(lock) {
            if (aborted) {
                false
            } else {
                sockets += socket
                true
            }
        }

        fun untrack(socket: BluetoothSocket?) {
            if (socket == null) return
            synchronized(lock) { sockets.remove(socket) }
        }

        fun closeAll() {
            val toClose: List<BluetoothSocket>
            synchronized(lock) {
                aborted = true
                toClose = sockets.toList()
                sockets.clear()
            }
            toClose.forEach { socket -> runCatching { socket.close() } }
        }
    }
}

/** One PBAP connection's OBEX exchange, built from [PbapObexClient]'s public packet methods. */
internal class ObexCallHistorySession(
    private val input: InputStream,
    private val output: OutputStream,
) {
    private val client = PbapObexClient()

    /** Sends CONNECT and returns the connection or the rejection detail with the wire code. */
    fun connect(): ObexConnectOutcome {
        output.write(client.connectPacket())
        output.flush()
        val response = readPacket() ?: return ObexConnectOutcome.Rejected("no CONNECT response")
        if (response.code != PbapObexClient.RESPONSE_SUCCESS) {
            return ObexConnectOutcome.Rejected("code ${hex(response.code)}")
        }
        val headers = PbapObexClient.parseHeaders(response.body, CONNECT_FIXED_HEADER_LENGTH)
        val id = headers.firstOrNull { it.id == PbapObexClient.CONNECTION_ID_HEADER }?.value?.let { readInt32(it) }
        return ObexConnectOutcome.Ok(ObexConnection(id))
    }

    /**
     * Sends GET for [path] on [connection] and reads continuation frames until the body ends.
     *
     * @param type OBEX type header value; the phone's response code is part of an error detail.
     */
    fun getPath(connection: ObexConnection, path: String, type: String = PbapObexClient.PBAP_TYPE): ObexBodyOutcome {
        output.write(client.getPacket(connection.id, path = path, type = type))
        output.flush()
        return readBody(connection, path, type)
    }

    /** Sends a directed DISCONNECT; failures are ignored because the socket closes next. */
    fun disconnect(connection: ObexConnection) {
        runCatching {
            output.write(client.disconnectPacket(connection.id))
            output.flush()
        }
    }

    /** CONNECT -> GET [path] -> DISCONNECT in one exchange. */
    fun pull(path: String, type: String = PbapObexClient.PBAP_TYPE): ObexBodyOutcome {
        val connection = when (val outcome = connect()) {
            is ObexConnectOutcome.Ok -> outcome.connection
            is ObexConnectOutcome.Rejected -> return ObexBodyOutcome.Error("CONNECT ${outcome.detail}")
        }
        return try {
            getPath(connection, path, type)
        } finally {
            disconnect(connection)
        }
    }

    private fun readBody(connection: ObexConnection, path: String, type: String): ObexBodyOutcome {
        val collected = ByteArrayOutputStream()
        var rounds = 0
        while (rounds++ < MAX_GET_ROUNDS) {
            val response = readPacket() ?: return ObexBodyOutcome.Error("no GET response for $path")
            val headers = runCatching { PbapObexClient.parseHeaders(response.body, 0) }.getOrElse { error ->
                return ObexBodyOutcome.Error("malformed headers: ${error.javaClass.simpleName}")
            }
            for (header in headers) {
                if (header.id == PbapObexClient.BODY_HEADER || header.id == PbapObexClient.END_OF_BODY_HEADER) {
                    collected.write(header.value)
                }
            }
            if (collected.size() > MAX_BODY_BYTES) return ObexBodyOutcome.Error("body over $MAX_BODY_BYTES bytes")
            when (response.code) {
                PbapObexClient.RESPONSE_SUCCESS -> return ObexBodyOutcome.Ok(collected.toByteArray())
                PbapObexClient.RESPONSE_CONTINUE -> {
                    output.write(client.continuationGetPacket(connection.id))
                    output.flush()
                }
                else -> {
                    runCatching { output.write(client.abortPacket(connection.id)); output.flush() }
                    return ObexBodyOutcome.Error("GET ${hex(response.code)} for $path type=$type")
                }
            }
        }
        return ObexBodyOutcome.Error("continuation rounds over $MAX_GET_ROUNDS")
    }

    private fun readPacket(): ObexPacket? {
        val head = readExactly(3) ?: return null
        val length = ((head[1].toInt() and 0xFF) shl 8) or (head[2].toInt() and 0xFF)
        if (length < 3) throw IOException("invalid OBEX frame length")
        val body = readExactly(length - 3) ?: throw IOException("short OBEX frame")
        return ObexPacket(head[0].toInt() and 0xFF, body)
    }

    private fun readExactly(count: Int): ByteArray? {
        if (count == 0) return ByteArray(0)
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) {
                if (offset == 0) return null
                throw IOException("short OBEX frame")
            }
            offset += read
        }
        return buffer
    }

    private fun readInt32(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

    private fun hex(code: Int): String = String.format(Locale.US, "0x%02X", code)

    private data class ObexPacket(val code: Int, val body: ByteArray)

    private companion object {
        const val CONNECT_FIXED_HEADER_LENGTH = 4
        const val MAX_BODY_BYTES = 4 * 1024 * 1024
        const val MAX_GET_ROUNDS = 2_000
    }
}

/** Connection handle of an OBEX session; the id is null when the server sent no connection id. */
internal data class ObexConnection(val id: Int?)

/** Outcome of the OBEX CONNECT handshake: the connection or the rejection detail with the wire code. */
internal sealed interface ObexConnectOutcome {
    data class Ok(val connection: ObexConnection) : ObexConnectOutcome
    data class Rejected(val detail: String) : ObexConnectOutcome
}

/** Outcome of one OBEX GET: the phonebook bytes or an error detail with the wire code. */
internal sealed interface ObexBodyOutcome {
    data class Ok(val bytes: ByteArray) : ObexBodyOutcome
    data class Error(val detail: String) : ObexBodyOutcome
}

/** Reads the call-history fields of check 8 out of one call-history body (`telecom/mch.vcf`, `ich.vcf` or `och.vcf`). */
internal object CallHistoryVCardAnalyzer {

    private const val MAX_REPORTED_DATETIMES = 5
    private const val MAX_REPORTED_PROPERTIES = 8

    /** Summarizes [bytes]; reports counts, property names, timestamps and flags only. */
    fun analyze(path: String, bytes: ByteArray, started: Long): SpikePbapReport {
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val cards = splitCards(lines)
        val firstProperties = cards.firstOrNull()?.mapNotNull { line -> propertyName(line) }?.distinct().orEmpty()
        val firstHasTel = firstProperties.any { it == "TEL" }
        val firstHasCall = firstProperties.any { it.startsWith("X-IRMC") }
        val callScan = scanCallLines(lines)
        val parsed = runCatching { PbapVCardParser.parseBytes(bytes, skipFirstOwner = false).size }.getOrElse { -1 }
        return SpikePbapReport(
            path = path,
            ok = true,
            bytes = bytes.size,
            cards = cards.size,
            parsedContacts = parsed,
            firstCardLooksLikeOwner = if (cards.isEmpty()) null else !firstHasTel && !firstHasCall,
            firstCardProperties = firstProperties.take(MAX_REPORTED_PROPERTIES),
            missedCount = callScan.missed,
            callDateTimes = callScan.datetimes,
            irmcProperties = callScan.irmcProperties,
            elapsedMs = SystemClock.elapsedRealtime() - started,
        )
    }

    private fun splitCards(lines: List<String>): List<List<String>> {
        val cards = ArrayList<List<String>>()
        var current: MutableList<String>? = null
        for (line in lines) {
            when (line.trim().uppercase(Locale.ROOT)) {
                "BEGIN:VCARD" -> current = ArrayList()
                "END:VCARD" -> {
                    current?.let { cards += it }
                    current = null
                }
                else -> current?.add(line)
            }
        }
        return cards
    }

    private fun scanCallLines(lines: List<String>): CallScan {
        val datetimes = ArrayList<String>()
        val irmc = LinkedHashSet<String>()
        var missed = 0
        for (line in lines) {
            val name = propertyName(line)
            val colon = line.indexOf(':')
            if (name == null || colon <= 0) continue
            if (name.startsWith("X-IRMC")) irmc += name
            if (name == "X-IRMC-CALL-DATETIME" && datetimes.size < MAX_REPORTED_DATETIMES) {
                datetimes += line.substring(colon + 1).trim()
            }
            if (line.substring(0, colon).uppercase(Locale.ROOT).contains("MISSED")) missed++
        }
        return CallScan(missed, datetimes, irmc.take(MAX_REPORTED_PROPERTIES).toList())
    }

    /** Property name before `;`/`:` on a non-folded line, or null for folded/blank lines. */
    private fun propertyName(line: String): String? {
        if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') return null
        val end = line.indexOfFirst { it == ';' || it == ':' }
        if (end <= 0) return null
        return line.substring(0, end).trim().uppercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }

    private data class CallScan(
        val missed: Int,
        val datetimes: List<String>,
        val irmcProperties: List<String>,
    )
}
