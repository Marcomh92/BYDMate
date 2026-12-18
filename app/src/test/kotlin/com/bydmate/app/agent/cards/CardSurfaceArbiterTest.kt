package com.bydmate.app.agent.cards

import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.place.PlaceCandidate
import com.bydmate.app.agent.place.PlaceDetails
import com.bydmate.app.data.automation.ConfirmOverlayManager
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * U2 pending-surface broker: single foreground priority CONFIRM > CHOICE >
 * CARD, FIFO card queue with unbounded `card-queue:<id>` leases, drain on
 * foreground release, dead-call-ref drops, and automation-origin refusal.
 *
 * Break vectors exercised: choice-first queueing with lease hand-off (count
 * never dips to zero), card-first preemption (requeue at front + hide outside
 * the lock), confirm preemption, >30-card FIFO drain, presenter unavailable /
 * show-false / show-throws at drain, foreground taken mid-show, dead queued
 * call refs (newer pending survives), protected tap refs, automation origin,
 * presenter callbacks re-entering the broker without deadlock, and held-for-
 * speech cards: queue-token hold, epoch/hold-scoped release in order, info
 * token retention vs actionable presenter-lease swap (exact generation()
 * operation counts), FAILED release dropping token+refs, dead-ref drops that
 * spare newer pending, and discard releasing leases exactly once.
 *
 * Tier T1 (a leaked lease pins a stale session forever; a lost queued card
 * loses a call confirmation).
 */
@Suppress("LargeClass") // one arbiter harness; held-card scenarios sit beside the publish/queue ones they release into
class CardSurfaceArbiterTest {

    private var nowMs = 0L
    private lateinit var lease: SessionSurfaceLease
    private lateinit var dispatchers: TestCardDispatchers
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var choicePresenter: FakeChoicePresenter
    private lateinit var arbiter: CardSurfaceArbiter
    private lateinit var presenter: LeaseCardPresenter
    private val scheduled = mutableMapOf<String, (String) -> Unit>()
    private val scheduledTtls = mutableMapOf<String, Long>()
    private val cancelled = mutableListOf<String>()

    @Before
    fun setup() {
        nowMs = 0L
        scheduled.clear()
        scheduledTtls.clear()
        cancelled.clear()
        val clock = ChoiceClock { nowMs }
        lease = SessionSurfaceLease(clock)
        dispatchers = testCardDispatchers(lease, nowMs = { nowMs })
        choicePresenter = FakeChoicePresenter()
        sessions = ChoiceSessionManager(choicePresenter, clock, ChoiceSelectionBridge(clock))
        sessions.injectSurfaceLease(lease)
        sessions.expirySchedule = { id, ttl, callback ->
            scheduled[id] = callback
            scheduledTtls[id] = ttl
        }
        sessions.expiryCancel = { id ->
            cancelled += id
            scheduled.remove(id)
        }
        arbiter = CardSurfaceArbiter(lease, dispatchers.placeCalls, dispatchers.contactCalls)
        sessions.injectSurfaceArbiter(arbiter)
        presenter = LeaseCardPresenter(lease)
    }

    @After
    fun tearDown() {
        ConfirmOverlayManager.clearSurfaceListeners()
    }

    // --- canShow basics (wired choice foreground) ---

    @Test
    fun `allows cards with no live choice session`() {
        assertTrue(arbiter.canShow())
    }

