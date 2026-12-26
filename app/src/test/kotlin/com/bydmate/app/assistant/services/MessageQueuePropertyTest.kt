package com.bydmate.app.assistant.services

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariants of [MessageQueue] over long seeded sequences of valid and late events, and under threads. */
class MessageQueuePropertyTest {

    @Test
    fun `a step is only ever for the floor chat and a delivered step is not replaced by messages`() {
        val violations = mutableListOf<String>()
        forEachSeed { seed ->
            var delivered: QueueStep? = null
            var previous: QueueSnapshot? = null
            Simulation(seed).run { event, snapshot ->
                val step = snapshot.step
                if (step != null && step.chatKey != snapshot.floorChatKey) {
                    violations += "seed $seed: step $step with floor ${snapshot.floorChatKey}"
                }
                if (event is QueueEvent.MessageArrived && delivered != null && step != delivered) {
                    violations += "seed $seed: $event replaced delivered $delivered by $step"
                }
                delivered = when {
                    event is QueueEvent.StepDelivered && event.token == previous?.step?.token -> step
                    step?.token != delivered?.token -> null
                    else -> delivered
                }
                previous = snapshot
            }
        }
        assertNoViolations(violations)
    }

    // Every arrived message ends up read, offered, removed, dismissed, cleared, part of a refused
    // or released step, or still waiting; a stalled read-out keeps the messages that joined it.
    @Test
    fun `no arrived message is lost`() {
        val violations = mutableListOf<String>()
        forEachSeed { seed ->
            val ledger = Ledger()
            val simulation = Simulation(seed)
            simulation.run(ledger::record)
            simulation.cooperativeDrain(ledger::record)
            if (ledger.owed.values.any { it.isNotEmpty() }) {
                violations += "seed $seed: floor empty but never presented ${ledger.owed.filterValues { it.isNotEmpty() }}"
            }
        }
        assertNoViolations(violations)
    }

    @Test
    fun `no message is lost when no step ever stalls`() {
        val violations = mutableListOf<String>()
        forEachSeed { seed ->
            val ledger = Ledger()
            val simulation = Simulation(seed, withClock = false)
            simulation.run(ledger::record)
            simulation.cooperativeDrain(ledger::record)
            val lost = ledger.owed.filterValues { it.isNotEmpty() }
            if (lost.isNotEmpty()) violations += "seed $seed: never presented $lost"
        }
        assertNoViolations(violations)
    }

    // A continue question cut off for another chat is only postponed: the chat's next step is not
    // its reply question, and it has one unless its chat was removed or the driver turned to it.
    @Test
    fun `a postponed continue question comes back`() {
        val violations = mutableListOf<String>()
        var postponements = 0
        forEachSeed { seed ->
            val questions = PostponedQuestions()
            val simulation = Simulation(seed)
            simulation.run(questions::record)
            simulation.cooperativeDrain(questions::record)
            postponements += questions.count
            violations += questions.violations().map { "seed $seed: $it" }
        }
        assertTrue("no continue question was postponed", postponements > 0)
        assertNoViolations(violations)
    }

    @Test
    fun `waiting chats get the floor in the order of their first waiting message`() {
        val violations = mutableListOf<String>()
        forEachSeed { seed ->
            val order = mutableListOf<String>()
            var floor: String? = null
            Simulation(seed, withRequests = false).run { event, snapshot ->
                when (event) {
                    is QueueEvent.MessageArrived ->
                        if (event.chatKey != floor && event.chatKey !in order) order += event.chatKey
                    is QueueEvent.MessagesRemoved -> if (event.chatKey != floor) order -= event.chatKey
                    is QueueEvent.DismissTapped -> order -= event.chatKey
                    is QueueEvent.ContentCleared -> order.clear()
                    else -> Unit
                }
                val next = snapshot.floorChatKey
                if (next != null && next != floor) {
                    if (order.firstOrNull() != next) violations += "seed $seed: $next took the floor, queue $order"
                    order -= next
                }
                floor = next
            }
        }
        assertNoViolations(violations)
    }

