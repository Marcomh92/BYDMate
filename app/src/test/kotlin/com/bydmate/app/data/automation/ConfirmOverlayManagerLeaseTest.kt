package com.bydmate.app.data.automation

import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.agent.SessionSurfaceLease
import com.bydmate.app.agent.choice.ChoiceClock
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
 * Overlapping confirmations queue instead of cancelling each other; the automation
 * [ConfirmOverlayManager.show] path and automation-origin leased shows never acquire.
 * Tier T1 via the risk override (a leaked lease pins the session forever; a dropped one
 * loses the conversation under the driver's answer).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ConfirmOverlayManagerLeaseTest {

    private lateinit var app: Context
    private lateinit var lease: SessionSurfaceLease
    private var leaseNowMs = 0L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        leaseNowMs = 0L
        lease = SessionSurfaceLease(ChoiceClock { leaseNowMs })
    }

    @After
    fun tearDown() {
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
            surfaceLease = lease, timeoutMs = 60_000L,
        )

        assertTrue(shown)
        assertEquals("the queue-time lease is taken on the caller thread", 1, lease.activeCount())
        assertTrue(events.isEmpty())

        ShadowLooper.idleMainLooper()
        assertNotNull("the overlay must be rendered after the looper runs", activeDismiss())
        assertEquals(1, lease.activeCount())

        dismissActive("confirm")
        assertEquals(listOf("confirm"), events)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `a second leased confirmation queues behind the first without cancelling it`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            surfaceLease = lease, timeoutMs = 3_600_000L,
        )
        ShadowLooper.idleMainLooper()
        val firstDismiss = activeDismiss() ?: error("the first overlay must be visible")

        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2",
            { events += "confirm2" },
            CancelOrTimeout({ events += "cancel2" }, { events += "timeout2" }),
            surfaceLease = lease, timeoutMs = 3_600_000L,
        )

        assertEquals("both requests hold leases while the second waits", 2, lease.activeCount())
        leaseNowMs += 600_000L
        assertEquals("the queue wait is covered beyond one answer window", 2, lease.activeCount())
        assertTrue("queueing must not fire the visible request's terminal callback", events.isEmpty())

        ShadowLooper.idleMainLooper()
        assertTrue("the visible overlay is still the first request", activeDismiss() === firstDismiss)

        dismissActive("cancel")
        assertEquals(listOf("cancel1"), events)
        assertEquals("only the promoted request's lease remains", 1, lease.activeCount())
        assertNotNull("the queued request is shown next", activeDismiss())

        dismissActive("timeout")
        assertEquals(
            "the timeout outcome reaches the queued request's own timeout callback",
            listOf("cancel1", "timeout2"),
            events,
        )
        assertEquals(0, lease.activeCount())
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
        assertEquals(0, lease.activeCount())

        dismissActive("confirm")
        assertEquals(listOf("confirm"), events)
        assertEquals(0, lease.activeCount())
    }

    @Test
    fun `showLeased without the overlay permission acquires nothing and calls nothing`() {
        ShadowSettings.setCanDrawOverlays(false)
        val events = mutableListOf<String>()

        val shown = ConfirmOverlayManager.showLeased(
            app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
            surfaceLease = lease, timeoutMs = 60_000L,
        )

        assertFalse(shown)
        assertEquals(0, lease.activeCount())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a queued leased confirmation loses its lease when permission is gone at promotion`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            surfaceLease = lease, timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper()
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            surfaceLease = lease, timeoutMs = 60_000L,
        )
        ShadowLooper.idleMainLooper() // runs the posted enqueue: the second request is now queued
        assertEquals(2, lease.activeCount())

        ShadowSettings.setCanDrawOverlays(false)
        dismissActive("confirm")

        assertEquals(
            "the queued request is cancelled (not shown) when permission vanished",
            listOf("confirm1", "cancel2"),
            events,
        )
        assertEquals(0, lease.activeCount())
        assertNull(activeDismiss())
    }

    @Test
    fun `a render failure releases only the failing request and the queued lease survives`() {
        val events = mutableListOf<String>()
        val wrapped = throwingWindowContext()

        val shown = ConfirmOverlayManager.showLeased(
            wrapped, "первое", "действие 1", { events += "confirm1" }, { events += "cancel1" },
            surfaceLease = lease, timeoutMs = 60_000L,
        )
        ConfirmOverlayManager.showLeased(
            app, "второе", "действие 2", { events += "confirm2" }, { events += "cancel2" },
            surfaceLease = lease, timeoutMs = 60_000L,
        )
        assertEquals("both requests hold leases before the looper runs", 2, lease.activeCount())

        ShadowLooper.idleMainLooper()

        assertTrue(shown)
        assertEquals("only the failing request cancels", listOf("cancel1"), events)
        assertEquals("the queued request's lease survives the failure", 1, lease.activeCount())
        assertNotNull("the queued request is shown after the failure", activeDismiss())

        dismissActive("confirm")
        assertEquals(listOf("cancel1", "confirm2"), events)
        assertEquals(0, lease.activeCount())
        assertNull(activeDismiss())
    }

    @Test
    fun `the posted timeout releases the visible lease at its ttl`() {
        val events = mutableListOf<String>()
        ConfirmOverlayManager.showLeased(
            app, "правило", "действие",
            { events += "confirm" },
            CancelOrTimeout({ events += "cancel" }, { events += "timeout" }),
            surfaceLease = lease, timeoutMs = 5_000L,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, lease.activeCount())

        leaseNowMs = 4_999L
        assertTrue("the visible lease is timed with the overlay window", lease.isActive())

        leaseNowMs = 5_000L
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)

        assertEquals(listOf("timeout"), events)
        assertEquals(0, lease.activeCount())
        assertNull(activeDismiss())
    }

    // runBlocking, not runTest: the Robolectric main looper must stay on the caller thread
    // while asAutomationOrigin marks that thread (there is no virtual time to control here).
    @Test
    fun `an automation-origin leased show renders without acquiring`() = runBlocking {
        val events = mutableListOf<String>()
        val shown = lease.asAutomationOrigin {
            ConfirmOverlayManager.showLeased(
                app, "правило", "действие", { events += "confirm" }, { events += "cancel" },
                surfaceLease = lease, timeoutMs = 60_000L,
            )
        }
        ShadowLooper.idleMainLooper()

        assertTrue(shown)
        assertNotNull(activeDismiss())
        assertEquals("automation-origin shows never acquire", 0, lease.activeCount())

        dismissActive("cancel")
        assertEquals(listOf("cancel"), events)
        assertEquals(0, lease.activeCount())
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
 * request while a queued lease survives; the posted timeout releases the visible lease
 * at its TTL. Not covered: the Handler.post-failure cleanup in showLeased — the paused
 * Robolectric looper cannot be made to refuse a post without mocking Handler itself;
 * accepted gap (S3).
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none shared (throwing WindowManager wrapper local to this file).
 * Review Status: not yet reviewed.
 */
