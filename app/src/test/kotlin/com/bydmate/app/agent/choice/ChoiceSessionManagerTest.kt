package com.bydmate.app.agent.choice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChoiceSessionManagerTest {

    private var nowMs = 0L
    private lateinit var presenter: FakeChoicePresenter
    private lateinit var bridge: ChoiceSelectionBridge
    private lateinit var manager: ChoiceSessionManager

    @Before
    fun setup() {
        nowMs = 0L
        presenter = FakeChoicePresenter()
        val clock = ChoiceClock { nowMs }
        bridge = ChoiceSelectionBridge(clock)
        manager = ChoiceSessionManager(presenter, clock, bridge)
    }

    @Test
    fun `present assigns sequential ids starting at c1`() {
        val first = manager.present("generic", null, options("A"))
        val second = manager.present("generic", null, options("B"))

        assertEquals("c1", first.session.id)
        assertEquals("c2", second.session.id)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `present with empty options throws`() {
        manager.present("generic", null, emptyList())
    }

    @Test
    fun `present replaces the previous session and hides its list`() {
        val first = manager.present("generic", null, options("A", "B"))
        val second = manager.present("generic", null, options("C"))

        assertEquals(listOf(first.session.id), presenter.hidden)
        assertEquals(listOf(first.session, second.session), presenter.shown)
        assertEquals(second.session, manager.current())
    }

    @Test
    fun `present clears a pending bridge pick from the replaced list`() {
        val first = manager.present("poi", null, options("A"))
        bridge.put(ChoiceSelection(first.session.id, 1, "o1", "A", "poi"))

        manager.present("poi", null, options("B"))

        assertNull(bridge.take())
    }

    @Test
    fun `show receives the created session object`() {
        val presented = manager.present("contact", "Title", options("A", "B"))

        assertEquals(listOf(presented.session), presenter.shown)
    }

    @Test
    fun `resolve after a replacement uses the new list`() {
        manager.present("generic", null, options("A", "B"))
        manager.present("generic", null, options("C"))

        assertTrue(manager.resolveIndex(2) is ChoiceOutcome.Unknown)
        val outcome = manager.resolveIndex(1)
        assertTrue(outcome is ChoiceOutcome.Selected)
        val selection = (outcome as ChoiceOutcome.Selected).selection
        assertEquals("c2", selection.choiceId)
        assertEquals("C", selection.label)
    }

    @Test
    fun `shownOnScreen mirrors a successful presenter attach`() {
        presenter.showResult = true

        val presented = manager.present("generic", null, options("A"))

        assertTrue(presented.shownOnScreen)
    }

    @Test
    fun `shownOnScreen mirrors a failed presenter attach`() {
        presenter.showResult = false

        val presented = manager.present("generic", null, options("A"))

        assertFalse(presented.shownOnScreen)
    }

    @Test
    fun `current returns null when nothing was presented`() {
        assertNull(manager.current())
    }

    @Test
    fun `current stays live just before the TTL`() {
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS - 1

        assertNotNull(manager.current())
    }

    @Test
    fun `current expires exactly at the TTL and hides the list`() {
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertNull(manager.current())
        assertEquals(listOf("c1"), presenter.hidden)
    }

    @Test
    fun `current stays dead after the TTL`() {
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS + 1

        assertNull(manager.current())
    }

    @Test
    fun `resolveIndex selects the announced option`() {
        val presented = manager.present("contact", "Call whom?", options("Alice", "Bob"))

        val outcome = manager.resolveIndex(2)

        assertTrue(outcome is ChoiceOutcome.Selected)
        val selection = (outcome as ChoiceOutcome.Selected).selection
        assertEquals(presented.session.id, selection.choiceId)
        assertEquals(2, selection.index)
        assertEquals("o2", selection.optionId)
        assertEquals("Bob", selection.label)
        assertEquals("contact", selection.kind)
        assertEquals(listOf("c1"), presenter.hidden)
        assertNull(manager.current())
    }

    @Test
    fun `resolveOptionId selects the tapped option`() {
        manager.present("poi", null, options("North", "South"))

        val outcome = manager.resolveOptionId("o2")

        assertTrue(outcome is ChoiceOutcome.Selected)
        val selection = (outcome as ChoiceOutcome.Selected).selection
        assertEquals(2, selection.index)
        assertEquals("o2", selection.optionId)
        assertEquals("South", selection.label)
        assertEquals(listOf("c1"), presenter.hidden)
        assertNull(manager.current())
    }

    @Test
    fun `a session resolves exactly once across both paths`() {
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Selected)
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Expired)
        assertTrue(manager.resolveOptionId("o1") is ChoiceOutcome.Expired)
    }

    @Test
    fun `resolveOptionId resolves exactly once`() {
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveOptionId("o1") is ChoiceOutcome.Selected)
        assertTrue(manager.resolveOptionId("o1") is ChoiceOutcome.Expired)
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Expired)
    }

    @Test
    fun `out-of-range index is Unknown`() {
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveIndex(0) is ChoiceOutcome.Unknown)
        assertTrue(manager.resolveIndex(3) is ChoiceOutcome.Unknown)
    }

    @Test
    fun `out-of-range index keeps the session live`() {
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveIndex(99) is ChoiceOutcome.Unknown)
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Selected)
    }

    @Test
    fun `unknown option id is Unknown and keeps the session live`() {
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveOptionId("nope") is ChoiceOutcome.Unknown)
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Selected)
    }

    @Test
    fun `resolve after the TTL is Expired and hides the list`() {
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertEquals(ChoiceOutcome.Expired, manager.resolveIndex(1))
        assertEquals(listOf("c1"), presenter.hidden)
    }

    @Test
    fun `cancel drops the live session and a later resolve is Expired`() {
        manager.present("generic", null, options("A"))

        assertTrue(manager.cancel())
        assertEquals(listOf("c1"), presenter.hidden)
        assertNull(manager.current())
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Expired)
    }

    @Test
    fun `cancel with no live session returns false`() {
        assertFalse(manager.cancel())
    }

    @Test
    fun `onExpired for the live session drops it`() {
        manager.present("generic", null, options("A"))
        manager.onExpired("c1")

        assertNull(manager.current())
        assertEquals(listOf("c1"), presenter.hidden)
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Expired)
    }

    @Test
    fun `onExpired for a replaced session leaves the live one alone`() {
        manager.present("generic", null, options("A"))
        val second = manager.present("generic", null, options("B"))
        manager.onExpired("c1")

        assertEquals(second.session, manager.current())
        val outcome = manager.resolveIndex(1)
        assertTrue(outcome is ChoiceOutcome.Selected)
        assertEquals("c2", (outcome as ChoiceOutcome.Selected).selection.choiceId)
    }

    @Test
    fun `cancel does not discard a pick that was already recorded`() {
        manager.present("generic", null, options("A", "B"))
        val outcome = manager.resolveIndex(1) as ChoiceOutcome.Selected
        bridge.put(outcome.selection)

        assertFalse(manager.cancel())
        assertEquals(outcome.selection, bridge.take())
    }

    @Test
    fun `no pick is recorded without an explicit resolve`() {
        manager.present("generic", null, options("A", "B"))

        assertNull(bridge.take())
        assertNotNull(manager.current())
    }

    private fun options(vararg labels: String): List<ChoiceOption> =
        labels.mapIndexed { index, label -> ChoiceOption(id = "o${index + 1}", label = label) }

    private class FakeChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
        val shown = mutableListOf<ChoiceSession>()
        val hidden = mutableListOf<String>()

        override fun isAvailable(): Boolean = true

        override fun show(session: ChoiceSession): Boolean {
            shown += session
            return showResult
        }

        override fun hide(choiceId: String) {
            hidden += choiceId
        }
    }
}