    @Test
    fun `suppresses cards while a choice session is presented`() {
        val presented = sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))

        assertFalse(arbiter.canShow())
        assertTrue(presented.shownOnScreen)
        assertEquals(ChoiceSessionManager.TTL_MS, scheduledTtls[presented.session.id])
        assertNotNull(scheduled[presented.session.id])
    }

    @Test
    fun `allows cards again after the choice session expires through the timer seam`() {
        val presented = sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        val callback = scheduled[presented.session.id] ?: error("expiry must be scheduled")
        nowMs += ChoiceSessionManager.TTL_MS

        callback(presented.session.id)

        assertTrue(arbiter.canShow())
        assertEquals(0, lease.activeCount())
        assertTrue(cancelled.contains(presented.session.id))
    }

    @Test
    fun `allows cards again after lazy expiry through current`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        nowMs += ChoiceSessionManager.TTL_MS

        assertEquals(null, sessions.current())
        assertTrue(arbiter.canShow())
    }

    // --- no-conflict publish ---

    @Test
    fun `direct publish shows once and dismissal releases the visible actionable lease`() {
        val card = placeCard("p-1")

        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, card))
        assertEquals(listOf(card), presenter.shown)
        assertEquals("presenter holds card:p-1", 1, lease.activeCount())

        dismissCard("p-1")

        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `direct info card holds no lease and replacement shows the new card`() {
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, weatherCard("w-1")))
        assertEquals(0, lease.activeCount())

        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, weatherCard("w-2")))

        assertEquals(listOf("w-1", "w-2"), presenter.shown.map { it.cardId })
        // Dismissing the replaced id must not drain or lease anything.
        dismissCard("w-1")
        assertEquals(0, lease.activeCount())
        dismissCard("w-2")
        assertEquals(0, lease.activeCount())
    }

    // --- choice first, card second ---

    @Test
    fun `card published behind a choice queues and drains after selection without a lease gap`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        val card = placeCard("p-q1")

        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, card))
        assertTrue("queued card must not be on screen", presenter.shown.isEmpty())
        assertEquals("choice lease + queue lease", 2, lease.activeCount())

        sessions.resolveIndex(1)

        assertEquals(listOf(card), presenter.shown)
        assertEquals("queue token released, presenter card lease held", 1, lease.activeCount())
        assertTrue(
            "active count observed inside show must never be zero during hand-off",
            presenter.activeCountsAtShow.all { it >= 1 },
        )

        dismissCard("p-q1")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `queued card drains after choice cancel and after choice expiry`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, placeCard("p-c1")))
        sessions.cancel()
        assertEquals(listOf("p-c1"), presenter.shown.map { it.cardId })
        dismissCard("p-c1")
        assertEquals(0, lease.activeCount())

        val second = sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, placeCard("p-c2")))
        scheduled.getValue(second.session.id)(second.session.id)
        assertEquals(listOf("p-c1", "p-c2"), presenter.shown.map { it.cardId })
        dismissCard("p-c2")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `replacement choice keeps the queued card waiting behind the new choice`() {
        val first = sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        arbiter.publishCard(presenter, placeCard("p-r1"))

        val second = sessions.present("place", null, listOf(ChoiceOption("o1", "Other, Riga")))

        assertTrue("replacement cancels the previous timer", cancelled.contains(first.session.id))
        assertFalse(arbiter.canShow())
        assertTrue(presenter.shown.isEmpty())

        sessions.cancel()
        assertEquals(listOf("p-r1"), presenter.shown.map { it.cardId })
        dismissCard("p-r1")
        assertEquals(0, lease.activeCount())
        assertTrue(cancelled.contains(second.session.id))
    }

    @Test
    fun `stale expiry callback for a replaced choice does nothing`() {
        val first = sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        val staleCallback = scheduled.getValue(first.session.id)
        sessions.present("place", null, listOf(ChoiceOption("o1", "Other, Riga")))

        staleCallback(first.session.id)

        assertFalse("the live replacement must survive a stale callback", arbiter.canShow())
        assertNotNull(sessions.current())
    }

    // --- card first, choice/confirm second ---

    @Test
    fun `choice preempts a visible actionable card back to the queue front and it re-shows after`() {
        val card = placeCard("p-v1")
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, card))
        assertEquals(1, lease.activeCount())

        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))

        assertEquals(listOf("p-v1"), presenter.hidden)
        assertEquals("choice lease + requeue token", 2, lease.activeCount())
        assertFalse(arbiter.canShow())

        sessions.cancel()

        assertEquals(listOf("p-v1", "p-v1"), presenter.shown.map { it.cardId })
        assertEquals("re-shown actionable holds only the presenter lease", 1, lease.activeCount())

        dismissCard("p-v1")
        assertEquals(0, lease.activeCount())
        assertEquals("no duplicate show after final dismissal", 2, presenter.shown.size)
    }

    @Test
    fun `choice preempts a visible info card which keeps its queue lease until dismissal`() {
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, weatherCard("w-v1")))
        assertEquals(0, lease.activeCount())

        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))

        assertEquals(listOf("w-v1"), presenter.hidden)
        assertEquals("choice lease + retained queue lease", 2, lease.activeCount())

        sessions.cancel()

        assertEquals(listOf("w-v1", "w-v1"), presenter.shown.map { it.cardId })
        assertEquals("queued info card retains its queue lease while visible", 1, lease.activeCount())

        dismissCard("w-v1")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `confirm foreground requeues the visible card and hides it, then it drains back`() {
        val card = placeCard("p-f1")
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, card))

        arbiter.onConfirmForeground()

        assertEquals(listOf("p-f1"), presenter.hidden)
        assertEquals("only the queue token remains", 1, lease.activeCount())

        // The confirm release listener drives the same drain entry; a dismiss
        // notification for the hidden card stands in for that release here.
        dismissCard("p-f1")

        assertEquals(listOf("p-f1", "p-f1"), presenter.shown.map { it.cardId })
        assertEquals(1, lease.activeCount())

        dismissCard("p-f1")
        assertEquals(0, lease.activeCount())
    }

    // --- FIFO / no cap ---

    @Test
    fun `forty queued cards drain in FIFO order with no artificial cap`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        val ids = (1..40).map { "w-f$it" }
        ids.forEach { id ->
            assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, weatherCard(id)))
        }
        assertTrue(presenter.shown.isEmpty())

        sessions.cancel()
        ids.forEach { id ->
            assertEquals(id, presenter.shown.last().cardId)
            dismissCard(id)
        }

        assertEquals(ids, presenter.shown.map { it.cardId })
        assertEquals(0, lease.activeCount())
    }

    // --- drain failure handling ---

    @Test
    fun `presenter unavailable at drain drops the queued card, releases refs and continues`() {
        val ref = registerPlaceRef()
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        assertEquals(
            CardDisposition.QUEUED,
            arbiter.publishCard(presenter, placeCallCard("p-d1", ref)),
        )
        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, weatherCard("w-d1")))
        presenter.available = false

        sessions.cancel()

        assertTrue("unavailable presenter shows nothing", presenter.shown.isEmpty())
        assertFalse("dead queued ref must be dropped", dispatchers.placeCalls.isRefLive(ref, atMs = nowMs))
        assertEquals(0, lease.activeCount())
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `show returning false at drain drops that card once and the next card still attempts`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        arbiter.publishCard(presenter, weatherCard("w-s1"))
        arbiter.publishCard(presenter, weatherCard("w-s2"))
        presenter.showResult = false

        sessions.cancel()

        assertEquals(2, presenter.showCalls)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `throwing show at drain drops that card once without looping`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        arbiter.publishCard(presenter, weatherCard("w-t1"))
        arbiter.publishCard(presenter, weatherCard("w-t2"))
        presenter.showThrows = IllegalStateException("window gone")

        sessions.cancel()

        assertEquals(2, presenter.showCalls)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `foreground taken during a direct show requeues the card at the front and hides it`() {
        var armed = true
        presenter.onShow = {
            if (armed) {
                armed = false
                arbiter.beginChoicePresentation("race-choice")
            }
        }
        val card = placeCard("p-race")

        val result = arbiter.publishCard(presenter, card)

        assertEquals(CardDisposition.QUEUED, result)
        assertEquals(listOf("p-race"), presenter.hidden)
        assertEquals("queue token retained after mid-show preemption", 1, lease.activeCount())

        presenter.onShow = null
        arbiter.onChoiceEnded("race-choice")

        assertEquals(listOf("p-race", "p-race"), presenter.shown.map { it.cardId })
        assertEquals(1, lease.activeCount())
        dismissCard("p-race")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `foreground taken during drain show keeps the head entry and its queue token`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        arbiter.publishCard(presenter, placeCard("p-drain-race"))
        var armed = true
        presenter.onShow = {
            if (armed) {
                armed = false
                arbiter.beginChoicePresentation("drain-race")
            }
        }

        sessions.cancel()

        assertEquals(listOf("p-drain-race"), presenter.hidden)
        assertEquals("head entry keeps its queue token", 1, lease.activeCount())

        presenter.onShow = null
        arbiter.onChoiceEnded("drain-race")

        assertEquals(listOf("p-drain-race", "p-drain-race"), presenter.shown.map { it.cardId })
        dismissCard("p-drain-race")
        assertEquals(0, lease.activeCount())
    }

    // --- automation origin ---

    @Test
    fun `automation origin publish is unavailable and never shows queues or leases`() = runTest {
        val result = lease.asAutomationOrigin {
            arbiter.publishCard(presenter, placeCard("p-auto"))
        }

        assertEquals(CardDisposition.UNAVAILABLE, result)
        assertEquals(0, presenter.showCalls)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `automation origin choice and confirm hooks do nothing`() = runTest {
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, placeCard("p-auto2")))

        val began = lease.asAutomationOrigin { arbiter.beginChoicePresentation("auto-choice") }
        lease.asAutomationOrigin { arbiter.onConfirmForeground() }

        assertFalse(began)
        assertTrue("visible card must stay put", presenter.hidden.isEmpty())
        assertTrue(arbiter.canShow())
        dismissCard("p-auto2")
        assertEquals(0, lease.activeCount())
    }

    // --- lock discipline ---

    @Test
    fun `presenter callbacks may re-enter the broker and lease without deadlock`() {
        presenter.onShow = {
            arbiter.canShow()
            lease.activeCount()
        }
        presenter.onHide = {
            arbiter.canShow()
            lease.activeCount()
        }

        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, placeCard("p-lock")))
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        sessions.cancel()

        assertEquals(listOf("p-lock", "p-lock"), presenter.shown.map { it.cardId })
        dismissCard("p-lock")
        assertEquals(0, lease.activeCount())
    }

    // --- call-ref survival ---

    @Test
    fun `queued call card keeps its pending ref live and exempt while waiting, visible ref not exempt as queued`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        assertEquals(CardDisposition.QUEUED, arbiter.publishCard(presenter, placeCallCard("p-call", ref)))

        assertTrue(dispatchers.placeCalls.isRefLive(ref, atMs = nowMs))
        assertTrue(arbiter.exemptQueuedRefs().contains(ref))
        assertTrue(arbiter.exemptRefsForIncoming(placeCard("p-other")).contains(ref))
        // N4: with an incoming Call card the exemption is the union — the incoming
        // card's own ref plus every queued card's ref.
        val incomingRef = registerPlaceRef(name = "Кофейня")
        val exempt = arbiter.exemptRefsForIncoming(placeCallCard("p-incoming", incomingRef))
        assertTrue("incoming call ref is exempt", exempt.contains(incomingRef))
        assertTrue("queued ref stays exempt beside an incoming call card", exempt.contains(ref))
        assertTrue(dispatchers.starter.calls.isEmpty())

        sessions.cancel()

        assertEquals(listOf("p-call"), presenter.shown.map { it.cardId })
        assertTrue("no same-turn dial from queue or drain", dispatchers.starter.calls.isEmpty())
        assertFalse("visible card's own ref is not a queued exemption", arbiter.exemptQueuedRefs().contains(ref))
        assertTrue(dispatchers.placeCalls.isRefLive(ref, atMs = nowMs))

        dismissCard("p-call")
        assertTrue("pending confirmation survives card dismissal", dispatchers.placeCalls.hasPending(atMs = nowMs))
    }

    @Test
    fun `protected tap ref is exempt from queued-ref clears while live`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        assertEquals(CardDisposition.SHOWN, arbiter.publishCard(presenter, placeCallCard("p-prot", ref)))

        arbiter.protectCallRef(CardAction.Call(ref))

        assertTrue(arbiter.exemptQueuedRefs().contains(ref))
        assertTrue(arbiter.exemptRefsForIncoming(placeCard("p-next")).contains(ref))
        dispatchers.placeCalls.clearPendingExcept(arbiter.exemptQueuedRefs())
        assertTrue(dispatchers.placeCalls.hasPending(atMs = nowMs))
    }

    @Test
    fun `dead queued ref drops only its own card and a newer pending survives`() {
        val refA = registerPlaceRef(name = "Аптека Б")
        seedPlacePending(refA, query = "Аптека Б")
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        assertEquals(
            CardDisposition.QUEUED,
            arbiter.publishCard(presenter, placeCallCard("p-dead", refA)),
        )
        // A newer pending for a different ref replaces (and kills) refA.
        val refB = registerPlaceRef(name = "Кофейня")
        seedPlacePending(refB, query = "Кофейня")
        assertFalse(dispatchers.placeCalls.isRefLive(refA, atMs = nowMs))

        sessions.cancel()

        assertTrue("dead-ref card must be dropped before show", presenter.shown.isEmpty())
        assertTrue("newer pending must survive the dead card drop", dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertTrue(dispatchers.placeCalls.isRefLive(refB, atMs = nowMs))
        assertEquals(1, lease.activeCount()) // only the surviving pending lease
    }

    @Test
    fun `clearPendingExcept preserves an exempt pending and otherwise clears it with its lease`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        val before = lease.activeCount()

        dispatchers.placeCalls.clearPendingExcept(setOf(ref))
        assertTrue(dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertEquals(before, lease.activeCount())

        dispatchers.placeCalls.clearPendingExcept(emptySet())
        assertFalse(dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertFalse(dispatchers.placeCalls.isRefLive(ref, atMs = nowMs))
        assertEquals(before - 1, lease.activeCount())
    }

    @Test
    fun `dropQueuedRef clears pending only when the pending carries that ref`() {
        val refA = registerPlaceRef(name = "Аптека Б")
        seedPlacePending(refA, query = "Аптека Б")
        val refB = registerPlaceRef(name = "Кофейня")

        dispatchers.placeCalls.dropQueuedRef(refB, atMs = nowMs)

        assertTrue("unrelated ref drop must keep the pending", dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertFalse(dispatchers.placeCalls.isRefLive(refB, atMs = nowMs))

        dispatchers.placeCalls.dropQueuedRef(refA, atMs = nowMs)

        assertFalse(dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertEquals(0, lease.activeCount())
    }

    // U2 symmetric pair on the contact dispatcher: same queue-ref contract, separate store.
    @Test
    fun `contact clearPendingExcept preserves an exempt pending and otherwise clears it with its lease`() {
        val ref = registerContactRef()
        seedContactPending(ref)
        val before = lease.activeCount()
        assertTrue(dispatchers.contactCalls.isRefLive(ref, atMs = nowMs))

        dispatchers.contactCalls.clearPendingExcept(setOf(ref))
        assertTrue(dispatchers.contactCalls.hasPending(atMs = nowMs))
        assertEquals(before, lease.activeCount())

        dispatchers.contactCalls.clearPendingExcept(emptySet())
        assertFalse(dispatchers.contactCalls.hasPending(atMs = nowMs))
        assertFalse(dispatchers.contactCalls.isRefLive(ref, atMs = nowMs))
        assertEquals(before - 1, lease.activeCount())
    }

    @Test
    fun `contact dropQueuedRef clears pending only when the pending carries that ref`() {
        val refA = registerContactRef(name = "Маша")
        seedContactPending(refA, name = "Маша")
        val refB = registerContactRef(name = "Петя")

        dispatchers.contactCalls.dropQueuedRef(refB, atMs = nowMs)

        assertTrue("unrelated ref drop must keep the pending", dispatchers.contactCalls.hasPending(atMs = nowMs))
        assertFalse(dispatchers.contactCalls.isRefLive(refB, atMs = nowMs))

        dispatchers.contactCalls.dropQueuedRef(refA, atMs = nowMs)

        assertFalse(dispatchers.contactCalls.hasPending(atMs = nowMs))
        assertEquals(0, lease.activeCount())
    }

    // --- held-for-speech cards ---

    @Test
    fun `held card takes a queue lease without showing and release shows it in place of the token`() {
        val card = placeCard("p-held")

        assertEquals(CardDisposition.DEFERRED, arbiter.holdCard(presenter, card, holdId = 7L, acceptedEpoch = 0L))
        assertTrue(presenter.shown.isEmpty())
        assertEquals("held card owns the queue lease", 1, lease.activeCount())
        // generation() counts effective lease operations: one acquire for the hold token.
        val genAfterHold = lease.generation()

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertEquals(listOf(card), presenter.shown)
        assertEquals("queue token released, presenter card lease held", 1, lease.activeCount())
        // Exactly two effective operations on release: queue token released, presenter
        // `card:<id>` lease acquired by the actionable show. No double release.
        assertEquals(genAfterHold + 2, lease.generation())

        dismissCard("p-held")
        assertEquals(0, lease.activeCount())
        assertEquals(genAfterHold + 3, lease.generation())
    }

    @Test
    fun `holding with an unavailable presenter is unavailable and leases nothing`() {
        presenter.available = false

        assertEquals(
            CardDisposition.UNAVAILABLE,
            arbiter.holdCard(presenter, weatherCard("w-held"), holdId = 7L, acceptedEpoch = 0L),
        )
        assertEquals(0, lease.activeCount())
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `holding under an automation origin is unavailable and leases nothing`() = runTest {
        val result = lease.asAutomationOrigin {
            arbiter.holdCard(presenter, weatherCard("w-auto-held"), holdId = 7L, acceptedEpoch = 0L)
        }

        assertEquals(CardDisposition.UNAVAILABLE, result)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `releaseHeld touches only entries of its hold accepted before the epoch`() {
        arbiter.holdCard(presenter, weatherCard("w-epoch"), holdId = 7L, acceptedEpoch = 1L)
        arbiter.holdCard(presenter, weatherCard("w-other"), holdId = 8L, acceptedEpoch = 0L)

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertTrue("accepted at the epoch itself is not before it", presenter.shown.isEmpty())
        assertEquals(2, lease.activeCount())

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 2L)

        assertEquals(listOf("w-epoch"), presenter.shown.map { it.cardId })

        // The other hold's entry survived both releases untouched.
        arbiter.releaseHeld(holdId = 8L, upToEpoch = 1L)
        assertEquals(listOf("w-epoch", "w-other"), presenter.shown.map { it.cardId })

        dismissCard("w-other")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `releaseHeld shows held cards in acceptance order`() {
        arbiter.holdCard(presenter, weatherCard("w-h1"), holdId = 7L, acceptedEpoch = 0L)
        arbiter.holdCard(presenter, weatherCard("w-h2"), holdId = 7L, acceptedEpoch = 0L)
        arbiter.holdCard(presenter, weatherCard("w-h3"), holdId = 7L, acceptedEpoch = 0L)

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertEquals(listOf("w-h1", "w-h2", "w-h3"), presenter.shown.map { it.cardId })
    }

    @Test
    fun `discardHeld releases held leases and a later release shows nothing`() {
        arbiter.holdCard(presenter, weatherCard("w-doomed"), holdId = 7L, acceptedEpoch = 0L)
        assertEquals(1, lease.activeCount())

        arbiter.discardHeld(holdId = 7L)
        arbiter.releaseHeld(holdId = 7L, upToEpoch = Long.MAX_VALUE)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `held card released behind a choice foreground queues and drains after the choice ends`() {
        sessions.present("place", null, listOf(ChoiceOption("o1", "Depot, Riga")))
        val card = placeCard("p-held-queued")
        assertEquals(CardDisposition.DEFERRED, arbiter.holdCard(presenter, card, holdId = 7L, acceptedEpoch = 0L))

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertTrue("released behind a foreground it queues instead of showing", presenter.shown.isEmpty())
        assertEquals("choice lease + queue lease", 2, lease.activeCount())

        sessions.cancel()

        assertEquals(listOf(card), presenter.shown)
        assertEquals(1, lease.activeCount())
        dismissCard("p-held-queued")
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `held card whose presenter went away before release is dropped with its lease`() {
        arbiter.holdCard(presenter, weatherCard("w-gone"), holdId = 7L, acceptedEpoch = 0L)
        presenter.available = false

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
        assertEquals(0, presenter.showCalls)
    }

    @Test
    fun `held call refs are exempt like queued refs and a dead held ref drops only its card`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        assertEquals(
            CardDisposition.DEFERRED,
            arbiter.holdCard(presenter, placeCallCard("p-held-call", ref), holdId = 7L, acceptedEpoch = 0L),
        )
        assertTrue("held ref must be exempt from pending clears", arbiter.exemptQueuedRefs().contains(ref))
        assertTrue(arbiter.exemptRefsForIncoming(placeCard("p-next")).contains(ref))

        // A newer pending kills the held card's ref; releasing must drop only that card.
        val refB = registerPlaceRef(name = "Кофейня")
        seedPlacePending(refB, query = "Кофейня")
        assertFalse(dispatchers.placeCalls.isRefLive(ref, atMs = nowMs))
        // Pending-B lease + held queue token are the two active leases before release.
        assertEquals(2, lease.activeCount())

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertTrue("dead-ref held card must be dropped before show", presenter.shown.isEmpty())
        assertTrue("newer pending must survive the dead held drop", dispatchers.placeCalls.isRefLive(refB, atMs = nowMs))
        // The dropped held card's queue token is released (no leak); B's pending lease remains.
        assertEquals(1, lease.activeCount())
    }

    @Test
    fun `discarding a held call card drops its pending ref and lease`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        arbiter.holdCard(presenter, placeCallCard("p-held-drop", ref), holdId = 7L, acceptedEpoch = 0L)

        arbiter.discardHeld(holdId = 7L)

        assertFalse(dispatchers.placeCalls.hasPending(atMs = nowMs))
        assertFalse(arbiter.exemptQueuedRefs().contains(ref))
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `held informational card keeps its queue token as the visible lease until dismissed`() {
        val genBeforeHold = lease.generation()

        assertEquals(
            CardDisposition.DEFERRED,
            arbiter.holdCard(presenter, weatherCard("w-held-info"), holdId = 7L, acceptedEpoch = 0L),
        )
        assertEquals(genBeforeHold + 1, lease.generation())

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertEquals(listOf("w-held-info"), presenter.shown.map { it.cardId })
        assertEquals("retained queue token is the visible lease", 1, lease.activeCount())
        // Informational show retains the provided queue token: zero effective lease
        // operations during release (contrast the actionable swap: exactly two).
        assertEquals(genBeforeHold + 1, lease.generation())

        dismissCard("w-held-info")

        assertEquals(0, lease.activeCount())
        assertEquals(genBeforeHold + 2, lease.generation())
    }

    @Test
    fun `held card released against a refusing presenter fails and drops token and call ref`() {
        val ref = registerPlaceRef()
        seedPlacePending(ref)
        arbiter.holdCard(presenter, placeCallCard("p-held-failed", ref), holdId = 7L, acceptedEpoch = 0L)
        assertEquals("pending lease + held queue token", 2, lease.activeCount())
        val genAfterHold = lease.generation()
        presenter.showResult = false

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertEquals(1, presenter.showCalls)
        // FAILED releases the queue token and dropDeadRefs releases the pending lease;
        // the refusing presenter never acquires a card lease. Nothing leaks.
        assertEquals(0, lease.activeCount())
        assertEquals(genAfterHold + 2, lease.generation())
        assertFalse("failed release must drop the held call pending", dispatchers.placeCalls.hasPending(atMs = nowMs))
    }

    @Test
    fun `held card released against a throwing presenter fails once and releases its token exactly once`() {
        arbiter.holdCard(presenter, weatherCard("w-held-throws"), holdId = 7L, acceptedEpoch = 0L)
        val genAfterHold = lease.generation()
        presenter.showThrows = IllegalStateException("overlay gone")

        arbiter.releaseHeld(holdId = 7L, upToEpoch = 1L)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
        assertEquals(genAfterHold + 1, lease.generation())

        // A second release finds no held entry: no double release, no resurrection.
        arbiter.releaseHeld(holdId = 7L, upToEpoch = Long.MAX_VALUE)

        assertTrue(presenter.shown.isEmpty())
        assertEquals(0, lease.activeCount())
        assertEquals(genAfterHold + 1, lease.generation())
    }

    /**
     * Mimics the production overlay self-dismissal: the presenter releases its
     * own `card:<id>` lease slot first, then notifies the broker, which drains.
     */
    private fun dismissCard(cardId: String) {
        presenter.releaseSelf(cardId)
        arbiter.onCardDismissed(cardId)
    }

    // --- helpers ---

    private fun registerPlaceRef(name: String = "Аптека Б"): String =
        dispatchers.placeCalls.registerVerified(placeDetails(name), atMs = nowMs)!!

    private fun seedPlacePending(ref: String, query: String = "Аптека Б") {
        val pending = dispatchers.placeCalls.createPending(
            PlaceCallDispatcher.PendingRequest(
                candidate = PlaceCandidate(placeDetails(query), "osm", "$query, Мира 2"),
                query = query,
                city = null,
                turnId = 1L,
                ref = ref,
            ),
            atMs = nowMs,
        )
        checkNotNull(pending) { "seed pending must be created for a live ref" }
    }

    private fun registerContactRef(name: String = "Маша"): String =
        dispatchers.contactCalls.registerVerified(contact(name), atMs = nowMs)!!

    private fun seedContactPending(ref: String, name: String = "Маша") {
        val normalized = ContactNormalizer.normalizeNumber("+79161234562")
        val pending = dispatchers.contactCalls.createPending(
            ContactCallDispatcher.PendingRequest(
                contactId = 7L,
                name = name,
                normalizedPhones = listOf(normalized),
                keys = setOf(name.lowercase()),
                selectedIndex = null,
                turnId = 1L,
                ref = ref,
            ),
            atMs = nowMs,
        )
        checkNotNull(pending) { "seed pending must be created for a live ref" }
    }

    private fun contact(name: String) = Contact(
        id = 7L,
        name = name,
        phones = listOf(ContactPhone("+79161234562", ContactNormalizer.normalizeNumber("+79161234562"), 2)),
    )

    private fun placeDetails(name: String) = PlaceDetails(
        name = name,
        address = "Мира 2",
        lat = 55.752,
        lon = 37.61,
        hoursToday = "09:00–18:00",
        id = "osm:node/2",
        phone = "+7 (916) 123-45-62",
    )

    private fun weatherCard(id: String) = AssistantCard.Weather(
        cardId = id,
        location = "Riga",
        tempC = 18,
        feelsC = null,
        summary = "Clear",
        windMs = null,
        humidityPct = null,
        days = emptyList(),
    )

    private fun placeCard(id: String) = AssistantCard.Place(
        cardId = id,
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

    private fun placeCallCard(id: String, ref: String) = AssistantCard.Place(
        cardId = id,
        name = "Depot",
        address = null,
        hours = null,
        travelSeconds = null,
        travelMeters = null,
        travelBasis = null,
        source = "osm",
        destination = "Depot",
        actions = listOf(CardAction.Call(ref)),
    )

    private class FakeChoicePresenter : ChoicePresenter {
        override fun isAvailable(): Boolean = true
        override fun show(session: ChoiceSession): Boolean = true
        override fun hide(choiceId: String) = Unit
    }

    /** Presenter double mimicking the production overlay lease: actionable cards acquire on show. */
    private class LeaseCardPresenter(private val lease: SessionSurfaceLease) : CardPresenter {
        val shown = mutableListOf<AssistantCard>()
        val hidden = mutableListOf<String>()
        val activeCountsAtShow = mutableListOf<Int>()
        private val tokens = mutableMapOf<String, SessionSurfaceLease.Token>()

        var available = true
        var showResult = true
        var showThrows: Throwable? = null
        var showCalls = 0
        var onShow: (() -> Unit)? = null
        var onHide: (() -> Unit)? = null

        override fun isAvailable(): Boolean = available

        override fun show(card: AssistantCard): Boolean {
            showCalls++
            activeCountsAtShow += lease.activeCount()
            onShow?.invoke()
            showThrows?.let { throw it }
            shown += card
            if (showResult && card.actions.isNotEmpty()) {
                tokens[card.cardId] = lease.acquire("card:" + card.cardId)
            }
            return showResult
        }

        override fun hide(cardId: String) {
            onHide?.invoke()
            hidden += cardId
            tokens.remove(cardId)?.release()
        }

        /** Overlay self-dismissal releases the lease slot without a broker hide call. */
        fun releaseSelf(cardId: String) {
            tokens.remove(cardId)?.release()
        }
    }
}
