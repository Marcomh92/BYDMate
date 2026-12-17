package com.bydmate.app.ui.overlay

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.os.SystemClock
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.call.CallOutcome
import com.bydmate.app.agent.call.CallStarter
import com.bydmate.app.agent.call.CallStarterResolver
import com.bydmate.app.agent.call.ContactCallDispatcher
import com.bydmate.app.agent.call.ContactDialOutcome
import com.bydmate.app.agent.call.PlaceCallDispatcher
import com.bydmate.app.agent.call.PlaceDialOutcome
import com.bydmate.app.agent.contacts.Contact
import com.bydmate.app.agent.contacts.ContactNormalizer
import com.bydmate.app.agent.contacts.ContactPhone
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardSurfaceArbiter
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import com.bydmate.app.data.automation.ConfirmOverlayManager
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import com.bydmate.app.agent.place.PlaceCandidate
import com.bydmate.app.agent.place.PlaceCandidateStore
import com.bydmate.app.agent.place.PlaceDetails
import javax.inject.Inject
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.Proxy
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

/**
 * Behavioral pins for [CardOverlayManager]: attach/refusal, replacement, TTL auto-dismiss, hide,
 * re-anchor, action dispatch, close tap, and timer hygiene — through the real manager against a
 * Robolectric window, with private surface state read back via reflection.
 *
 * Adversary notes (T2 + risk override: a leaked timer or a stale dismiss kills the wrong card):
 * - show() must return true only when the card is really on screen; permission, missing geometry,
 *   cramped space, and a live choice session each refuse with a clean (null) surface.
 * - the arbiter refusal (U2) returns false WITHOUT dismissing the stale card: a refused
 *   replacement never destroys the card already on screen.
 * - replacement restarts the countdown for the new id; the old id's timer/task must never touch
 *   the replacement (re-armed timer + id-guarded dismiss). The exact posted delay
 *   (card.ttlMs) is pinned by inspecting the main looper queue for the captured task.
 * - attach/update failures are contained: a throwing WindowManager behind a ContextWrapper
 *   makes show() report false with a clean surface on addView failure, and a failed
 *   updateViewLayout is swallowed with the card staying live — on both the main thread and
 *   the background latch path.
 * - hide()/close/TTL/un-anchor all cancel the timer: invoking a captured auto-hide task after
 *   each exit path must be a silent no-op, never a crash or a kill of a newer card. Interval looper
 *   idles are avoided while compose frames are in flight because Robolectric can run future tasks
 *   during them; TTL fire paths are driven by running the captured task directly.
 * - the close ✕ and action taps run through closeCard/dispatchAction (invoked here directly —
 *   there is no compose-test dependency; the compose wiring itself is pinned in
 *   CardOverlayFlagsTest); a throwing subscriber must still dismiss, as must a tap with no
 *   subscriber wired yet.
 * - show() from a background thread waits on the main-looper latch and reports the attach
 *   result; the tests rendezvous on thread start, pump the main looper with yields until the
 *   posted attach runs, and pin the latched result (lingering state is owned by the
 *   main-thread success test). Production releases the latch after ATTACH_TIMEOUT_MS (500 ms),
 *   so the pump must run promptly — no sleeps on the pump path.
 * - Reflection into private state (state/window/autoHide, closeCard/dispatchAction,
 *   SurfaceState.card, WindowHandle.params) is a pragmatic compromise with no production hook:
 *   these names must move together with CardOverlayManager renames.
 * Consciously skipped: forcing removeView to throw (destroy swallows it by contract, and the
 * teardown exercises detach on every test); re-pinning compose content rendering
 * (no compose-test on the classpath).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@Suppress("LargeClass") // one Robolectric harness drives attach, lifecycle and lease-pin scenarios side by side
class CardOverlayManagerTest {

    private lateinit var app: Context
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var manager: CardOverlayManager

    // Every manager constructed by a test registers here so tearDown can detach its card:
    // locally built managers (wrapped/leased/bare) otherwise leak attached ViewRoots into
    // later tests sharing the Robolectric sandbox (observed order-dependent flake).
    private val createdManagers = mutableListOf<CardOverlayManager>()

    @Before
    fun setUp() {
        createdManagers.clear()
        app = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        sessions = ChoiceSessionManager(FakeChoicePresenter(), ChoiceClock { 0L }, ChoiceSelectionBridge(ChoiceClock { 0L }))
        manager = CardOverlayManager(app, newArbiter())
        createdManagers += manager
        manager.onAnchor(geometry())
    }

    /** Real broker arbiter wired so [sessions] presents take choice foreground under U2. */
    private fun newArbiter(): CardSurfaceArbiter {
        val arbiter = testCardSurfaceArbiter()
        sessions.injectSurfaceArbiter(arbiter)
        return arbiter
    }

    @After
    fun tearDown() {
        ConfirmOverlayManager.clearSurfaceListeners()
        createdManagers.forEach { m ->
            runCatching { activeCardId(m)?.let { m.hide(it) } }
        }
        // The no-permission test flips this static shadow flag; restore it so later classes
        // in the same sandbox do not inherit a refused-overlay world.
        ShadowSettings.setCanDrawOverlays(true)
        ShadowLooper.idleMainLooper(1, TimeUnit.HOURS)
    }

    @Test fun `show with permission geometry and space attaches the card and reports true`() {
        assertTrue(manager.isAvailable())

        assertTrue(manager.show(weatherCard("ok-1")))

        assertEquals("ok-1", activeCardId())
        assertNotNull(windowParams())
        assertNotNull("a live card must hold its auto-hide timer", autoHideTask())
        assertTrue(activeMaxHeight() > 0)
    }

    @Test fun `show without the overlay permission refuses and stays clean`() {
        ShadowSettings.setCanDrawOverlays(false)

        assertFalse(manager.isAvailable())
        assertFalse(manager.show(weatherCard("noperm-1")))

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `show while the assistant overlay is hidden refuses`() {
        val bare = CardOverlayManager(app, newArbiter())
        createdManagers += bare

        assertFalse("no geometry anchor yet — nothing to dock under", bare.show(weatherCard("noanchor-1")))

        assertNull(activeCardId(bare))
        assertNull(windowParams(bare))
    }

    @Test fun `show with too little remaining space refuses`() {
        manager.onAnchor(geometry(app.resources.displayMetrics.heightPixels - 10))

        assertFalse(manager.show(weatherCard("cramped-1")))

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `arbiter refusal reports false without dismissing the stale card`() {
        assertTrue(manager.show(weatherCard("stale-9")))
        sessions.present("poi", null, listOf(ChoiceOption("o1", "Кафе")))

        assertFalse(manager.show(weatherCard("blocked-9")))

        assertEquals(
            "a refused replacement must not destroy the card already on screen",
            "stale-9",
            activeCardId(),
        )
        assertNotNull(windowParams())
        assertNotNull(autoHideTask())
    }

    @Test fun `an addView failure reports false and leaves a clean surface`() {
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = true, throwOnUpdate = false),
            newArbiter(),
        )
        createdManagers += wrapped
        wrapped.onAnchor(geometry())

        assertFalse(wrapped.show(weatherCard("addfail-1")))

        assertNull(activeCardId(wrapped))
        assertNull(windowParams(wrapped))
        assertNull(autoHideTask(wrapped))
    }

    @Test fun `an updateViewLayout failure is swallowed and the card stays live`() {
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = false, throwOnUpdate = true),
            newArbiter(),
        )
        createdManagers += wrapped
        wrapped.onAnchor(geometry())
        assertTrue(wrapped.show(weatherCard("updatefail-1", ttlMs = 60_000L)))
        val timer = autoHideTask(wrapped) ?: error("a live card must hold its auto-hide timer")

        wrapped.onAnchor(geometry(app.resources.displayMetrics.heightPixels / 4).copy(x = 120))

        assertEquals("updatefail-1", activeCardId(wrapped))
        assertNotNull("the window handle survives a failed update", windowParams(wrapped))
        assertSame("the timer survives a failed update", timer, autoHideTask(wrapped))
        timer.run()
        assertNull(activeCardId(wrapped))
    }

    @Test fun `a new card replaces the previous one and restarts the countdown`() {
        assertTrue(manager.show(weatherCard("first-1", ttlMs = 5_000L)))
        val firstTimer = autoHideTask() ?: error("the first card must arm its timer")

        assertTrue(manager.show(weatherCard("second-1", ttlMs = 60_000L)))
        val secondTimer = autoHideTask() ?: error("the replacement must arm its own timer")

        assertEquals("second-1", activeCardId())
        assertNotSame("the replacement must re-arm the countdown, not reuse the old timer", firstTimer, secondTimer)
        assertNotNull(windowParams())
        firstTimer.run()
        assertEquals("the old card's timer firing late must not kill the replacement", "second-1", activeCardId())
        assertNotNull(windowParams())
        secondTimer.run()
        assertNull("the replacement's own timer must dismiss it", activeCardId())
        assertNull(autoHideTask())
    }

    @Test fun `ttl auto-dismiss removes the card and a later card can attach`() {
        assertTrue(manager.show(weatherCard("ttl-1", ttlMs = 5_000L)))
        val timer = autoHideTask() ?: error("a live card must hold its auto-hide timer")

        timer.run()

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull("the fired timer must be released", autoHideTask())
        assertTrue(manager.show(weatherCard("ttl-2")))
        assertEquals("ttl-2", activeCardId())
    }

    @Test fun `the armed timer carries the card ttl as its posted delay`() {
        assertTrue(manager.show(weatherCard("ttl-exact-1", ttlMs = 42_000L)))
        val timer = autoHideTask() ?: error("a live card must hold its auto-hide timer")

        assertEquals(
            "the auto-hide must be posted with card.ttlMs, not a hardcoded delay",
            42_000L,
            postedDelayOf(timer),
        )
        timer.run()
        assertNull(activeCardId())
    }

    @Test fun `hide cancels the timer and leaves nothing behind`() {
        assertTrue(manager.show(weatherCard("leak-1", ttlMs = 5_000L)))

        manager.hide("leak-1")

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
        ShadowLooper.idleMainLooper(60_000, TimeUnit.MILLISECONDS)
        assertNull("a leaked timer firing late must not corrupt the empty surface", activeCardId())
        assertTrue(manager.show(weatherCard("leak-2")))
    }

    @Test fun `hide for an unknown id is a no-op and the live timer survives`() {
        assertTrue(manager.show(weatherCard("keep-1", ttlMs = 8_000L)))
        val live = autoHideTask() ?: error("a live card must hold its auto-hide timer")

        manager.hide("ghost-1")

        assertEquals("keep-1", activeCardId())
        assertSame("a hide for another id must not re-arm the timer", live, autoHideTask())
        live.run()
        assertNull("the surviving timer must still dismiss the live card", activeCardId())
    }

    @Test fun `losing the anchor dismisses the card and cancels its timer`() {
        assertTrue(manager.show(weatherCard("unanchor-1", ttlMs = 5_000L)))

        manager.onAnchor(null)

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `re-anchor moves the window without restarting the countdown`() {
        assertTrue(manager.show(weatherCard("move-1", ttlMs = 15_000L)))
        val timer = autoHideTask() ?: error("a live card must hold its auto-hide timer")
        val movedGeometry = geometry(app.resources.displayMetrics.heightPixels / 4).copy(x = 120)

        manager.onAnchor(movedGeometry)

        val moved = windowParams()
        val expected = computeCardLayout(
            movedGeometry,
            app.resources.displayMetrics.widthPixels,
            app.resources.displayMetrics.density,
        ) ?: error("the moved geometry must have room for the card")
        assertNotNull(moved)
        assertEquals(expected.x, moved!!.x)
        assertEquals(expected.y, moved.y)
        assertEquals("move-1", activeCardId())
        assertSame("re-anchor must not re-arm the countdown", timer, autoHideTask())
        timer.run()
        assertNull("the card must die on its original countdown, not a restarted one", activeCardId())
        assertNull(autoHideTask())
    }

    @Test fun `re-anchor into cramped space dismisses the card`() {
        assertTrue(manager.show(weatherCard("squeeze-1")))

        manager.onAnchor(geometry(app.resources.displayMetrics.heightPixels - 10))

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `action dispatch notifies the subscriber then dismisses`() {
        val action = CardAction.StartRoute("Кафе, ул. Ленина, 1")
        assertTrue(manager.show(placeCard("act-1", actions = arrayOf(action))))
        val received = mutableListOf<CardAction>()
        manager.onAction = { received.add(it) }

        invokePrivate("dispatchAction", action)

        assertEquals(listOf(action), received)
        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `a throwing subscriber still dismisses the card`() {
        assertTrue(manager.show(placeCard("act-2", actions = arrayOf(CardAction.AddStop("Остановка")))))
        var invoked = false
        manager.onAction = { invoked = true; throw UnsupportedOperationException("subscriber boom") }

        invokePrivate("dispatchAction", CardAction.AddStop("Остановка"))

        assertTrue("the subscriber must still have run", invoked)
        assertNull("the card must dismiss even when the subscriber throws", activeCardId())
        assertNull(windowParams())
    }

    @Test fun `action dispatch with no subscriber still dismisses the card`() {
        assertTrue(manager.show(placeCard("act-3", actions = arrayOf(CardAction.StartRoute("Депо")))))
        manager.onAction = null

        invokePrivate("dispatchAction", CardAction.StartRoute("Депо"))

        assertNull("a tap before the voice layer wires the callback must still dismiss", activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    // --- place-call pending lifecycle (U2-CORE two-step calling) ---
    // Production creates the pending record BEFORE the card is published (the flow's
    // beforePublish callback). These tests seed it post-show to simulate a pending record
    // left over from an earlier card: attach() clears stale pending on replacement EXCEPT
    // the incoming card's own Call/CallContact ref, which is exempted.

    @Test fun `call action tap keeps the verified ref consumable after the card dismisses`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = placeCallDispatcher(starter)
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("calltap-1")))
        val ref = seedPending(dispatcher)
        val received = mutableListOf<CardAction>()
        manager.onAction = { received.add(it) }

        invokePrivate("dispatchAction", CardAction.Call(ref))

        assertEquals(listOf(CardAction.Call(ref)), received)
        assertNull("the card still dismisses on a Call tap", activeCardId())
        assertNull(windowParams())
        // The opaque ref survived dismissal for the executor coroutine to consume exactly once.
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 0L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 0L))
    }

    @Test fun `non-call action tap clears the pending place confirmation and its lease`() {
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(CountingCallStarter())
            .also { it.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("calltap-2")))
        seedPending(dispatcher)
        assertTrue("seeded pending must be live before the tap", dispatcher.hasPending(atMs = 0L))
        assertEquals("the pending confirmation holds its own lease", 1, coordinator.activeCount())

        invokePrivate("dispatchAction", CardAction.StartRoute("Кафе, ул. Ленина, 1"))

        assertNull(activeCardId())
        assertFalse("a non-Call tap must drop the pending confirmation", dispatcher.hasPending(atMs = 0L))
        assertNull(dispatcher.matchPending("Кафе", null, turnId = 2L, atMs = 0L))
        assertEquals("clearing the pending confirmation must release its lease (no leak)", 0, coordinator.activeCount())
    }

    @Test fun `auto-hide timeout keeps the pending place confirmation usable for a later spoken confirmation`() = runTest {
        val starter = CountingCallStarter()
        var leaseNowMs = 0L
        val coordinator = SessionSurfaceLease(ChoiceClock { leaseNowMs })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callttl-1", ttlMs = 5_000L, CardAction.Call("place-call-x"))))
        seedPending(dispatcher)
        assertEquals("card lease + pending-call lease", 2, coordinator.activeCount())
        val timer = autoHideTask() ?: error("a live card must hold its auto-hide timer")

        timer.run()

        assertNull(activeCardId())
        assertNull(autoHideTask())
        assertEquals(
            "auto-hide releases only the card lease; the pending lease must survive",
            1,
            coordinator.activeCount(),
        )
        assertTrue("the pending confirmation must survive the card auto-hide", dispatcher.hasPending(atMs = 0L))
        // The surviving pending lease is itself bounded at the dispatcher's 60 s TTL on the
        // coordinator clock: still active at 59_999 ms, pruned at 60_000 ms — independently
        // of the dispatcher's own record TTL (still live at atMs=0 below).
        leaseNowMs = 59_999L
        assertEquals("pending lease must still be active just inside its TTL", 1, coordinator.activeCount())
        leaseNowMs = 60_000L
        assertEquals("pending lease must expire at its 60 s TTL", 0, coordinator.activeCount())
        assertFalse("no surface may remain leased past the pending TTL", coordinator.isActive())
        assertTrue("dispatcher record TTL is independent of the lease clock", dispatcher.hasPending(atMs = 0L))
        leaseNowMs = 59_999L
        // A later-turn spoken confirmation inside the 60 s pending TTL dials exactly once,
        // without a second confirmation prompt.
        val match = dispatcher.matchPending("Кафе", null, turnId = 2L, atMs = 59_999L)
        assertNotNull("the surviving pending must still match in a later turn", match)
        assertTrue("a strictly later turn may dial", match!!.canDial)
        assertEquals(PlaceDialOutcome.Started, dispatcher.confirmPending(match.pending, atMs = 59_999L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(PlaceDialOutcome.AlreadyConsumed, dispatcher.confirmPending(match.pending, atMs = 59_999L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals("confirming must release the pending lease", 0, coordinator.activeCount())
        assertFalse(dispatcher.hasPending(atMs = 59_999L))
    }

    @Test fun `replacement card clears the pending place confirmation and its lease`() {
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(CountingCallStarter())
            .also { it.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callrepl-1")))
        seedPending(dispatcher)
        assertTrue("seeded pending must be live before replacement", dispatcher.hasPending(atMs = 0L))
        assertEquals(1, coordinator.activeCount())

        assertTrue(manager.show(placeCard("callrepl-2")))

        assertEquals("callrepl-2", activeCardId())
        assertFalse("attaching a replacement card must drop the stale pending", dispatcher.hasPending(atMs = 0L))
        assertEquals("replacement must release the stale pending lease (no leak)", 0, coordinator.activeCount())
    }

    // Regression: the pending record is created for the incoming card before publish, so a
    // replacement whose Call action carries that pending's ref must exempt it from the
    // replacement clear — record, lease and ref all survive the handoff.
    @Test fun `replacement card carrying the pending Call ref exempts pending lease and ref`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callrefrepl-1")))
        val ref = seedPending(dispatcher)
        assertEquals("only the pending lease is held (first card has no actions)", 1, coordinator.activeCount())

        assertTrue(manager.show(placeCard("callrefrepl-2", actions = arrayOf(CardAction.Call(ref)))))

        assertEquals("callrefrepl-2", activeCardId())
        assertTrue("the exempted pending must survive replacement", dispatcher.hasPending(atMs = 0L))
        assertEquals("card lease + exempted pending lease", 2, coordinator.activeCount())
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 0L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals("dialling releases only the pending lease", 1, coordinator.activeCount())

        manager.hide("callrefrepl-2")
        assertEquals(0, coordinator.activeCount())
    }

    @Test fun `replacement card with a non-Call action clears the pending confirmation and its lease`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callnoncall-1")))
        val ref = seedPending(dispatcher)
        assertEquals(1, coordinator.activeCount())

        assertTrue(manager.show(placeCard("callnoncall-2", actions = arrayOf(CardAction.AddStop("Остановка")))))

        assertEquals("callnoncall-2", activeCardId())
        assertFalse("no ref is exempted by a non-Call action, so the pending is dropped", dispatcher.hasPending(atMs = 0L))
        assertEquals("only the replacement card lease remains", 1, coordinator.activeCount())
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 0L))
        assertTrue(starter.calls.isEmpty())

        manager.hide("callnoncall-2")
        assertEquals(0, coordinator.activeCount())
    }

    // --- contact-call pending lifecycle (U3 two-step contact calling) ---

    @Test fun `contact call tap keeps the verified ref consumable after the card dismisses`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = contactCallDispatcher(starter)
        manager.injectContactCalls(dispatcher)
        assertTrue(manager.show(contactCard("ctap-1")))
        val action = seedContactPending(dispatcher)
        val received = mutableListOf<CardAction>()
        manager.onAction = { received.add(it) }

        invokePrivate("dispatchAction", action)

        assertEquals(listOf(action), received)
        assertNull("the card still dismisses on a CallContact tap", activeCardId())
        assertNull(windowParams())
        // The opaque ref survived dismissal for the executor coroutine to consume exactly once.
        assertEquals(
            ContactDialOutcome.Started,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 0L),
        )
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(
            ContactDialOutcome.Expired,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 0L),
        )
    }

    @Test fun `non-call tap clears the pending contact confirmation but close keeps it usable`() = runTest {
        val starter = CountingCallStarter()
        val dispatcher = contactCallDispatcher(starter)
        manager.injectContactCalls(dispatcher)
        assertTrue(manager.show(contactCard("ctap-2")))
        seedContactPending(dispatcher)
        assertTrue("seeded pending must be live before the tap", dispatcher.hasPending(atMs = 0L))

        invokePrivate("dispatchAction", CardAction.StartRoute("Кафе, ул. Ленина, 1"))

        assertNull(activeCardId())
        assertFalse("a non-Call tap must drop the pending contact confirmation", dispatcher.hasPending(atMs = 0L))

        assertTrue(manager.show(contactCard("ctap-3")))
        val action = seedContactPending(dispatcher)
        invokePrivate("closeCard", "ctap-3")
        assertNull(activeCardId())
        assertTrue(
            "closing (✕) drops only the card: the pending contact confirmation must survive",
            dispatcher.hasPending(atMs = 0L),
        )
        // The surviving ref is still consumable exactly once after the close.
        assertEquals(
            ContactDialOutcome.Started,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 0L),
        )
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(
            ContactDialOutcome.Expired,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 0L),
        )
    }

    // Regression: same exemption as the place path — a replacement Contact card whose
    // CallContact action carries the pending record's ref must not clear that pending.
    @Test fun `replacement contact card carrying the pending CallContact ref exempts the pending`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = contactCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectContactCalls(dispatcher)
        assertTrue(manager.show(contactCard("crefrepl-1")))
        val action = seedContactPending(dispatcher)
        assertEquals("card lease (CallContact actions) + pending lease", 2, coordinator.activeCount())

        val replacement = contactCard("crefrepl-2").copy(
            actions = listOf(CardAction.CallContact(action.contactRef, 1)),
        )
        assertTrue(manager.show(replacement))

        assertEquals("crefrepl-2", activeCardId())
        assertTrue("the exempted contact pending must survive replacement", dispatcher.hasPending(atMs = 0L))
        assertEquals("card lease + exempted pending lease", 2, coordinator.activeCount())
        assertEquals(
            ContactDialOutcome.Started,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 0L),
        )
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(1, coordinator.activeCount())

        manager.hide("crefrepl-2")
        assertEquals(0, coordinator.activeCount())
    }

    @Test fun `auto-hide timeout keeps the pending contact confirmation usable for a later spoken confirmation`() = runTest {
        val starter = CountingCallStarter()
        var leaseNowMs = 0L
        val coordinator = SessionSurfaceLease(ChoiceClock { leaseNowMs })
        val dispatcher = contactCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectContactCalls(dispatcher)
        assertTrue(manager.show(contactCard("ctimeout-1")))
        val action = seedContactPending(dispatcher)
        assertTrue("seeded pending must be live before the timeout", dispatcher.hasPending(atMs = 0L))
        assertEquals("card lease (CallContact actions) + pending-call lease", 2, coordinator.activeCount())
        val timer = autoHideTask() ?: error("a live card must hold its auto-hide timer")

        timer.run()

        assertNull(activeCardId())
        assertEquals(
            "auto-hide releases only the card lease; the pending lease must survive",
            1,
            coordinator.activeCount(),
        )
        assertTrue(
            "auto-hide drops only the card: the pending contact confirmation must survive",
            dispatcher.hasPending(atMs = 0L),
        )
        // Same 60 s bound on the contact dispatcher's pending lease (coordinator clock).
        leaseNowMs = 59_999L
        assertEquals("pending lease must still be active just inside its TTL", 1, coordinator.activeCount())
        leaseNowMs = 60_000L
        assertEquals("pending lease must expire at its 60 s TTL", 0, coordinator.activeCount())
        assertFalse(coordinator.isActive())
        assertTrue("dispatcher record TTL is independent of the lease clock", dispatcher.hasPending(atMs = 0L))
        leaseNowMs = 59_999L
        // A later-turn spoken confirmation inside the 60 s pending TTL dials exactly once.
        val match = dispatcher.matchPending("Маша", "", turnId = 2L, atMs = 59_999L)
        assertNotNull("the surviving pending must still match in a later turn", match)
        assertTrue("a strictly later turn may dial", match!!.canDial)
        assertEquals(ContactDialOutcome.Started, dispatcher.confirmPending(match.pending, 2, atMs = 59_999L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals(ContactDialOutcome.AlreadyConsumed, dispatcher.confirmPending(match.pending, 2, atMs = 59_999L))
        assertEquals(listOf("+79161234562"), starter.calls)
        // The consumed ref/pending cannot be reused by a late card tap either.
        assertEquals(
            ContactDialOutcome.Expired,
            dispatcher.dialByRef(action.contactRef, action.phoneIndex, atMs = 59_999L),
        )
        assertFalse(dispatcher.hasPending(atMs = 59_999L))
    }

    @Test fun `close tap keeps the pending place confirmation consumable via its ref`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callclose-1")))
        val ref = seedPending(dispatcher)
        assertTrue("seeded pending must be live before the close tap", dispatcher.hasPending(atMs = 0L))
        assertEquals("only the pending lease is held (card has no actions)", 1, coordinator.activeCount())

        invokePrivate("closeCard", "callclose-1")

        assertNull(activeCardId())
        assertEquals("close must not release the pending lease", 1, coordinator.activeCount())
        assertTrue(
            "closing (✕) drops only the card: the pending place confirmation must survive",
            dispatcher.hasPending(atMs = 0L),
        )
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 0L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals("consuming the ref releases the pending lease", 0, coordinator.activeCount())
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 0L))
        assertFalse(dispatcher.hasPending(atMs = 0L))
    }

    @Test fun `losing the anchor keeps the pending place confirmation and its lease`() {
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(CountingCallStarter())
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callanchor-1", actions = arrayOf(CardAction.Call("place-call-x")))))
        seedPending(dispatcher)
        assertEquals("card lease + pending-call lease", 2, coordinator.activeCount())

        manager.onAnchor(null)

        assertNull(activeCardId())
        assertEquals(
            "geometry loss releases only the card lease; the pending lease must survive",
            1,
            coordinator.activeCount(),
        )
        assertTrue("the pending confirmation must survive geometry loss", dispatcher.hasPending(atMs = 0L))
        dispatcher.clearPending()
        assertEquals("an explicit cancel releases the surviving pending lease", 0, coordinator.activeCount())

        // The cramped-space branch is a separate dismiss call site in applyGeometry; pin it
        // the same way so it cannot grow its own clear-pending behaviour unnoticed.
        manager.onAnchor(geometry())
        assertTrue(manager.show(placeCard("callanchor-2", actions = arrayOf(CardAction.Call("place-call-x")))))
        seedPending(dispatcher)
        assertEquals("card lease + pending-call lease", 2, coordinator.activeCount())

        manager.onAnchor(geometry(app.resources.displayMetrics.heightPixels - 10))

        assertNull(activeCardId())
        assertEquals(
            "cramped geometry releases only the card lease; the pending lease must survive",
            1,
            coordinator.activeCount(),
        )
        assertTrue("the pending confirmation must survive cramped geometry", dispatcher.hasPending(atMs = 0L))
        dispatcher.clearPending()
        assertEquals("an explicit cancel releases the surviving pending lease", 0, coordinator.activeCount())
    }

    @Test fun `arbiter refusal keeps the pending place confirmation alive`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("callrefuse-1")))
        val ref = seedPending(dispatcher)
        assertEquals("only the pending lease is held (card has no actions)", 1, coordinator.activeCount())
        sessions.present("poi", null, listOf(ChoiceOption("o1", "Кафе")))

        assertFalse(manager.show(placeCard("callrefuse-2")))

        assertEquals(
            "a refused replacement keeps the stale card on screen (U2)",
            "callrefuse-1",
            activeCardId(),
        )
        assertEquals("refusal must not release the pending lease", 1, coordinator.activeCount())
        assertTrue(
            "a refused replacement keeps both the stale card and the pending confirmation",
            dispatcher.hasPending(atMs = 0L),
        )
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 0L))
        assertEquals(listOf("+79161234562"), starter.calls)
        assertEquals("consuming the ref releases the pending lease", 0, coordinator.activeCount())
    }

    @Test fun `addView failing replacement clears the pending confirmation and its lease`() = runTest {
        // Current production semantics, pinned as-is: attach() clears any pending call
        // BEFORE the window attach is attempted, so a replacement that fails at addView
        // still invalidates the prior pending confirmation (unlike the pre-attach refusals
        // above, which return earlier). The replacement below carries no Call action, so no
        // ref is exempted. If production moves the clear after a successful attach, this
        // test — not the code — is what must change deliberately.
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator) }
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = true, throwOnUpdate = false),
            newArbiter(),
        )
        createdManagers += wrapped
        wrapped.onAnchor(geometry())
        wrapped.injectPlaceCalls(dispatcher)
        val ref = seedPending(dispatcher)
        assertEquals("seeded pending holds its lease", 1, coordinator.activeCount())

        assertFalse(wrapped.show(placeCard("addfail-pending-1")))

        assertNull(activeCardId(wrapped))
        assertFalse(
            "attach clears pending before addView, so the failed replacement drops it",
            dispatcher.hasPending(atMs = 0L),
        )
        assertEquals("the dropped pending lease must not leak", 0, coordinator.activeCount())
        assertEquals(PlaceDialOutcome.Expired, dispatcher.dialByRef(ref, atMs = 0L))
        assertTrue(starter.calls.isEmpty())
    }

    @Test fun `show from a background thread attaches once the main looper runs`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val started = CountDownLatch(1)
            val pending = executor.submit(Callable {
                started.countDown()
                manager.show(weatherCard("bg-1"))
            })
            assertTrue("the background show must start", started.await(5, TimeUnit.SECONDS))
            // Pump the main looper until the posted attach runs and releases the latch. A pump
            // with live compose frames advances virtual time through the TTL and may dismiss the
            // card again, so only the latched result is pinned here: true proves attachSafely ran
            // the full attach on the main looper. Lingering state is owned by the main-thread
            // success test above.
            val deadlineMs = System.currentTimeMillis() + 5_000
            while (!pending.isDone && System.currentTimeMillis() < deadlineMs) {
                ShadowLooper.idleMainLooper()
                Thread.yield()
            }

            assertTrue(
                "the background show must have attached on the main looper and released the latch",
                pending.get(5, TimeUnit.SECONDS),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `a background-thread attach failure latches false and clears the surface`() {
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = true, throwOnUpdate = false),
            newArbiter(),
        )
        createdManagers += wrapped
        wrapped.onAnchor(geometry())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val started = CountDownLatch(1)
            val pending = executor.submit(Callable {
                started.countDown()
                wrapped.show(weatherCard("bgfail-1"))
            })
            assertTrue("the background show must start", started.await(5, TimeUnit.SECONDS))
            val deadlineMs = System.currentTimeMillis() + 5_000
            while (!pending.isDone && System.currentTimeMillis() < deadlineMs) {
                ShadowLooper.idleMainLooper()
                Thread.yield()
            }

            assertFalse("a failed background attach must latch false", pending.get(5, TimeUnit.SECONDS))
            assertNull(activeCardId(wrapped))
            assertNull(windowParams(wrapped))
            assertNull(autoHideTask(wrapped))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `close tap dismisses the active card and cancels its timer`() {
        assertTrue(manager.show(weatherCard("close-1", ttlMs = 5_000L)))
        // closeCard is what the compose onClose calls; null/stale ids must be safe no-ops.
        invokePrivate("closeCard", *arrayOf<Any?>(null))
        invokePrivate("closeCard", "ghost-9")
        assertEquals("close-1", activeCardId())

        invokePrivate("closeCard", "close-1")

        assertNull(activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
        ShadowLooper.idleMainLooper(30_000, TimeUnit.MILLISECONDS)
        assertTrue(manager.show(weatherCard("close-2")))
    }

    // --- session-lease pin (U4): an actionable card holds the lease only while visible ---

    private fun leasedManager(): Pair<CardOverlayManager, SessionSurfaceLease> {
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val leased = CardOverlayManager(app, newArbiter())
            .also { it.injectSurfaceLease(coordinator) }
        createdManagers += leased
        leased.onAnchor(geometry())
        return leased to coordinator
    }

    @Test fun `actionable card acquires the lease on show and releases it on hide`() {
        val (leased, coordinator) = leasedManager()

        assertTrue(leased.show(placeCard("lease-1", actions = arrayOf(CardAction.AddStop("Остановка")))))
        assertEquals(1, coordinator.activeCount())

        leased.hide("lease-1")
        assertEquals(0, coordinator.activeCount())
        assertNull(activeCardId(leased))
    }

    @Test fun `informational card acquires no lease while visible`() {
        val (leased, coordinator) = leasedManager()

        assertTrue(leased.show(weatherCard("lease-info-1")))

        assertEquals("lease-info-1", activeCardId(leased))
        assertEquals(0, coordinator.activeCount())
        leased.hide("lease-info-1")
        assertEquals(0, coordinator.activeCount())
    }

    @Test fun `replacing an actionable card keeps exactly one lease until the new card goes`() {
        val (leased, coordinator) = leasedManager()
        assertTrue(leased.show(placeCard("lease-repl-1", actions = arrayOf(CardAction.AddStop("А")))))
        assertEquals(1, coordinator.activeCount())

        assertTrue(leased.show(placeCard("lease-repl-2", actions = arrayOf(CardAction.AddStop("Б")))))
        assertEquals("replacement must not stack or drop the pin", 1, coordinator.activeCount())

        val timer = autoHideTask(leased) ?: error("the replacement must arm its timer")
        timer.run()
        assertEquals(0, coordinator.activeCount())
        assertNull(activeCardId(leased))
    }

    // Regression: the card lease is acquired unbounded — the card's own auto-hide TTL must
    // never let the coordinator lease expire underneath a still-visible card.
    @Test fun `actionable card lease is unbounded while the card stays visible`() {
        var leaseNowMs = 0L
        val coordinator = SessionSurfaceLease(ChoiceClock { leaseNowMs })
        val leased = CardOverlayManager(app, newArbiter())
            .also { it.injectSurfaceLease(coordinator) }
        createdManagers += leased
        leased.onAnchor(geometry())

        assertTrue(leased.show(placeCard("lease-unbounded-1", ttlMs = 15_000L, actions = arrayOf(CardAction.AddStop("Остановка")))))
        assertEquals(1, coordinator.activeCount())

        leaseNowMs = 120_000L
        assertEquals("the card lease must not expire at its display TTL", 1, coordinator.activeCount())
        assertEquals("lease-unbounded-1", activeCardId(leased))

        leased.hide("lease-unbounded-1")
        assertEquals(0, coordinator.activeCount())
    }

    @Test fun `actionable to actionable replacement beyond the display TTL never drops the lease`() {
        var leaseNowMs = 0L
        val coordinator = SessionSurfaceLease(ChoiceClock { leaseNowMs })
        val leased = CardOverlayManager(app, newArbiter())
            .also { it.injectSurfaceLease(coordinator) }
        createdManagers += leased
        leased.onAnchor(geometry())

        assertTrue(leased.show(placeCard("lease-handoff-1", ttlMs = 15_000L, actions = arrayOf(CardAction.AddStop("А")))))
        assertEquals(1, coordinator.activeCount())

        leaseNowMs = 120_000L
        assertTrue(leased.show(placeCard("lease-handoff-2", ttlMs = 15_000L, actions = arrayOf(CardAction.AddStop("Б")))))
        assertEquals("the replacement handoff keeps exactly one lease", 1, coordinator.activeCount())

        leaseNowMs = 240_000L
        assertEquals("still leased long past both display TTLs", 1, coordinator.activeCount())

        (autoHideTask(leased) ?: error("the replacement must arm its timer")).run()
        assertEquals(0, coordinator.activeCount())
        assertNull(activeCardId(leased))
    }

    @Test fun `surface lease and call dispatchers stay Hilt method-injected`() {
        listOf("injectSurfaceLease", "injectPlaceCalls", "injectContactCalls").forEach { name ->
            // Internal methods carry a mangled bytecode suffix — match on the stripped name.
            val method = CardOverlayManager::class.java.declaredMethods
                .single { it.name.substringBefore('$') == name }
            assertNotNull(
                "$name must stay @Inject so Hilt wires the lease slot and both dispatchers",
                method.getAnnotation(Inject::class.java),
            )
        }
    }

    @Test fun `replacing an actionable card with an informational one releases the lease`() {
        val (leased, coordinator) = leasedManager()
        assertTrue(leased.show(placeCard("lease-swap-1", actions = arrayOf(CardAction.AddStop("А")))))
        assertEquals(1, coordinator.activeCount())

        assertTrue(leased.show(weatherCard("lease-swap-2")))

        assertEquals("lease-swap-2", activeCardId(leased))
        assertEquals(0, coordinator.activeCount())
    }

    @Test fun `timeout close and throwing-subscriber dispatch each release the lease`() {
        val (leased, coordinator) = leasedManager()
        assertTrue(leased.show(placeCard("lease-ttl-1", actions = arrayOf(CardAction.AddStop("А")))))
        (autoHideTask(leased) ?: error("timer must be armed")).run()
        assertEquals("auto-hide timeout must release", 0, coordinator.activeCount())

        assertTrue(leased.show(placeCard("lease-close-1", actions = arrayOf(CardAction.AddStop("А")))))
        invokeOn(leased, "closeCard", "lease-close-1")
        assertEquals("close must release", 0, coordinator.activeCount())

        assertTrue(leased.show(placeCard("lease-throw-1", actions = arrayOf(CardAction.AddStop("А")))))
        leased.onAction = { throw UnsupportedOperationException("subscriber boom") }
        invokeOn(leased, "dispatchAction", CardAction.AddStop("А"))
        assertEquals("a throwing subscriber must still release", 0, coordinator.activeCount())
        assertNull(activeCardId(leased))
    }

    @Test fun `call tap releases only the card lease while the pending dispatch lease remains`() = runTest {
        val starter = CountingCallStarter()
        val coordinator = SessionSurfaceLease(ChoiceClock { 0L })
        val dispatcher = placeCallDispatcher(starter)
            .also { it.injectSurfaceLease(coordinator); manager.injectSurfaceLease(coordinator) }
        manager.injectPlaceCalls(dispatcher)
        assertTrue(manager.show(placeCard("lease-call-1", actions = arrayOf(CardAction.Call("place-call-x")))))
        assertEquals("the visible actionable card holds its lease", 1, coordinator.activeCount())
        val ref = seedPending(dispatcher)
        assertEquals("card lease + pending-call lease", 2, coordinator.activeCount())
        manager.onAction = {}

        invokePrivate("dispatchAction", CardAction.Call(ref))

        assertNull(activeCardId())
        assertEquals("the card lease is gone but the pending pin survives the tap", 1, coordinator.activeCount())
        assertEquals(PlaceDialOutcome.Started, dispatcher.dialByRef(ref, atMs = 0L))
        assertEquals("consuming the ref releases the pending pin", 0, coordinator.activeCount())
    }

    @Test fun `refused and failed attaches release or never take the lease`() {
        val (leased, coordinator) = leasedManager()
        assertTrue(leased.show(placeCard("lease-refused-1", actions = arrayOf(CardAction.AddStop("А")))))
        assertEquals(1, coordinator.activeCount())
        sessions.present("poi", null, listOf(ChoiceOption("o1", "Кафе")))

        assertFalse(leased.show(placeCard("lease-refused-2", actions = arrayOf(CardAction.AddStop("Б")))))
        assertEquals("arbiter refusal keeps the stale card and its lease (U2)", 1, coordinator.activeCount())
        assertEquals("lease-refused-1", activeCardId(leased))

        // Fresh arbiter with no live choice session: the wrapped manager must pass the
        // arbiter gate and actually reach the throwing addView (H1 regression guard).
        val wrappedCoordinator = SessionSurfaceLease(ChoiceClock { 0L })
        var addViewAttempted = false
        val wrapped = CardOverlayManager(
            throwingWindowContext(
                throwOnAddView = true,
                throwOnUpdate = false,
                onAddView = { addViewAttempted = true },
            ),
            testCardSurfaceArbiter(),
        ).also { it.injectSurfaceLease(wrappedCoordinator) }
        createdManagers += wrapped
        wrapped.onAnchor(geometry())

        assertFalse(
            wrapped.show(placeCard("lease-addfail-1", actions = arrayOf(CardAction.AddStop("А")))),
        )
        assertTrue("the attach must have reached the throwing addView, not an earlier gate", addViewAttempted)
        assertEquals("a failed attach must not leak a lease", 0, wrappedCoordinator.activeCount())
        assertNull(activeCardId(wrapped))
    }

    @Test fun `losing the anchor releases the lease`() {
        val (leased, coordinator) = leasedManager()
        assertTrue(leased.show(placeCard("lease-anchor-1", actions = arrayOf(CardAction.AddStop("А")))))
        assertEquals(1, coordinator.activeCount())

        leased.onAnchor(null)

        assertEquals(0, coordinator.activeCount())
        assertNull(activeCardId(leased))
    }

    private fun invokeOn(target: CardOverlayManager, name: String, vararg args: Any?) {
        val method = when (name) {
            "closeCard" -> CLOSE_METHOD
            "dispatchAction" -> DISPATCH_METHOD
            else -> error("unknown manager entry: $name")
        }
        method.invoke(target, *args)
    }

    private fun geometry(dialogBottomY: Int = -1): OverlayGeometry {
        val screenH = app.resources.displayMetrics.heightPixels
        val dialog = if (dialogBottomY < 0) (screenH / 4).coerceAtLeast(50) else dialogBottomY
        return OverlayGeometry(x = 24, pillBottomY = dialog / 2, dialogBottomY = dialog, screenHeightPx = screenH)
    }

    private fun weatherCard(id: String, ttlMs: Long = 15_000L) = AssistantCard.Weather(
        cardId = id,
        ttlMs = ttlMs,
        location = "Москва",
        tempC = 21,
        feelsC = 19,
        summary = "Ясно",
        windMs = 3,
        humidityPct = 40,
        days = emptyList(),
        actions = emptyList(),
    )

    private fun placeCard(id: String, ttlMs: Long = 15_000L, vararg actions: CardAction) = AssistantCard.Place(
        cardId = id,
        ttlMs = ttlMs,
        name = "Кафе",
        address = "ул. Ленина, 1",
        hours = "9:00–21:00",
        travelSeconds = 600,
        travelMeters = 2500,
        travelBasis = TravelBasis.ESTIMATE,
        source = "osm",
        destination = "Кафе, ул. Ленина, 1",
        actions = actions.toList(),
    )

    private fun placeCallDispatcher(starter: CountingCallStarter): PlaceCallDispatcher {
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        return PlaceCallDispatcher(resolver, PlaceCandidateStore()).apply { nowMs = { 0L } }
    }

    /**
     * Registers the card Call ref and stamps the pending confirmation, as the place-call flow
     * does before publish. Seeding after a show simulates a pending record from an earlier card.
     */
    private fun seedPending(dispatcher: PlaceCallDispatcher): String {
        val place = PlaceDetails(
            name = "Кафе",
            address = "ул. Ленина, 1",
            lat = 55.75,
            lon = 37.61,
            hoursToday = null,
            id = "osm:node/1",
            phone = "+7 (916) 123-45-62",
        )
        val ref = dispatcher.registerVerified(place, atMs = 0L)!!
        val created = dispatcher.createPending(
            PlaceCallDispatcher.PendingRequest(
                candidate = PlaceCandidate(place, "osm", "Кафе, ул. Ленина, 1"),
                query = "Кафе",
                city = null,
                turnId = 1L,
                ref = ref,
            ),
            atMs = 0L,
        )
        assertNotNull("seeded pending must be created for a dialable place", created)
        return ref
    }

    private fun contactCard(id: String) = AssistantCard.Contact(
        cardId = id,
        name = "Маша",
        photoUri = null,
        phones = listOf(
            AssistantCard.Contact.Phone("мобильный", "+79161234562", CardAction.CallContact("contact-call-1", 1)),
        ),
        addresses = emptyList(),
        emails = emptyList(),
        note = null,
        actions = listOf(CardAction.CallContact("contact-call-1", 1)),
    )

    private fun contactCallDispatcher(starter: CountingCallStarter): ContactCallDispatcher {
        val resolver = mockk<CallStarterResolver>()
        every { resolver.resolve() } returns starter
        return ContactCallDispatcher(resolver).apply { nowMs = { 0L } }
    }

    /** Registers a per-phone CallContact ref and stamps the pending confirmation, as the contact flow does. */
    private fun seedContactPending(dispatcher: ContactCallDispatcher): CardAction.CallContact {
        val contact = Contact(
            id = 3L,
            name = "Маша",
            phones = listOf(
                ContactPhone("+79161234561", ContactNormalizer.normalizeNumber("+79161234561"), 2),
                ContactPhone("+79161234562", ContactNormalizer.normalizeNumber("+79161234562"), 2),
            ),
        )
        val ref = dispatcher.registerVerified(contact, atMs = 0L)!!
        val created = dispatcher.createPending(
            ContactCallDispatcher.PendingRequest(
                contactId = contact.id,
                name = contact.name,
                normalizedPhones = contact.phones.map { it.normalized },
                keys = setOf("маша"),
                selectedIndex = 1,
                turnId = 1L,
                ref = ref,
            ),
            atMs = 0L,
        )
        assertNotNull("seeded pending must be created for a dialable contact", created)
        return CardAction.CallContact(ref, 2)
    }

    private fun activeCardId(m: CardOverlayManager = manager): String? {
        val surface = (STATE_FIELD.get(m) as StateFlow<*>).value ?: return null
        val card = surface.javaClass.getDeclaredField("card").apply { isAccessible = true }.get(surface)
        return (card as AssistantCard).cardId
    }

    private fun activeMaxHeight(m: CardOverlayManager = manager): Int {
        val surface = (STATE_FIELD.get(m) as StateFlow<*>).value ?: error("no active card")
        return surface.javaClass.getDeclaredField("maxHeightPx").apply { isAccessible = true }.getInt(surface)
    }

    private fun windowParams(m: CardOverlayManager = manager): WindowManager.LayoutParams? {
        val handle = WINDOW_FIELD.get(m) ?: return null
        return handle.javaClass.getDeclaredField("params").apply { isAccessible = true }.get(handle)
            as WindowManager.LayoutParams
    }

    private fun autoHideTask(m: CardOverlayManager = manager): Runnable? = AUTOHIDE_FIELD.get(m) as Runnable?

    private fun throwingWindowContext(
        throwOnAddView: Boolean,
        throwOnUpdate: Boolean,
        onAddView: () -> Unit = {},
    ): Context =
        object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any {
                if (name != Context.WINDOW_SERVICE) return super.getSystemService(name)
                val real = super.getSystemService(name) as WindowManager
                return Proxy.newProxyInstance(
                    real.javaClass.classLoader,
                    arrayOf(WindowManager::class.java),
                ) { _, method, args ->
                    if (method.name == "addView" && throwOnAddView) {
                        onAddView()
                        throw UnsupportedOperationException("addView boom")
                    }
                    if (method.name == "updateViewLayout" && throwOnUpdate) throw UnsupportedOperationException("update boom")
                    method.invoke(real, *(args ?: emptyArray()))
                } as WindowManager
            }
        }

    private fun postedDelayOf(timer: Runnable): Long {
        val queue = Looper.getMainLooper().queue
        val messagesField = MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true }
        var message = messagesField.get(queue) as Message?
        val whenField = Message::class.java.getDeclaredField("when").apply { isAccessible = true }
        val nextField = Message::class.java.getDeclaredField("next").apply { isAccessible = true }
        val callbackField = Message::class.java.getDeclaredField("callback").apply { isAccessible = true }
        val now = SystemClock.uptimeMillis()
        while (message != null) {
            if (callbackField.get(message) === timer) return whenField.getLong(message) - now
            message = nextField.get(message) as Message?
        }
        error("auto-hide task not found in the main looper queue")
    }

    private fun invokePrivate(name: String, vararg args: Any?) {
        val method = when (name) {
            "closeCard" -> CLOSE_METHOD
            "dispatchAction" -> DISPATCH_METHOD
            else -> error("unknown manager entry: $name")
        }
        method.invoke(manager, *args)
    }

    private class CountingCallStarter : CallStarter {
        val calls = mutableListOf<String>()

        override suspend fun start(normalizedNumber: String): CallOutcome {
            calls += normalizedNumber
            return CallOutcome.Started
        }
    }

    private class FakeChoicePresenter : ChoicePresenter {
        override fun isAvailable(): Boolean = true
        override fun show(session: ChoiceSession): Boolean = true
        override fun hide(choiceId: String) = Unit
    }

    private companion object {
        val STATE_FIELD = CardOverlayManager::class.java.getDeclaredField("state").apply { isAccessible = true }
        val WINDOW_FIELD = CardOverlayManager::class.java.getDeclaredField("window").apply { isAccessible = true }
        val AUTOHIDE_FIELD = CardOverlayManager::class.java.getDeclaredField("autoHide").apply { isAccessible = true }
        val CLOSE_METHOD =
            CardOverlayManager::class.java.getDeclaredMethod("closeCard", String::class.java).apply { isAccessible = true }
        val DISPATCH_METHOD =
            CardOverlayManager::class.java.getDeclaredMethod("dispatchAction", CardAction::class.java).apply { isAccessible = true }
    }
}

