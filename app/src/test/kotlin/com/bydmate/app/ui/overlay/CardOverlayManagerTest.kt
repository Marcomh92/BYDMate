package com.bydmate.app.ui.overlay

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.os.SystemClock
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardSurfaceArbiter
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoiceOption
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import java.lang.reflect.Proxy
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.StateFlow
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
 * - the arbiter refusal dismisses the STALE card (U4 L1 decision), so a blocked replacement never
 *   leaves a ghost behind.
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
class CardOverlayManagerTest {

    private lateinit var app: Context
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var manager: CardOverlayManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        sessions = ChoiceSessionManager(FakeChoicePresenter(), ChoiceClock { 0L }, ChoiceSelectionBridge(ChoiceClock { 0L }))
        manager = CardOverlayManager(app, CardSurfaceArbiter(sessions))
        manager.onAnchor(geometry())
    }

    @After
    fun tearDown() {
        val id = activeCardId()
        if (id != null) manager.hide(id)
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
        val bare = CardOverlayManager(app, CardSurfaceArbiter(sessions))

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

    @Test fun `arbiter refusal reports false and dismisses the stale card`() {
        assertTrue(manager.show(weatherCard("stale-9")))
        sessions.present("poi", null, listOf(ChoiceOption("o1", "Кафе")))

        assertFalse(manager.show(weatherCard("blocked-9")))

        assertNull("the stale card must go, not linger under the choice list", activeCardId())
        assertNull(windowParams())
        assertNull(autoHideTask())
    }

    @Test fun `an addView failure reports false and leaves a clean surface`() {
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = true, throwOnUpdate = false),
            CardSurfaceArbiter(sessions),
        )
        wrapped.onAnchor(geometry())

        assertFalse(wrapped.show(weatherCard("addfail-1")))

        assertNull(activeCardId(wrapped))
        assertNull(windowParams(wrapped))
        assertNull(autoHideTask(wrapped))
    }

    @Test fun `an updateViewLayout failure is swallowed and the card stays live`() {
        val wrapped = CardOverlayManager(
            throwingWindowContext(throwOnAddView = false, throwOnUpdate = true),
            CardSurfaceArbiter(sessions),
        )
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
            CardSurfaceArbiter(sessions),
        )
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

    private fun throwingWindowContext(throwOnAddView: Boolean, throwOnUpdate: Boolean): Context =
        object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any {
                if (name != Context.WINDOW_SERVICE) return super.getSystemService(name)
                val real = super.getSystemService(name) as WindowManager
                return Proxy.newProxyInstance(
                    real.javaClass.classLoader,
                    arrayOf(WindowManager::class.java),
                ) { _, method, args ->
                    if (method.name == "addView" && throwOnAddView) throw UnsupportedOperationException("addView boom")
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
// then dismiss; throwing-subscriber and no-subscriber still dismiss; background-thread latch
// attach; close-tap dismiss + cancel incl. null/stale safety; no leaked timer callbacks after
// every exit path.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none shared (local FakeChoicePresenter + fake ChoiceClock + throwing
// WindowManager ContextWrapper; no shared doubles).
// Review Status: reviewer round 1 findings applied (M1, M2, L1, L4, L5-note, L8-n/a here, L9,
// N1-n/a here, S2).
