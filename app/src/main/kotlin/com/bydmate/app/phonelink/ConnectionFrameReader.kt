package com.bydmate.app.phonelink

import com.bydmate.app.phonelink.protocol.FrameReader
import com.bydmate.app.phonelink.protocol.FrameWriter
import com.bydmate.app.phonelink.protocol.LinkFrameException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/**
 * One-frame-at-a-time reader over a transport connection for the plain phase (pairing and
 * handshake).
 *
 * The reader only reads when [read] asks for the next frame, so the consumer can switch from
 * plain to secure framing (or hand the untouched stream to the session client) right after a
 * frame was delivered, without a pending read racing for the same bytes. Cancelling after a
 * delivered frame (no pending read) leaves the stream ready for the next phase. A reader that
 * still has a pending read after a timed-out [read] owns the next frame on the socket: hand it to
 * the next phase (pairing through handshake, LNK-2) instead of cancelling it, or close the
 * connection first.
 */
internal class ConnectionFrameReader(
    connection: LinkTransportConnection,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) {
    internal sealed interface Item {
        data class Frame(val body: ByteArray) : Item
        data object Eof : Item
        data object Error : Item
    }

    private val requests = Channel<Boolean>(Channel.UNLIMITED)
    private val items = Channel<Item>(Channel.UNLIMITED)
    private val reader = FrameReader(connection.input)
    private var readPending = false
    private val job: Job = scope.launch(ioDispatcher) {
        for (secure in requests) {
            val item = readOne(secure)
            items.trySend(item)
            if (item !is Item.Frame) break
        }
    }

    /**
     * Reads the next frame in plain or secure mode and waits up to [timeoutMs] for it.
     *
     * Returns null when the timeout passed before a frame arrived; the pending read stays
     * outstanding and the next call picks up its frame. A timeout that should end the phase must
     * close the connection (the pending read then finishes with [Item.Error]).
     *
     * `select` instead of `withTimeoutOrNull { receive() }`: a timeout at the moment of delivery
     * would drop the received frame there, and the caller would wait forever for a frame that was
     * already read (pairing stuck on "waiting for phone").
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun read(secure: Boolean, timeoutMs: Long): Item? {
        if (!readPending) {
            readPending = true
            requests.trySend(secure)
        }
        val item = select<Item?> {
            items.onReceive { it }
            onTimeout(timeoutMs) { null }
        }
        if (item != null) readPending = false
        return item
    }

    /**
     * Stops the reader. Call only when no [read] is pending or after closing the connection; a
     * blocked pending read keeps consuming socket bytes until the connection closes.
     */
    fun cancel() {
        job.cancel()
    }

    private suspend fun readOne(secure: Boolean): Item {
        return try {
            val body = if (secure) reader.readSecureFrame() else reader.readPlainFrame()
            if (body == null) Item.Eof else Item.Frame(body)
        } catch (@Suppress("SwallowedException") e: LinkFrameException) { // framing failure ends the phase as Item.Error
            Item.Error
        } catch (@Suppress("SwallowedException") e: IOException) { // transport failure ends the phase as Item.Error
            Item.Error
        }
    }
}

/**
 * Writes every plain body [poll] produces with [writer].
 *
 * Returns false when a write failed (the connection is unusable then).
 */
internal fun drainPlainOutbound(poll: () -> ByteArray?, writer: FrameWriter): Boolean {
    while (true) {
        val body = poll() ?: return true
        try {
            writer.writePlainFrame(body)
        } catch (@Suppress("SwallowedException") e: LinkFrameException) { // false tells the caller the connection is unusable
            return false
        }
    }
}
