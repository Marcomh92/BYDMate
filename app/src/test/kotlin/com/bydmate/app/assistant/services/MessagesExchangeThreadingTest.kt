package com.bydmate.app.assistant.services

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Takes over the former D3 cases: the queue submits to the initiative engine while it holds its
 * own lock. With the real engine that is safe, because the engine never calls an owner with its
 * lock held. Each case forces the worst ordering with real threads: a second thread is blocked on
 * the queue's lock while the first one is inside the engine.
 */
class MessagesExchangeThreadingTest : MessagesServiceHarness() {

    private val failures = CopyOnWriteArrayList<Throwable>()

    private fun thread(name: String, block: () -> Unit): Thread = Thread(block, name).apply {
        isDaemon = true
        setUncaughtExceptionHandler { _, error -> failures += error }
    }

    /** Waits until [other] waits for a monitor or has ended; false on time-out. */
    private fun awaitBlockedOrDone(other: Thread): Boolean {
        val deadline = System.nanoTime() + LIMIT_NS
        while (other.state != Thread.State.BLOCKED && other.state != Thread.State.TERMINATED) {
            if (System.nanoTime() > deadline) return false
            Thread.yield()
        }
        return true
    }

    private fun assertEnded(vararg threads: Thread) {
        threads.forEach { it.join(JOIN_MS) }
        assertTrue("deadlock: ${threads.map { "${it.name}=${it.state}" }}", threads.none { it.isAlive })
        assertTrue("$failures", failures.isEmpty())
    }

    @Test
    fun `D3 a content clear while a step is being submitted does not deadlock and cancels it`() {
        settings.setMessagesAutoRead(true)
        sessionOpen = true
        var clearing: Thread? = null
        var textsWhileBlocked: Thread? = null
        val submitting = thread("submit") { post(thread(messages = listOf(msg("Lees mij voor")))) }
        onEngineClock = {
            if (Thread.currentThread() === submitting && clearing == null) {
                val clear = thread("clear") { service.clearLinkContent() }
                clearing = clear
                clear.start()
                assertTrue(awaitBlockedOrDone(clear))
                // The clear waits for the queue without holding the inbox.
                val reader = thread("read") { service.unread(wallNow) }
                textsWhileBlocked = reader
                reader.start()
                reader.join(JOIN_MS)
                assertFalse("the inbox lock is held across the wait", reader.isAlive)
            }
        }

        submitting.start()
        submitting.join(JOIN_MS)

        assertEnded(submitting, checkNotNull(clearing), checkNotNull(textsWhileBlocked))
        assertEquals(emptyList<String>(), pendingIds())
        assertTrue(listed().isEmpty())
    }

    @Test
    fun `D3 an engine tick that revalidates a replaced step while the next is submitted does not deadlock`() {
        settings.setMessagesAutoRead(true)
        sessionOpen = true
        post(thread(messages = listOf(msg("Een"))))
        assertEquals(1, pendingIds().size)

        val sampling = AtomicBoolean(false)
        val release = AtomicBoolean(false)
        val samples = AtomicInteger()
        val ticking = thread("tick") { tick() }
        onHoldInputs = {
            // The first sample is the hold observer's; at the second the tick has copied the queue.
            if (Thread.currentThread() === ticking && samples.incrementAndGet() == 2) {
                sampling.set(true)
                while (!release.get()) Thread.yield()
            }
        }
        val submitting = thread("submit") {
            check(postedFlow.tryEmit(thread(messages = listOf(msg("Twee", tsMs = BASE_MS - 1_000L)))))
        }
        onEngineClock = {
            if (Thread.currentThread() === submitting && !release.get()) {
                // Now let the tick ask the replaced step's owner while this thread submits.
                release.set(true)
                awaitBlockedOrDone(ticking)
            }
        }

        ticking.start()
        val deadline = System.nanoTime() + LIMIT_NS
        while (!sampling.get() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(sampling.get())
        submitting.start()

        assertEnded(submitting, ticking)
        assertTrue("the submit ran on its own thread", release.get())
        assertEquals("only the newest step stays pending", 1, pendingIds().size)
    }

    @Test
    fun `posting ticking clearing and reading from several threads never deadlocks`() {
        settings.setMessagesAutoRead(true)
        sessionOpen = true
        val workers = listOf(
            thread("post") {
                repeat(ROUNDS) { round ->
                    postedFlow.tryEmit(
                        thread(threadId = "th${round % 3}", messages = listOf(msg("m$round", tsMs = BASE_MS - ROUNDS + round))),
                    )
                }
            },
            thread("tick") { repeat(ROUNDS) { tick() } },
            thread("clear") { repeat(ROUNDS / 10) { service.clearLinkContent() } },
            thread("tools") {
                repeat(ROUNDS) {
                    service.unread(wallNow)
                    listed().firstOrNull()?.let { chat -> service.dismiss(chat.ref) }
                }
            },
        )

        workers.forEach { it.start() }

        assertEnded(*workers.toTypedArray())
    }

    private companion object {
        const val JOIN_MS = 10_000L
        const val LIMIT_NS = 5_000_000_000L
        const val ROUNDS = 200
    }
}
