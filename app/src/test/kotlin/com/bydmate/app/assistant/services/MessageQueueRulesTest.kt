package com.bydmate.app.assistant.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rules Q-1 to Q-13 of `plans/assistant-message-queue-and-media-plan.md`, one angle per test.
 * Expected values come from the rules and their approved interpretations, never from the code.
 */
class MessageQueueRulesTest {

    private val d = QueueDriver()

    // ---- Q-1: one floor chat ----------------------------------------------------------------

    @Test
    fun `Q1 message of another chat leaves the pending and the delivered step untouched`() {
        d.auto()
        d.arrive("A", "a1")
        val pending = d.step
        d.arrive("B", "b1")
        assertEquals(pending, d.step)
        d.deliver()
        d.arrive("B", "b2")
        assertEquals(pending, d.step)
        assertEquals("A", d.floor)
    }

    @Test
    fun `Q1 next chat starts only when the assistant is idle again after the exchange`() {
        d.auto()
        d.arrive("A", "a1", canReply = false)
        d.arrive("B", "b1")
        d.busy()
        d.deliver()
        d.finish()
        assertEquals("A", d.floor)
        assertNull(d.step)
        d.idle()
        assertEquals("B", d.read().chatKey)
    }

    // ---- Q-2: busy --------------------------------------------------------------------------

    @Test
    fun `Q2 no timeout runs while busy and the waiting step survives a long unrelated turn`() {
        d.auto()
        d.busy()
        d.arrive("A", "a1")
        val pending = d.step
        assertNull(d.last.nextDueAtMs)
        d.clock(3_600_000)
        assertEquals(pending, d.step)
    }

    // ---- Q-3: new message of the floor chat -------------------------------------------------

    @Test
    fun `Q3 message during READ with text left over follows the continue question and its rest`() {
        d.auto()
        d.arrive("A", "a1")
        d.arrive("B", "b1")
        d.deliver()
        d.arrive("A", "a2")
        d.finish(leftover = true)
        val question = d.step as QueueStep.AskContinue
        d.deliver()
        d.send { QueueEvent.Answered(it, question.token, isYes = true) }
        assertEquals("the rest comes first", emptyList<String>(), d.read().messageKeys)
        d.deliver()
        d.finish()
        assertEquals("A", d.read().chatKey)
        assertEquals(listOf("a2"), d.read().messageKeys)
        d.deliver()
        d.finish()
        assertTrue(d.step is QueueStep.AskReply)
        assertEquals("A", d.floor)
    }

    @Test
    fun `Q3 message during delivered REPLY and dictation waits then is read before another chat`() {
        d.auto()
        d.readThrough("A", "a1")
        d.arrive("B", "b1")
        val reply = d.step as QueueStep.AskReply
        d.deliver()
        d.arrive("A", "a2")
        d.interrupt(QueueInterruption.BARGE_IN) // the driver speaks: dictation
        d.arrive("A", "a3")
        assertEquals(reply, d.step)
        d.idle()
        assertEquals("A", d.read().chatKey)
        assertEquals(listOf("a2", "a3"), d.read().messageKeys)
    }

    @Test
    fun `Q3 undelivered reply question is replaced by reading the new message and returns after it`() {
        d.auto()
        d.readThrough("A", "a1")
        assertTrue(d.step is QueueStep.AskReply)
        d.arrive("A", "a2")
        assertEquals(listOf("a2"), d.read().messageKeys)
        d.deliver()
        d.finish()
        assertTrue(d.step is QueueStep.AskReply)
    }