// Logic Verified: attach success + four refusal paths (permission/anchor/space/arbiter) with
// clean surface; arbiter refusal dismissing the stale card; replacement with countdown restart
// (task identity) + old-timer immunity + new-timer dismissal; TTL auto-dismiss + re-attach +
// exact posted delay via queue inspection; addView-failure containment (main + background latch)
// + update-failure survival; hide cancel/no-op-for-unknown/surviving timer; un-anchor +
// cramped re-anchor dismissal; re-anchor layout move without TTL restart; subscriber dispatch
// then dismiss; throwing-subscriber and no-subscriber still dismiss; place/contact-call pending
// lifecycle (Call tap keeps the ref consumable; auto-hide/close/anchor loss incl. cramped
// geometry/arbiter refusal drop only the card and keep the pending confirmation usable within
// the dispatcher's 60 s TTL — spoken confirm or ref dial exactly once — with the pending lease's
// survival and 60 s bound pinned on the coordinator clock for auto-hide, and its survival pinned
// (frozen clock) for close/refusal/anchor loss; a non-Call tap or a replacement card whose
// Call/CallContact ref does not match the pending record — including one that then fails at
// addView, since attach clears pending before attaching — clears the pending record and
// releases its lease, while a replacement carrying the pending's own ref exempts it
// (place and contact); background-thread latch
// attach; close-tap dismiss + cancel incl. null/stale safety; no leaked timer callbacks after
// every exit path; U4 session-lease pin: actionable card acquires on show and releases on
// hide/close/timeout/action (incl. throwing subscriber)/replacement/un-anchor, informational
// cards never acquire, arbiter refusal and a genuinely-reached addView failure leak nothing,
// and a Call tap releases only the card lease while the pending-call lease survives to dialByRef.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none shared (local FakeChoicePresenter + fake ChoiceClock + throwing
// WindowManager ContextWrapper; no shared doubles).
// Review Status: reviewer round 1 findings applied (M1, M2, L1, L4, L5-note, L8-n/a here, L9,
// N1-n/a here, S2); integrated-fixes round: dedicated reviewer-1 Low/Nitpick hardening applied
// (lease-TTL clock pins, cramped-geometry + addView-failure pending pins, footer correction).
