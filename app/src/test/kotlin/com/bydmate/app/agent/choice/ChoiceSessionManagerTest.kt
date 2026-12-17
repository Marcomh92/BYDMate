package com.bydmate.app.agent.choice

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardDisposition
import com.bydmate.app.agent.cards.FakeCardPresenter
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import kotlinx.coroutines.test.runTest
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

    // --- session-lease pin (U4): a live choice holds the lease until a terminal transition ---

    private fun leasedManager(): Triple<ChoiceSessionManager, SessionSurfaceLease, ChoiceSelectionBridge> {
        val coordinator = SessionSurfaceLease(ChoiceClock { nowMs })
        val leasedBridge = ChoiceSelectionBridge(ChoiceClock { nowMs })
            .also { it.injectSurfaceLease(coordinator) }
        val leased = ChoiceSessionManager(presenter, ChoiceClock { nowMs }, leasedBridge)
            .also { it.injectSurfaceLease(coordinator) }
        return Triple(leased, coordinator, leasedBridge)
    }

    @Test
    fun `present acquires the lease even when the overlay cannot show`() {
        presenter.showResult = false
        val (leased, coordinator, leasedBridge) = leasedManager()

        leased.present("generic", null, options("A"))

        assertEquals(1, coordinator.activeCount())
        assertTrue("a spoken-only session still awaits the driver's answer", coordinator.isActive())
    }

    @Test
    fun `resolving by index hands the lease to the selection without dropping it`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A", "B"))
        assertEquals(1, coordinator.activeCount())

        val outcome = leased.resolveIndex(1)

        assertTrue(outcome is ChoiceOutcome.Selected)
        assertEquals(
            "the pick lease replaces the choice lease in the same handoff",
            1,
            coordinator.activeCount(),
        )
        // The manager itself publishes the pick into the bridge (no manual put): taking it
        // delivers the resolved selection and releases the handoff lease.
        assertEquals(
            (outcome as ChoiceOutcome.Selected).selection,
            leasedBridge.take(),
        )
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `resolving by option id hands the lease to the selection`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A", "B"))

        val outcome = leased.resolveOptionId("o2")

        assertTrue(outcome is ChoiceOutcome.Selected)
        val selection = (outcome as ChoiceOutcome.Selected).selection
        assertEquals("o2", selection.optionId)
        assertEquals(2, selection.index)
        assertEquals(
            "the pick lease replaces the choice lease in the same handoff",
            1,
            coordinator.activeCount(),
        )
        assertEquals(selection, leasedBridge.take())
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `present replacing a session clears a waiting pick and its lease`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A", "B"))
        assertTrue(leased.resolveIndex(1) is ChoiceOutcome.Selected)
        assertEquals("the waiting pick holds the handoff lease", 1, coordinator.activeCount())

        leased.present("generic", null, options("C", "D"))

        assertEquals(
            "present() clears the stale pick (releasing its lease) and holds only the new choice lease",
            1,
            coordinator.activeCount(),
        )
        assertNull("the pick from the replaced list must not land in the new turn", leasedBridge.take())
        assertEquals("taking the cleared pick must not drop the new choice lease", 1, coordinator.activeCount())
        assertTrue(leased.cancel())
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `replacing a session keeps exactly one lease for the new list`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))
        leased.present("generic", null, options("B"))

        assertEquals(1, coordinator.activeCount())
        val outcome = leased.resolveIndex(1)
        assertTrue(outcome is ChoiceOutcome.Selected)
        assertEquals("c2", (outcome as ChoiceOutcome.Selected).selection.choiceId)
    }

    @Test
    fun `cancel releases the lease and a second cancel does not underflow`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))

        assertTrue(leased.cancel())
        assertEquals(0, coordinator.activeCount())
        assertFalse(leased.cancel())
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `expiry through current releases the lease`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertNull(leased.current())
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `a resolve after the TTL releases the lease and records no pick`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertEquals(ChoiceOutcome.Expired, leased.resolveIndex(1))
        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `onExpired for the live session releases the lease`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))

        leased.onExpired("c1")

        assertEquals(0, coordinator.activeCount())
    }

    @Test
    fun `onExpired for a replaced session leaves the live lease alone`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A"))
        leased.present("generic", null, options("B"))

        leased.onExpired("c1")

        assertEquals(1, coordinator.activeCount())
        assertNotNull(leased.current())
    }

    @Test
    fun `unknown index and unknown option keep the lease`() {
        val (leased, coordinator, leasedBridge) = leasedManager()
        leased.present("generic", null, options("A", "B"))

        assertTrue(leased.resolveIndex(99) is ChoiceOutcome.Unknown)
        assertTrue(leased.resolveOptionId("nope") is ChoiceOutcome.Unknown)

        assertEquals(1, coordinator.activeCount())
        assertNotNull(leased.current())
    }

    // --- choice-ended listeners: cancel/expiry/replacement notify, selection does not ---

    @Test
    fun `cancel notifies choice-ended listeners with the session id`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))

        assertTrue(manager.cancel())

        assertEquals(listOf("c1"), ended)
    }

    @Test
    fun `replacing a session notifies listeners with the previous id only`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))
        manager.present("generic", null, options("B"))

        assertEquals(listOf("c1"), ended)
        assertEquals("c2", manager.current()?.id)
    }

    @Test
    fun `expiry through current notifies listeners exactly once`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertNull(manager.current())
        assertNull(manager.current())

        assertEquals(listOf("c1"), ended)
    }

    @Test
    fun `resolve after the TTL returns Expired and notifies listeners`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))
        nowMs = ChoiceSessionManager.TTL_MS

        assertEquals(ChoiceOutcome.Expired, manager.resolveIndex(1))

        assertEquals(listOf("c1"), ended)
    }

    @Test
    fun `onExpired notifies only for the live session`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))
        manager.present("generic", null, options("B"))
        ended.clear()

        manager.onExpired("c1") // stale id: must not notify or drop the live session
        assertEquals(emptyList<String>(), ended)
        assertEquals("c2", manager.current()?.id)

        manager.onExpired("c2")
        assertEquals(listOf("c2"), ended)
        assertNull(manager.current())
    }

    // A selection is not an "ended without a pick" event: continuation state bound to the
    // session must survive it (the driver answered; the follow-up turn still needs the carry).
    @Test
    fun `selection does not notify choice-ended listeners`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A", "B"))

        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Selected)
        assertEquals(emptyList<String>(), ended)

        manager.present("generic", null, options("A", "B"))
        assertTrue(manager.resolveOptionId("o1") is ChoiceOutcome.Selected)
        assertEquals(emptyList<String>(), ended)
    }

    @Test
    fun `a throwing listener is contained and later listeners still run`() {
        val ended = mutableListOf<String>()
        manager.addChoiceEndedListener { throw UnsupportedOperationException("listener boom") }
        manager.addChoiceEndedListener { ended += it }
        manager.present("generic", null, options("A"))

        assertTrue(manager.cancel()) // must not throw

        assertEquals(listOf("c1"), ended)
        assertNull(manager.current())
    }

    // U2: the injected expiry seam is armed on present, re-armed (old cancelled) on replace,
    // cancelled on resolve/cancel, and firing the scheduled callback expires the live session.
    @Test
    fun `expiry seam schedules on present and cancels the replaced session`() {
        val scheduled = mutableListOf<Pair<String, Long>>()
        val callbacks = mutableMapOf<String, (String) -> Unit>()
        val cancelled = mutableListOf<String>()
        manager.expirySchedule = { id, ttlMs, cb -> scheduled += id to ttlMs; callbacks[id] = cb }
        manager.expiryCancel = { cancelled += it }

        manager.present("generic", null, options("A"))
        manager.present("generic", null, options("B"))

        assertEquals(listOf("c1", "c2"), scheduled.map { it.first })
        assertEquals(listOf("c1"), cancelled)

        callbacks.getValue("c2")("c2")
        assertNull(manager.current())
    }

    @Test
    fun `expiry seam is cancelled when the session ends`() {
        val cancelled = mutableListOf<String>()
        manager.expirySchedule = { _, _, _ -> }
        manager.expiryCancel = { cancelled += it }

        manager.present("generic", null, options("A", "B"))
        assertTrue(manager.resolveIndex(1) is ChoiceOutcome.Selected)

        manager.present("generic", null, options("A"))
        assertTrue(manager.cancel())

        assertEquals(listOf("c1", "c2"), cancelled)
    }

    // M3(a) (U2 §4): an automation-origin present must not touch the screen or the
    // lease set — the session is live for TTL cleanup only and the previous choice ends.
    @Test
    fun `automation-origin present shows nothing acquires nothing and ends the previous choice`() = runTest {
        val (leased, coordinator, _) = leasedManager()
        val ended = mutableListOf<String>()
        leased.addChoiceEndedListener { ended += it }
        val first = leased.present("generic", null, options("A", "B"))
        assertEquals(1, coordinator.activeCount())
        presenter.shown.clear()

        val presented = coordinator.asAutomationOrigin {
            leased.present("generic", null, options("C"))
        }

        assertFalse("automation-origin lists are never shown", presented.shownOnScreen)
        assertTrue("presenter.show must not be called", presenter.shown.isEmpty())
        assertTrue("presenter.hide must not be called for the replaced list", presenter.hidden.isEmpty())
        assertEquals(listOf(first.session.id), ended)
        assertEquals("no foreground lease may be acquired", 0, coordinator.activeCount())
        assertEquals(presented.session, leased.current())

        // TTL cleanup stays safe for the never-shown session: expiry ends it cleanly.
        nowMs = ChoiceSessionManager.TTL_MS
        assertNull(leased.current())
        assertEquals(0, coordinator.activeCount())
    }

    // M3(b) (U2 §4/F1): a choice whose overlay attach failed (no permission) still arms
    // its expiry timer; at expiry the broker foreground frees and the queued card drains.
    @Test
    fun `unshown choice expiry drains the queued card and releases every lease`() {
        presenter.showResult = false
        val (leased, coordinator, _) = leasedManager()
        val arbiter = testCardSurfaceArbiter(coordinator)
        leased.injectSurfaceArbiter(arbiter)
        var expiryCallback: ((String) -> Unit)? = null
        leased.expirySchedule = { _, _, cb -> expiryCallback = cb }
        leased.expiryCancel = { }

        val presented = leased.present("generic", null, options("A", "B"))
        assertFalse(presented.shownOnScreen)
        assertNotNull("the TTL timer arms even when nothing was drawn", expiryCallback)
        assertEquals(1, coordinator.activeCount())

        val cards = FakeCardPresenter()
        val card = AssistantCard.Place(
            cardId = "place-1",
            name = "Depot",
            address = null,
            hours = null,
            travelSeconds = null,
            travelMeters = null,
            travelBasis = null,
            source = "osm",
            destination = "Depot",
            actions = listOf(CardAction.StartRoute("Depot")),
        )
        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(cards, card))
        assertTrue("the card waits behind the choice foreground", cards.shown.isEmpty())

        expiryCallback!!(presented.session.id)

        assertNull(leased.current())
        assertEquals("the queued card drains at choice expiry", listOf(card), cards.shown)
        assertEquals("the choice lease is released at expiry", 0, coordinator.activeCount())

        arbiter.onCardDismissed(card.cardId)
        assertEquals("every lease is gone once the drained card leaves", 0, coordinator.activeCount())

        // A stale second firing of the same timer callback is a no-op.
        expiryCallback!!(presented.session.id)
        assertNull(leased.current())
        assertEquals(1, cards.shown.size)
        assertEquals(0, coordinator.activeCount())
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