    @Test
    fun `Q3 new message keeps the pending continue question and is read after a no`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        val question = d.step as QueueStep.AskContinue
        d.arrive("A", "a2")
        assertEquals("the question is not replaced", question, d.step)
        d.deliver()
        d.send { QueueEvent.Answered(it, question.token, isYes = false) }
        assertEquals(listOf("a2"), d.read().messageKeys)
        d.deliver()
        d.finish()
        assertTrue(d.step is QueueStep.AskReply)
    }

    // ---- Q-4: order of waiting chats --------------------------------------------------------

    @Test
    fun `Q4 waiting chats keep the order of their first message and later messages join`() {
        d.auto()
        d.arrive("A", "a1", canReply = false)
        d.arrive("B", "b1", canReply = false)
        d.arrive("C", "c1", canReply = false)
        d.arrive("C", "c2", canReply = false)
        d.arrive("B", "b2", canReply = false)
        val reads = d.drain()
        assertEquals(listOf("A" to listOf("a1"), "B" to listOf("b1", "b2"), "C" to listOf("c1", "c2")), reads)
    }

    // ---- Q-5: explicit requests -------------------------------------------------------------

    @Test
    fun `Q5 driver request takes the floor at once and the replaced chat is next`() {
        d.auto()
        d.arrive("A", "a1", canReply = false)
        d.arrive("B", "b1", canReply = false)
        d.arrive("C", "c1", canReply = false)
        d.deliver()
        val cut = d.step!!
        d.request("C", "c1", canReply = false)
        assertEquals("C", d.floor)
        assertEquals(QueueReadTrigger.DRIVER_REQUEST, d.read().trigger)
        d.send { QueueEvent.ReadFinished(it, cut.token, false) } // late outcome of the cut read
        assertEquals("C", d.floor)
        d.deliver()
        d.finish()
        d.idle()
        assertEquals("A", d.floor)
        val offer = d.step as QueueStep.Offer // Q-7: the cut read-out is not simply repeated
        assertEquals(listOf("a1"), offer.messageKeys)
    }

    @Test
    fun `Q5 Play while busy puts the chat at the head and keeps the replaced chat behind it`() {
        d.auto()
        d.busy()
        d.arrive("A", "a1", canReply = false)
        d.arrive("B", "b1", canReply = false)
        d.play(chat("C", "c1"))
        assertEquals("C", d.read().chatKey)
        assertEquals(QueueReadTrigger.PLAY_TAP, d.read().trigger)
        d.idle()
        assertEquals(listOf("C", "A", "B"), d.drain().map { it.first })
    }

    @Test
    fun `Q5 Play while idle on an offered chat replaces the question by the read-out`() {
        d.policy(auto = false)
        d.arrive("A", "a1")
        d.deliver()
        d.play(chat("A", "a1"))
        assertEquals(QueueReadTrigger.PLAY_TAP, d.read().trigger)
        assertEquals(listOf("a1"), d.read().messageKeys)
    }

    @Test
    fun `Q5 Play during a delivered read takes over at its end and the old chat keeps its reply question`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        val running = d.step
        d.play(chat("B", "b1", canReply = false))
        assertEquals(running, d.step)
        d.finish()
        assertEquals("B", d.read().chatKey)
        d.deliver()
        d.finish()
        d.idle()
        assertTrue(d.step is QueueStep.AskReply)
        assertEquals("A", d.floor)
    }

    // ---- Q-6: questions belong to the exchange ----------------------------------------------

    @Test
    fun `Q6 READ and OTHER pushes after the app read the chat keep the pending reply question`() {
        for (reason in listOf(QueueRemovalReason.READ, QueueRemovalReason.OTHER)) {
            val q = QueueDriver().apply { auto(); readThrough("A", "a1") }
            q.removed("A", reason)
            assertTrue("$reason", q.step is QueueStep.AskReply)
        }
    }

    @Test
    fun `Q6 DISMISSED ANSWERED and EXPIRED cancel the undelivered reply question`() {
        for (reason in CANCELLING) {
            val q = QueueDriver().apply { auto(); readThrough("A", "a1") }
            q.removed("A", reason)
            assertNull("$reason", q.step)
        }
    }

    @Test
    fun `Q6 DISMISSED ANSWERED and EXPIRED cancel the delivered reply question`() {
        val surviving = CANCELLING.filter { reason ->
            val q = QueueDriver().apply { auto(); readThrough("A", "a1"); deliver() }
            q.removed("A", reason)
            q.step is QueueStep.AskReply
        }
        assertEquals(emptyList<QueueRemovalReason>(), surviving)
    }

    @Test
    fun `Q6 messages that arrived during the reply dialog survive the removal caused by the own reply`() {
        d.auto()
        d.readThrough("A", "a1")
        d.deliver()
        d.arrive("A", "a2")
        d.removed("A", QueueRemovalReason.ANSWERED)
        d.idle()
        assertEquals(listOf("a2"), d.read().messageKeys)
    }

    @Test
    fun `Q6 driver starting something else drops the reply question`() {
        d.auto()
        d.readThrough("A", "a1")
        d.deliver()
        d.movedOn()
        assertNull(d.step)
        assertNull(d.floor)
    }

    @Test
    fun `Q6 a failed follow-up read-out does not drop the reply question of the text already read`() {
        d.auto()
        d.readThrough("A", "a1")
        d.arrive("A", "a2")
        d.fail()
        assertTrue("step was ${d.step}", d.step is QueueStep.AskReply)
    }

    @Test
    fun `Q6 a call over the reply question asks it again with a new token`() {
        d.auto()
        d.readThrough("A", "a1")
        d.deliver()
        val cut = d.step!!
        d.interrupt(QueueInterruption.CALL)
        assertTrue(d.step is QueueStep.AskReply)
        assertNotEquals(cut.token, d.step!!.token)
    }

    // ---- CONTINUE? --------------------------------------------------------------------------

    @Test
    fun `continue yes reads the next part and then asks to reply`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.deliver()
        d.answer(yes = true)
        assertEquals(emptyList<String>(), d.read().messageKeys)
        assertEquals(QueueReadTrigger.ACCEPTED, d.read().trigger)
        d.deliver()
        d.finish()
        assertTrue(d.step is QueueStep.AskReply)
    }

    @Test
    fun `continue no marks the partly read messages played once and goes on to the reply question`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.deliver()
        d.answer(yes = false)
        assertEquals(listOf<QueueEffect>(QueueEffect.MarkPlayed("A", listOf("a1"))), d.last.effects)
        assertTrue(d.step is QueueStep.AskReply)
        d.idle()
        assertTrue(d.last.effects.isEmpty())
    }

    @Test
    fun `unanswered continue question drops the reply question and marks nothing played`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.deliver()
        d.idle()
        assertTrue(d.last.effects.isEmpty())
        assertNull(d.step)
        assertNull(d.floor)
    }

    // ---- OFFER ------------------------------------------------------------------------------

    @Test
    fun `offer asks aloud and yes reads exactly the offered messages`() {
        d.policy(auto = false)
        d.arrive("A", "a1")
        d.arrive("A", "a2")
        val offer = d.step as QueueStep.Offer
        assertTrue(offer.asksAloud && offer.chimes)
        assertEquals(listOf("a1", "a2"), offer.messageKeys)
        d.deliver()
        d.answer(yes = true)
        assertEquals(listOf("a1", "a2"), d.read().messageKeys)
        assertEquals(QueueReadTrigger.ACCEPTED, d.read().trigger)
    }

    @Test
    fun `offer no dismisses the chat and frees the floor for the next one`() {
        d.policy(auto = false)
        d.arrive("A", "a1")
        d.arrive("B", "b1")
        d.deliver()
        d.answer(yes = false)
        assertEquals(listOf<QueueEffect>(QueueEffect.Dismiss("A")), d.last.effects)
        assertEquals("B", d.floor)
    }

    @Test
    fun `offer closed without answer releases the floor without dismissing`() {
        d.policy(auto = false)
        d.arrive("A", "a1")
        d.deliver()
        val token = d.step!!.token
        d.send { QueueEvent.OfferClosed(it, token) }
        assertNull(d.floor)
        assertTrue(d.last.effects.isEmpty())
    }

    @Test
    fun `offer with ask aloud off shows the strip with chime and no question`() {
        d.policy(auto = false, aloud = false)
        d.arrive("A", "a1")
        val offer = d.step as QueueStep.Offer
        assertFalse(offer.asksAloud)
        assertTrue(offer.chimes)
    }

    @Test
    fun `chat that cannot be replied to ends without a reply question`() {
        d.auto()
        d.arrive("A", "a1", canReply = false)
        d.deliver()
        d.finish()
        assertNull(d.step)
        assertNull(d.floor)
    }

    // ---- Q-7: interruption ------------------------------------------------------------------

    @Test
    fun `Q7 after a call the unread messages are offered again, never read at once`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        d.arrive("A", "a2")
        d.interrupt(QueueInterruption.CALL)
        val offer = d.step as QueueStep.Offer
        assertEquals(listOf("a1", "a2"), offer.messageKeys)
    }

    @Test
    fun `Q7 after a barge-in nothing starts until the conversation ends, then one offer`() {
        d.auto()
        d.arrive("A", "a1")
        d.arrive("B", "b1")
        d.deliver()
        d.interrupt(QueueInterruption.BARGE_IN)
        assertNull(d.step)
        d.arrive("A", "a2")
        assertNull(d.step)
        assertEquals("A", d.floor)
        d.idle()
        assertEquals(listOf("a1", "a2"), (d.step as QueueStep.Offer).messageKeys)
    }

    @Test
    fun `Q7 interrupted continuation is offered again and yes goes on where it stopped`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.deliver()
        d.answer(yes = true)
        d.deliver()
        d.interrupt(QueueInterruption.CALL)
        assertTrue(d.step is QueueStep.Offer)
        d.deliver()
        d.answer(yes = true)
        assertEquals(emptyList<String>(), d.read().messageKeys)
    }

    @Test
    fun `Q7 an offer made after the driver moved on from an interrupted continuation is not empty-handed`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.deliver()
        d.answer(yes = true)
        d.deliver()
        d.interrupt(QueueInterruption.BARGE_IN)
        d.movedOn()
        d.idle()
        if (d.step !is QueueStep.Offer) return
        d.deliver()
        d.answer(yes = true)
        assertTrue("yes to the offer produced ${d.step}", d.step is QueueStep.Read)
    }

    // ---- Q-8: content leaves ----------------------------------------------------------------

    @Test
    fun `Q8 clearing in every state empties floor and queue and ignores late outcomes`() {
        val states: Map<String, QueueDriver.() -> Unit> = mapOf(
            "pending offer" to { policy(auto = false); arrive("A", "a1") },
            "delivered offer" to { policy(auto = false); arrive("A", "a1"); deliver() },
            "delivered read" to { auto(); arrive("A", "a1"); deliver() },
            "delivered continue" to { auto(); readThrough("A", "a1", leftover = true); deliver() },
            "delivered reply" to { auto(); readThrough("A", "a1"); deliver() },
            "held after barge-in" to {
                auto(); arrive("A", "a1"); deliver(); interrupt(QueueInterruption.BARGE_IN)
            },
            "play pending" to { auto(); arrive("A", "a1"); deliver(); play(chat("C", "c1")) },
        )
        for ((name, setUp) in states) {
            val q = QueueDriver()
            q.setUp()
            q.arrive("B", "b1")
            val token = q.step?.token ?: 1L
            q.send { QueueEvent.ContentCleared(it) }
            q.send { QueueEvent.ReadFinished(it, token, true) }
            q.idle()
            assertNull(name, q.floor)
            assertNull(name, q.step)
            assertNull(name, q.last.nextDueAtMs)
        }
    }

    @Test
    fun `Q8 a waiting chat read, dismissed or answered on the phone leaves the queue`() {
        for (reason in QueueRemovalReason.entries) {
            val q = QueueDriver().apply { auto(); arrive("A", "a1", canReply = false); arrive("B", "b1") }
            q.removed("B", reason)
            assertEquals("$reason", listOf("A"), q.drain().map { it.first })
        }
    }

    @Test
    fun `Q8 removal during a read-out keeps the floor until it ends and asks nothing afterwards`() {
        d.auto()
        d.arrive("A", "a1")
        d.arrive("B", "b1")
        d.deliver()
        val running = d.step
        d.removed("A", QueueRemovalReason.DISMISSED)
        assertEquals("A", d.floor)
        assertEquals(running, d.step)
        d.finish(leftover = true)
        assertEquals("B", d.read().chatKey)
    }

    @Test
    fun `Q8 a chat removed during its read-out is not offered again after a driver request`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        d.removed("A", QueueRemovalReason.DISMISSED)
        d.request("B", "b1", canReply = false)
        d.deliver()
        d.finish()
        d.idle()
        assertNull("step was ${d.step}", d.step)
    }

    @Test
    fun `Q8 dismiss tap on the floor chat ends its exchange`() {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        d.send { QueueEvent.DismissTapped(it, "A") }
        assertNull(d.floor)
        assertNull(d.step)
    }

    // ---- Q-9: no lock-up --------------------------------------------------------------------

    @Test
    fun `Q9 release happens after exactly 60 s without progress`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        val due = d.last.nextDueAtMs!!
        assertEquals(d.now + 60_000, due)
        d.sendAt(QueueEvent.ClockAdvanced(due - 1))
        assertEquals("A", d.floor)
        d.sendAt(QueueEvent.ClockAdvanced(due))
        assertNull(d.floor)
    }

    @Test
    fun `Q9 time spent busy does not count, the 60 s restart when idle`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        d.busy()
        d.clock(600_000)
        d.idle()
        assertEquals(d.now + 60_000, d.last.nextDueAtMs)
        d.clock(59_000)
        assertEquals("A", d.floor)
    }

    @Test
    fun `Q9 a stalled question keeps the messages that joined it`() {
        d.auto()
        d.readThrough("A", "a1")
        d.deliver()
        d.arrive("A", "a2")
        d.clock(60_000)
        assertEquals(listOf("a2"), d.read().messageKeys)
    }

    @Test
    fun `Q9 a stalled read-out keeps the messages that joined it`() {
        d.auto()
        d.arrive("A", "a1")
        d.deliver()
        d.arrive("A", "a2")
        d.clock(60_000)
        val keys = when (val next = d.step) {
            is QueueStep.Read -> next.messageKeys
            is QueueStep.Offer -> next.messageKeys
            else -> emptyList()
        }
        assertTrue("a2 is neither read nor offered next: ${d.step}", "a2" in keys)
    }

    // ---- Q-10: be quiet and silent groups ---------------------------------------------------

    @Test
    fun `Q10 be quiet turns automatic reading into a silent offer`() {
        d.policy(auto = true, quiet = true)
        d.arrive("A", "a1")
        val offer = d.step as QueueStep.Offer
        assertFalse(offer.chimes)
        assertFalse(offer.asksAloud)
    }

    @Test
    fun `Q10 be quiet switched on before delivery replaces the automatic read-out`() {
        d.auto()
        d.arrive("A", "a1")
        val pending = d.step!!
        d.policy(auto = true, quiet = true)
        assertTrue(d.step is QueueStep.Offer)
        assertNotEquals(pending.token, d.step!!.token)
    }

    @Test
    fun `Q10 silent group gets no chime and no spoken offer`() {
        d.policy(auto = false)
        d.arrive("G", "g1", silent = true)
        val offer = d.step as QueueStep.Offer
        assertFalse(offer.chimes)
        assertFalse(offer.asksAloud)
    }

    @Test
    fun `Q10 automatic read-out chimes once per exchange and never for a silent group`() {
        d.auto()
        d.arrive("A", "a1")
        assertTrue(d.read().chimes)
        d.deliver()
        d.arrive("A", "a2")
        d.finish()
        assertFalse(d.read().chimes)
        val q = QueueDriver().apply { auto(); arrive("G", "g1", silent = true) }
        assertFalse(q.read().chimes)
    }

    // ---- Q-11: whose message ----------------------------------------------------------------

    @Test
    fun `Q11 sender is announced when the chat changed and not within the same chat`() {
        d.auto()
        d.arrive("A", "a1")
        assertTrue(d.step!!.announcesSender)
        d.deliver()
        d.finish()
        assertFalse(d.step!!.announcesSender)
        d.deliver()
        d.arrive("B", "b1")
        d.idle()
        assertTrue(d.step!!.announcesSender)
    }

    @Test
    fun `Q11 a chat that was never delivered does not count as presented`() {
        d.auto()
        d.busy()
        d.arrive("A", "a1")
        d.removed("A", QueueRemovalReason.DISMISSED)
        d.idle()
        d.arrive("A", "a2")
        assertTrue(d.step!!.announcesSender)
    }

    // ---- Q-12: earlier messages at connect --------------------------------------------------

    @Test
    fun `Q12 summary Play queues the chats in order ahead of others, each with its own exchange`() {
        d.policy(auto = false)
        d.busy()
        d.arrive("Z", "z1")
        d.play(chat("A", "a1"), chat("B", "b1"))
        d.idle()
        val seen = mutableListOf<String>()
        repeat(2) {
            seen += "${d.floor} ${d.read().messageKeys}"
            d.deliver()
            d.finish()
            assertTrue("own reply question", d.step is QueueStep.AskReply)
            d.deliver()
            d.idle()
        }
        assertEquals(listOf("A [a1]", "B [b1]"), seen)
        assertEquals("Z", d.floor)
    }

    // ---- Section 5 scenarios at queue level -------------------------------------------------

    @Test
    fun `scenario three of A and one of B arrive during an unrelated turn`() {
        d.auto()
        d.busy()
        d.arrive("A", "a1", canReply = false)
        d.arrive("A", "a2", canReply = false)
        d.arrive("B", "b1", canReply = false)
        d.arrive("A", "a3", canReply = false)
        d.idle()
        assertEquals(listOf("A" to listOf("a1", "a2", "a3"), "B" to listOf("b1")), d.drain())
    }

    @Test
    fun `scenario phone removes the notification between READ and REPLY`() {
        d.auto()
        d.arrive("A", "a1")
        d.arrive("B", "b1")
        d.busy()
        d.deliver()
        d.finish()
        d.removed("A", QueueRemovalReason.OTHER)
        d.idle()
        assertTrue(d.step is QueueStep.AskReply)
        assertEquals("A", d.floor)
    }

    private fun chat(key: String, vararg messages: String, canReply: Boolean = true) =
        QueueChat(key, messages.toList(), canReply)

    private companion object {
        val CANCELLING = listOf(
            QueueRemovalReason.DISMISSED,
            QueueRemovalReason.ANSWERED,
            QueueRemovalReason.EXPIRED,
        )
    }
}

