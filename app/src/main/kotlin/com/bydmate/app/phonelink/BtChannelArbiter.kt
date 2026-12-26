package com.bydmate.app.phonelink

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Serializes Bluetooth RFCOMM channel setup between the phone link and PBAP on the head unit
 * (plan section 4.3.2).
 *
 * Rules:
 * - link setups wait for each other and for a PBAP connect in progress, at most
 *   [linkWaitForPbapMs] — `BluetoothSocket.connect()` is a blocking call the platform does not
 *   interrupt, so the bound keeps a stuck PBAP connect from wedging the link for the process
 *   lifetime (after the wait the link proceeds; the two services use different UUIDs on the
 *   phone);
 * - a PBAP connect waits while the link is connecting or waiting to connect, at most
 *   [pbapWaitForLinkMs], so repeated phonebook attempts cannot keep the link waiting;
 * - once channels are open they may coexist: a permit covers channel setup only, not the open
 *   channel;
 * - permits are counted per side, so the exclusion lasts until the last setup of that side
 *   finished; closing the same permit more than once has no further effect.
 *
 * Both acquire methods block the calling thread (PBAP setup runs on a blocking IO thread, the
 * link setup on an IO coroutine) and return a permit that must be closed when setup finished,
 * whether it succeeded or not.
 */
class BtChannelArbiter(
    private val pbapWaitForLinkMs: Long = PBAP_WAIT_FOR_LINK_MS,
    private val linkWaitForPbapMs: Long = LINK_WAIT_FOR_PBAP_MS,
    private val monotonicMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val lock = ReentrantLock()
    private val stateChanged = lock.newCondition()
    private var linkSetups = 0
    private var pbapSetups = 0
    private var waitingLinkSetups = 0

    /**
     * A permit for link channel setup; waits for a running link setup and for a PBAP connect,
     * at most [linkWaitForPbapMs].
     */
    fun acquireLinkSetup(): AutoCloseable {
        val deadline = monotonicMs() + linkWaitForPbapMs
        lock.withLock {
            waitingLinkSetups++
            try {
                while (linkSetups > 0 || pbapSetups > 0) {
                    val remaining = deadline - monotonicMs()
                    if (remaining <= 0L) break
                    stateChanged.await(remaining, TimeUnit.MILLISECONDS)
                }
                linkSetups++
            } finally {
                waitingLinkSetups--
                stateChanged.signalAll()
            }
        }
        return Permit { releaseLinkSetup() }
    }

    /**
     * A permit for PBAP channel setup; waits while the link is connecting or waiting to connect,
     * at most [pbapWaitForLinkMs].
     */
    fun acquirePbapSetup(): AutoCloseable {
        val deadline = monotonicMs() + pbapWaitForLinkMs
        lock.withLock {
            while (linkSetups > 0 || waitingLinkSetups > 0) {
                val remaining = deadline - monotonicMs()
                if (remaining <= 0L) break
                stateChanged.await(remaining, TimeUnit.MILLISECONDS)
            }
            pbapSetups++
        }
        return Permit { releasePbapSetup() }
    }

    private fun releaseLinkSetup() {
        lock.withLock {
            if (linkSetups > 0) linkSetups--
            stateChanged.signalAll()
        }
    }

    private fun releasePbapSetup() {
        lock.withLock {
            if (pbapSetups > 0) pbapSetups--
            stateChanged.signalAll()
        }
    }

    private class Permit(private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    companion object {
        /** How long a PBAP connect waits for a link connect to finish, in milliseconds (section 4.3.2). */
        const val PBAP_WAIT_FOR_LINK_MS = 10_000L

        /** How long a link connect waits for a PBAP connect to finish, in milliseconds. */
        const val LINK_WAIT_FOR_PBAP_MS = 30_000L

        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
