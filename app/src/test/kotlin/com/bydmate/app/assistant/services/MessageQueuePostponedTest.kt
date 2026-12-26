package com.bydmate.app.assistant.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A continue question the driver postpones by asking for another chat (rules Q-3 and Q-5). */
class MessageQueuePostponedTest {

    private val d = QueueDriver()

    // ---- Postponed CONTINUE? ----------------------------------------------------------------

    /** A's continue question is open; the driver then asks for B, and B's exchange ends. */
    private fun postponeForB(ask: () -> Unit): QueueStep.AskContinue {
        d.auto()
        d.readThrough("A", "a1", leftover = true)
        val first = d.step as QueueStep.AskContinue
        d.deliver()
        ask()
        assertEquals("B is read first", "B", d.read().chatKey)
        assertTrue("postponing marks nothing", d.last.effects.isEmpty())
        d.deliver()
        d.finish()
        assertEquals("B", (d.step as QueueStep.AskReply).chatKey)
        d.deliver()
        d.idle()
        val again = d.step as QueueStep.AskContinue
        assertEquals("A", again.chatKey)
        assertTrue("the question names A again", again.announcesSender)
        assertNotEquals(first.token, again.token)
        d.deliver()
        return again
    }

    private fun requestB() = d.request("B", "b1")

    @Test
    fun `a continue question postponed by a request comes back and yes reads the rest then asks to reply`() {
        postponeForB { requestB() }
        d.answer(yes = true)
        assertEquals("A", d.read().chatKey)
        assertEquals(emptyList<String>(), d.read().messageKeys)
        d.deliver()
        d.finish()
        assertEquals("A", (d.step as QueueStep.AskReply).chatKey)
    }

    @Test
    fun `a continue question postponed by Play on another chat comes back`() {
        postponeForB { d.play(QueueChat("B", listOf("b1"), canReply = true)) }
    }

    @Test
    fun `no to a postponed continue question ends the text`() {
        postponeForB { requestB() }
        d.answer(yes = false)
        assertEquals(listOf<QueueEffect>(QueueEffect.MarkPlayed("A", listOf("a1"))), d.last.effects)
        assertFalse("${d.step}", d.step is QueueStep.AskContinue || d.step is QueueStep.Read)
    }

    @Test
    fun `an unanswered postponed continue question marks nothing and nothing more is asked`() {
        postponeForB { requestB() }
        d.idle()
        assertTrue(d.last.effects.isEmpty())
        assertNull(d.step)
        assertNull(d.floor)
    }

    @Test
    fun `a reply question replaced by a request for another chat is not repeated`() {
        d.auto()
        d.readThrough("A", "a1")
        assertTrue(d.step is QueueStep.AskReply)
        d.deliver()
        requestB()
        d.deliver()
        d.finish()
        d.deliver()
        d.idle()
        assertNull("${d.step}", d.step)
        assertNull(d.floor)
    }
}