/** Feeds a [MessageQueue] with events on a monotonic fake clock, answering the current step. */
internal class QueueDriver {
    private val queue = MessageQueue()
    var now = 1_000L
        private set
    lateinit var last: QueueSnapshot
        private set

    val step: QueueStep? get() = last.step
    val floor: String? get() = last.floorChatKey

    fun read(): QueueStep.Read = step as? QueueStep.Read ?: throw AssertionError("expected Read, was $step")

    fun send(event: (Long) -> QueueEvent) {
        now += 100
        sendAt(event(now))
    }

    fun sendAt(event: QueueEvent) {
        now = event.atMs
        last = queue.handle(event)
    }

    fun policy(auto: Boolean, aloud: Boolean = true, quiet: Boolean = false) =
        send { QueueEvent.PolicyChanged(it, auto, aloud, quiet) }

    fun auto() = policy(auto = true)

    fun arrive(chat: String, key: String, canReply: Boolean = true, silent: Boolean = false) =
        send { QueueEvent.MessageArrived(it, chat, key, canReply, silent) }

    fun removed(chat: String, reason: QueueRemovalReason) = send { QueueEvent.MessagesRemoved(it, chat, reason) }

    fun play(vararg chats: QueueChat) = send { QueueEvent.PlayTapped(it, chats.toList()) }