    @Test
    fun `idle and clock events alone always empty the floor`() {
        forEachSeed { seed ->
            val simulation = Simulation(seed)
            simulation.run { _, _ -> }
            var snapshot = simulation.send(QueueEvent.AssistantIdle(simulation.tick()))
            var rounds = 0
            while (snapshot.floorChatKey != null && rounds++ < MAX_DRAIN_ROUNDS) {
                simulation.now = snapshot.nextDueAtMs ?: simulation.tick()
                snapshot = simulation.send(QueueEvent.ClockAdvanced(simulation.now))
                if (snapshot.floorChatKey != null) {
                    snapshot = simulation.send(QueueEvent.AssistantIdle(simulation.tick()))
                }
            }
            assertNull("seed $seed locked up at $snapshot", snapshot.floorChatKey)
            assertNull("seed $seed", snapshot.step)
        }
    }

    @Test
    fun `late outcomes of replaced or ended steps change nothing, now or later`() {
        forEachSeed { seed ->
            val simulation = Simulation(seed)
            var previous: QueueSnapshot? = null
            val clean = mutableListOf<Pair<QueueEvent, QueueSnapshot>>()
            var staleCount = 0
            simulation.run { event, snapshot ->
                if (simulation.lastWasStale) {
                    staleCount++
                    assertEquals("seed $seed $event", previous?.view(), snapshot.view())
                    assertTrue("seed $seed $event", snapshot.effects.isEmpty())
                } else {
                    clean += event to snapshot
                }
                previous = snapshot
            }
            assertTrue("seed $seed produced no late events", staleCount > 0)
            val replay = MessageQueue()
            for ((event, expected) in clean) {
                val actual = replay.handle(event)
                assertEquals("seed $seed after $event", expected.view(), actual.view())
                assertEquals("seed $seed after $event", expected.effects, actual.effects)
            }
        }
    }

    @Test
    fun `the same events give the same results`() {
        forEachSeed { seed ->
            val log = mutableListOf<Pair<QueueEvent, QueueSnapshot>>()
            Simulation(seed).run { event, snapshot -> log += event to snapshot }
            val replay = MessageQueue()
            for ((event, expected) in log) assertEquals("seed $seed", expected, replay.handle(event))
        }
    }

    @Test(timeout = 60_000)
    fun `concurrent callers get unique revisions and every message is read exactly once`() {
        val queue = MessageQueue()
        queue.handle(QueueEvent.PolicyChanged(0, readsAutomatically = true, asksAloud = true, isQuiet = false))
        val revisions = Collections.synchronizedList(mutableListOf<Long>())
        val reads = ConcurrentHashMap<Long, List<String>>()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(THREADS)

        fun send(event: QueueEvent): QueueSnapshot = queue.handle(event).also { revisions += it.revision }

        fun serve(snapshot: QueueSnapshot) {
            val step = snapshot.step as? QueueStep.Read ?: return
            val delivered = send(QueueEvent.StepDelivered(1, step.token))
            if (delivered.step?.token != step.token) return
            reads[step.token] = step.messageKeys
            send(QueueEvent.ReadFinished(1, step.token, hasLeftover = false))
        }

        val tasks = (0 until THREADS).map { thread ->
            pool.submit {
                start.await()
                repeat(MESSAGES_PER_THREAD) { index ->
                    val chat = "c${(thread + index) % 5}"
                    serve(send(QueueEvent.MessageArrived(1, chat, "t$thread-$index", canReply = false)))
                    serve(send(QueueEvent.AssistantIdle(1)))
                }
            }
        }
        start.countDown()
        try {
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        var snapshot = send(QueueEvent.AssistantIdle(2))
        var rounds = 0
        while (snapshot.step != null && rounds++ < THREADS * MESSAGES_PER_THREAD) {
            serve(snapshot)
            snapshot = send(QueueEvent.AssistantIdle(2))
        }

        assertNull(snapshot.floorChatKey)
        assertEquals(revisions.size, revisions.toSet().size)
        val all = reads.values.flatten()
        assertEquals(THREADS * MESSAGES_PER_THREAD, all.size)
        assertEquals(THREADS * MESSAGES_PER_THREAD, all.toSet().size)
    }

    private fun QueueSnapshot.view() = Triple(floorChatKey, step, nextDueAtMs)

    private fun forEachSeed(body: (Long) -> Unit) = (1L..SEEDS).forEach(body)

    private fun assertNoViolations(violations: List<String>) = assertTrue(
        "${violations.size} violations, first: ${violations.take(3)}",
        violations.isEmpty(),
    )

    private companion object {
        const val SEEDS = 300L
        const val MAX_DRAIN_ROUNDS = 100
        const val THREADS = 8
        const val MESSAGES_PER_THREAD = 250
    }
}
