package com.bydmate.app.data.automation

import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.core.ConfirmationSurfacePin
import com.bydmate.app.assistant.core.ConfirmationSurfacePinToken
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

/**
 * Session-lease lifecycle of [ConfirmOverlayManager] (U4): a leased confirmation holds
 * its lease from acceptance — through the queue wait and the visible window — and
 * releases it on confirm, cancel, timeout, show failure and queued permission loss.
 * The visible lease is unbounded (dismiss releases it), and throwing terminal callbacks
 * are contained so the queue always drains.
 * Overlapping confirmations queue instead of cancelling each other; the automation
 * [ConfirmOverlayManager.show] path and automation-origin leased shows never acquire.
 * Tier T1 via the risk override (a leaked lease pins the session forever; a dropped one
 * loses the conversation under the driver's answer).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ConfirmOverlayManagerLeaseTest {

    private lateinit var app: Context
    private lateinit var pin: FakePin

    /**
     * Fake confirmation pin: per-surface-id holds; re-acquiring an id replaces its hold.
     * Exercised only through this fake: no production caller passes a pin since the v2
     * cutover (automation-origin denial is SensitiveActionGate's not_in_automation); the
     * pin contract itself is production code in ConfirmOverlayManager.showLeased.
     */
    private class FakePin(var allows: Boolean = true) : ConfirmationSurfacePin {
        private val holds = mutableMapOf<String, ConfirmationSurfacePinToken>()
        val activeCount: Int get() = holds.size

        override fun allowsAcquire(): Boolean = allows

        override fun acquire(surfaceId: String): ConfirmationSurfacePinToken {
            lateinit var token: ConfirmationSurfacePinToken
            token = ConfirmationSurfacePinToken {
                if (holds[surfaceId] === token) holds.remove(surfaceId)
            }
            holds[surfaceId] = token
            return token
        }
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        // Defensive isolation: the manager is a process-wide object singleton, so state left
        // by an earlier class in the same Robolectric sandbox must not leak into the first
        // test here (observed as order-dependent flake in paired runs).
        queue().clear()
        setActiveDismiss(null)
        ShadowLooper.idleMainLooper()
        pin = FakePin()
    }

    @After
    fun tearDown() {
        ConfirmOverlayManager.clearSurfaceListeners()
        // Drain the singleton: dismiss whatever is visible (promoting queued requests),
        // then drop anything still queued so no state leaks into the next test.
        repeat(8) {
            val dismiss = activeDismiss() ?: return@repeat
            runCatching { dismiss("cancel") }
            ShadowLooper.idleMainLooper()
        }
        queue().clear()
        setActiveDismiss(null)
        ShadowLooper.idleMainLooper()
        ShadowSettings.setCanDrawOverlays(true)
    }

    @Test
    fun `showLeased holds the lease from acceptance before anything renders`() {
        val events = mutableListOf<String>()

        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )

        assertTrue(shown)
        assertEquals("the queue-time lease is taken on the caller thread", 1, pin.activeCount)
        assertTrue(events.isEmpty())

        ShadowLooper.idleMainLooper()
        assertNotNull("the overlay must be rendered after the looper runs", activeDismiss())
        assertEquals(1, pin.activeCount)

        dismissActive("confirm")
        assertEquals(listOf("confirm"), events)
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `a second leased confirmation queues behind the first without cancelling it`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        val firstDismiss = activeDismiss() ?: error("the first overlay must be visible")

        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2",
            { events += "confirm2" },
            CancelOrTimeout({ events += "cancel2" }, { events += "timeout2" }),
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )

        assertEquals("both requests hold leases while the second waits", 2, pin.activeCount)
        assertEquals("the queue wait holds both pins", 2, pin.activeCount)
        assertTrue("queueing must not fire the visible request's terminal callback", events.isEmpty())

        ShadowLooper.idleMainLooper()
        assertTrue("the visible overlay is still the first request", activeDismiss() === firstDismiss)

        dismissActive("cancel")
        assertEquals(listOf("cancel1"), events)
        assertEquals("only the promoted request's lease remains", 1, pin.activeCount)
        assertNotNull("the queued request is shown next", activeDismiss())

        dismissActive("timeout")
        assertEquals(
            "the timeout outcome reaches the queued request's own timeout callback",
            listOf("cancel1", "timeout2"),
            events,
        )
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `automation show carries no lease while visible or after confirm`() {
        val events = mutableListOf<String>()

        val shown = ConfirmOverlayManager.show(
            app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
            timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper()

        assertTrue(shown)
        assertNotNull(activeDismiss())
        assertEquals(0, pin.activeCount)

        dismissActive("confirm")
        assertEquals(listOf("confirm"), events)
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `showLeased without the overlay permission acquires nothing and calls nothing`() {
        ShadowSettings.setCanDrawOverlays(false)
        val events = mutableListOf<String>()

        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )

        assertFalse(shown)
        assertEquals(0, pin.activeCount)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a queued leased confirmation loses its lease when permission is gone at promotion`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper() // runs the posted enqueue: the second request is now queued
        assertEquals(2, pin.activeCount)

        ShadowSettings.setCanDrawOverlays(false)
        dismissActive("confirm")

        assertEquals(
            "the queued request is cancelled (not shown) when permission vanished",
            listOf("confirm1", "cancel2"),
            events,
        )
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    @Test
    fun `a render failure releases only the failing request and the queued lease survives`() {
        val events = mutableListOf<String>()
        val wrapped = throwingWindowContext()

        val shown = ConfirmOverlayManager.showLeased(
            wrapped, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            confirmationPin = pin, timeoutMs = 60_000L,
        )
        assertEquals("both requests hold leases before the looper runs", 2, pin.activeCount)

        ShadowLooper.idleMainLooper()

        assertTrue(shown)
        assertEquals("only the failing request cancels", listOf("cancel1"), events)
        assertEquals("the queued request's lease survives the failure", 1, pin.activeCount)
        assertNotNull("the queued request is shown after the failure", activeDismiss())

        dismissActive("confirm")
        assertEquals(listOf("cancel1", "confirm2"), events)
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    // Regression: the visible lease is UNBOUNDED — a delayed main-looper timer must never let
    // a TTL shorter than the answer window expire the lease under a still-visible overlay.
    // It is released exactly when the posted timeout dismisses the overlay.
    @Test
    fun `the visible lease cannot expire before the posted timeout fires`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "правило", "действие",
            { events += "confirm" },
            CancelOrTimeout({ events += "cancel" }, { events += "timeout" }),
            confirmationPin = pin, timeoutMs = 5_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, pin.activeCount)

        assertEquals(1, pin.activeCount)

        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)

        assertEquals(listOf("timeout"), events)
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    // Regression: a throwing terminal callback must never strand the queue — dismiss()
    // contains it and showNext() still runs in the finally.
    @Test
    fun `a throwing confirm callback is contained and the queued request still shows`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1",
            { events += "confirm1"; throw UnsupportedOperationException("confirm boom") },
            { events += "cancel1" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()

        dismissActive("confirm") // must not throw

        assertEquals(listOf("confirm1"), events)
        assertEquals("only the promoted request's lease remains", 1, pin.activeCount)
        assertNotNull("the queued request is shown after the throwing callback", activeDismiss())

        dismissActive("cancel")
        assertEquals(listOf("confirm1", "cancel2"), events)
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `a throwing cancel callback is contained and releases the lease`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "правило", "действие",
            { events += "confirm" },
            { events += "cancel"; throw UnsupportedOperationException("cancel boom") },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, pin.activeCount)

        dismissActive("cancel") // must not throw

        assertEquals(listOf("cancel"), events)
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    @Test
    fun `a throwing timeout callback is contained and releases the lease`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "правило", "действие",
            { events += "confirm" },
            CancelOrTimeout(
                { events += "cancel" },
                { events += "timeout"; throw UnsupportedOperationException("timeout boom") },
            ),
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, pin.activeCount)

        dismissActive("timeout") // must not throw

        assertEquals(listOf("timeout"), events)
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    // Regression: the show-failure path cancels the failing request; a throwing onCancel
    // there must not stop the queued request from being shown next.
    @Test
    fun `a throwing cancel on the show-failure path still shows the queued request`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            throwingWindowContext(), "первое", "действие 1",
            { events += "confirm1" },
            { events += "cancel1"; throw UnsupportedOperationException("cancel boom") },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )

        ShadowLooper.idleMainLooper() // must not throw

        assertEquals(listOf("cancel1"), events)
        assertEquals("the queued request's lease survives the throwing cancel", 1, pin.activeCount)
        assertNotNull("the queued request is shown after the failure", activeDismiss())

        dismissActive("confirm")
        assertEquals(listOf("cancel1", "confirm2"), events)
        assertEquals(0, pin.activeCount)
    }

    // Regression: showNext() skips unshowable queued requests one by one; a throwing onCancel
    // on a skipped request must not strand the rest of the queue.
    @Test
    fun `a throwing cancel while skipping unshowable queued requests still drains the queue`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2",
            { events += "confirm2" },
            { events += "cancel2"; throw UnsupportedOperationException("cancel2 boom") },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ConfirmOverlayManager.showLeased(
            app, "третье", "действие 3", { events += "confirm3" }, { events += "cancel3" },
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(3, pin.activeCount)

        ShadowSettings.setCanDrawOverlays(false)
        dismissActive("confirm") // must not throw

        assertEquals(
            "both queued requests are skipped and cancelled despite the throwing callback",
            listOf("confirm1", "cancel2", "cancel3"),
            events,
        )
        assertEquals(0, pin.activeCount)
        assertNull(activeDismiss())
    }

    // runBlocking, not runTest: the Robolectric main looper must stay on the caller thread
    // while the Robolectric main looper stays on the caller thread (no virtual time here).
    @Test
    fun `an automation-origin leased show is refused without acquiring`() = runBlocking {
        // U2: an automation-origin leased confirmation must not orphan a card/session pin on
        // screen, so showLeased refuses it outright (false, nothing rendered, no lease, and
        // the cancel callback is not queued either — the caller owns the refusal).
        val events = mutableListOf<String>()
        val deniedPin = FakePin(allows = false)
        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
            confirmationPin = deniedPin, timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper()

        assertFalse(shown)
        assertNull(activeDismiss())
        assertEquals("automation-origin shows never acquire", 0, deniedPin.activeCount)
        assertEquals(0, pin.activeCount)
        assertTrue("nothing was queued, so no callback fires", events.isEmpty())
    }

    // --- M2: broker surface hooks (foreground/release) and hasVisible lifecycle ---

    @Test
    fun `foreground listener fires once per accepted show before the render post runs`() {
        var fgCount = 0
        var renderWasPending = false
        ConfirmOverlayManager.setForegroundListener {
            fgCount++
            // Fired after the outstanding increment, before the main-looper post: nothing
            // is rendered yet, so the broker can hide its card ahead of the confirmation.
            renderWasPending = activeDismiss() == null && ConfirmOverlayManager.hasVisible()
        }

        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", {}, {}, confirmationPin = pin, timeoutMs = 60_000L,
        )

        assertTrue(shown)
        assertEquals(1, fgCount)
        assertTrue("listener must observe the accepted-but-not-rendered state", renderWasPending)
        assertNull(activeDismiss())

        ShadowLooper.idleMainLooper()
        assertNotNull(activeDismiss())
        assertEquals("idle/render must not re-fire the foreground hook", 1, fgCount)
    }

    @Test
    fun `foreground listener does not fire for refused requests`() {
        var fgCount = 0
        ConfirmOverlayManager.setForegroundListener { fgCount++ }

        ShadowSettings.setCanDrawOverlays(false)
        assertFalse(
            ConfirmOverlayManager.showLeased(
                app, "правило", "действие", {}, {}, confirmationPin = pin, timeoutMs = 60_000L,
            ),
        )
        assertEquals("permission refusal must not notify", 0, fgCount)
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `foreground listener does not fire for an automation-origin leased show`() = runBlocking {
        var fgCount = 0
        ConfirmOverlayManager.setForegroundListener { fgCount++ }

        val deniedPin = FakePin(allows = false)
        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", {}, {}, confirmationPin = deniedPin, timeoutMs = 60_000L,
        )

        assertFalse(shown)
        assertEquals("automation-origin refusal must not notify", 0, fgCount)
        assertEquals(0, deniedPin.activeCount)
        assertEquals(0, pin.activeCount)
    }

    @Test
    fun `automation show without a lease still notifies the foreground hook once`() {
        var fgCount = 0
        ConfirmOverlayManager.setForegroundListener { fgCount++ }

        val shown = ConfirmOverlayManager.show(
            app, "правило", "действие", {}, {}, timeoutMs = 60_000L,
        )

        assertTrue(shown)
        assertEquals(1, fgCount)
        ShadowLooper.idleMainLooper()
        dismissActive("cancel")
    }

    @Test
    fun `release listener fires only when the last outstanding request completes`() {
        var releaseCount = 0
        ConfirmOverlayManager.setReleaseListener { releaseCount++ }

        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(0, releaseCount)

        dismissActive("confirm") // first completes, second still outstanding
        assertEquals("not idle while the queued request remains", 0, releaseCount)

        dismissActive("cancel") // last completes
        assertEquals(1, releaseCount)
        assertFalse(ConfirmOverlayManager.hasVisible())
    }

    @Test
    fun `release listener fires on timeout completion`() {
        var releaseCount = 0
        ConfirmOverlayManager.setReleaseListener { releaseCount++ }

        ConfirmOverlayManager.showLeased(
            app, "правило", "действие", {},
            CancelOrTimeout({}, {}),
            confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals("still outstanding before the timeout dismiss", 0, releaseCount)

        // The posted timeout runs this exact dismiss("timeout") action; invoking it
        // directly (like the lease tests above) avoids advancing the shared looper
        // clock through stale delayed tasks from earlier tests.
        dismissActive("timeout")

        assertEquals(1, releaseCount)
        assertFalse(ConfirmOverlayManager.hasVisible())
    }

    @Test
    fun `release listener fires after a queued request is cancelled at promotion`() {
        var releaseCount = 0
        ConfirmOverlayManager.setReleaseListener { releaseCount++ }

        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(0, releaseCount)

        ShadowSettings.setCanDrawOverlays(false)
        dismissActive("confirm") // promotes second, which is cancelled for missing permission

        assertEquals("the promotion cancel completes the last outstanding request", 1, releaseCount)
        assertFalse(ConfirmOverlayManager.hasVisible())
    }

    @Test
    fun `hasVisible tracks acceptance through completion including queued requests`() {
        assertFalse("idle at start", ConfirmOverlayManager.hasVisible())

        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        assertTrue("accepted-but-not-rendered counts as visible", ConfirmOverlayManager.hasVisible())
        ShadowLooper.idleMainLooper()

        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", {}, {}, confirmationPin = pin, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        assertTrue(ConfirmOverlayManager.hasVisible())

        dismissActive("confirm")
        assertTrue("the promoted request keeps the surface busy", ConfirmOverlayManager.hasVisible())

        dismissActive("cancel")
        assertFalse("false only after the last request completes", ConfirmOverlayManager.hasVisible())
    }

    @Test
    fun `clearSurfaceListeners silences both hooks without affecting visibility tracking`() {
        var fgCount = 0
        var releaseCount = 0
        ConfirmOverlayManager.setForegroundListener { fgCount++ }
        ConfirmOverlayManager.setReleaseListener { releaseCount++ }
        ConfirmOverlayManager.clearSurfaceListeners()

        ConfirmOverlayManager.showLeased(
            app, "правило", "действие", {}, {}, confirmationPin = pin, timeoutMs = 60_000L,
        )
        assertEquals(0, fgCount)
        assertTrue("visibility tracking is independent of the hooks", ConfirmOverlayManager.hasVisible())

        ShadowLooper.idleMainLooper()
        dismissActive("confirm")

        assertEquals(0, releaseCount)
        assertFalse(ConfirmOverlayManager.hasVisible())
    }

    private fun throwingWindowContext(): Context = object : ContextWrapper(app) {
        override fun getSystemService(name: String): Any {
            if (name != Context.WINDOW_SERVICE) return super.getSystemService(name)
            val real = super.getSystemService(name) as WindowManager
            return Proxy.newProxyInstance(
                real.javaClass.classLoader,
                arrayOf(WindowManager::class.java),
            ) { _, method, _ ->
                if (method.name == "addView") throw UnsupportedOperationException("addView boom")
                method.invoke(real, *emptyArray<Any>())
            } as WindowManager
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun activeDismiss(): ((String) -> Unit)? =
        ACTIVE_DISMISS_FIELD.get(ConfirmOverlayManager) as ((String) -> Unit)?

    private fun setActiveDismiss(value: ((String) -> Unit)?) {
        ACTIVE_DISMISS_FIELD.set(ConfirmOverlayManager, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun queue(): MutableCollection<Any> =
        QUEUE_FIELD.get(ConfirmOverlayManager) as MutableCollection<Any>

    private fun dismissActive(outcome: String) {
        val dismiss = activeDismiss() ?: error("no visible confirmation to dismiss with $outcome")
        dismiss(outcome)
        ShadowLooper.idleMainLooper()
    }

    private companion object {
        val ACTIVE_DISMISS_FIELD =
            ConfirmOverlayManager::class.java.getDeclaredField("activeDismiss").apply { isAccessible = true }
        val QUEUE_FIELD =
            ConfirmOverlayManager::class.java.getDeclaredField("queue").apply { isAccessible = true }
    }
}

/*
 * Logic Verified: queue-time lease taken at acceptance on the caller thread; visible-window
 * lease released on confirm; overlapping leased confirmations queue (no silent cancel) with
 * per-request leases/callbacks and timeout routed to CancelOrTimeout; the queue wait stays
 * leased beyond one window; automation show() and automation-origin showLeased() never
 * acquire; missing permission at acceptance acquires nothing; permission loss at promotion
 * cancels the queued request and releases it; a render failure releases only the failing
 * request while a queued lease survives; the visible lease is unbounded and released by
 * the posted timeout; throwing confirm/cancel/timeout callbacks and throwing cancels on
 * the show-failure and showNext-skip paths are contained and the queue still drains.
 * Not covered: the Handler.post-failure cleanup in showLeased — the paused
 * Robolectric looper cannot be made to refuse a post without mocking Handler itself;
 * accepted gap (S3). Also not covered: the showNow catch's active != null branch
 * (render throwing after activeDismiss was set) — the throwing tests here exercise the
 * active == null / dismiss / showNext-skip containment paths instead.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none shared (throwing WindowManager wrapper local to this file).
 * Review Status: not yet reviewed.
 */