    fun request(chat: String, key: String, canReply: Boolean = true) =
        send { QueueEvent.ReadRequested(it, QueueChat(chat, listOf(key), canReply)) }

    fun busy() = send { QueueEvent.AssistantBusy(it) }

    fun idle() = send { QueueEvent.AssistantIdle(it) }

    fun movedOn() = send { QueueEvent.DriverMovedOn(it) }

    fun clock(deltaMs: Long) {
        now += deltaMs
        sendAt(QueueEvent.ClockAdvanced(now))
    }

    fun deliver() = token().let { token -> send { QueueEvent.StepDelivered(it, token) } }

    fun finish(leftover: Boolean = false) =
        token().let { token -> send { QueueEvent.ReadFinished(it, token, leftover) } }

    fun answer(yes: Boolean) = token().let { token -> send { QueueEvent.Answered(it, token, yes) } }

    fun fail() = token().let { token -> send { QueueEvent.StepFailed(it, token) } }

    fun interrupt(cause: QueueInterruption) =
        token().let { token -> send { QueueEvent.StepInterrupted(it, token, cause) } }

    private fun token(): Long = step?.token ?: throw AssertionError("no current step")

    /** Arrival, delivery and a finished automatic read-out of one message. */
    fun readThrough(chat: String, key: String, leftover: Boolean = false) {
        arrive(chat, key)
        deliver()
        finish(leftover)
    }

    /** Completes every read-out and returns them as (chat, keys); questions end unanswered. */
    fun drain(): List<Pair<String, List<String>>> {
        val reads = mutableListOf<Pair<String, List<String>>>()
        repeat(50) {
            when (val current = step) {
                null -> if (floor == null) return reads else idle()
                is QueueStep.Read -> {
                    reads += current.chatKey to current.messageKeys
                    deliver()
                    finish()
                }
                is QueueStep.Offer -> {
                    deliver()
                    send { QueueEvent.OfferClosed(it, current.token) }
                }
                else -> {
                    deliver()
                    idle()
                }
            }
        }
        throw AssertionError("queue did not drain")
    }
}
