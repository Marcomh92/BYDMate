package com.bydmate.app.ui.overlay

import android.content.Context
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Geometry seam between the assistant overlay and the card window: [ListeningOverlay]
 * publishes [OverlayGeometry] on attach, on every drag tick / persistent layout change
 * (via [ListeningOverlay.publishGeometry]), and `null` on [ListeningOverlay.hide].
 * A late publish from a torn-down or replaced handle is dropped (identity guard), a
 * throwing listener never breaks the overlay path, and [computeOverlayGeometry] is the
 * pure mapping underneath.
 *
 * Residual scope: the listener/drag wiring *inside* `realAttach` (pill/dialog
 * `OnLayoutChangeListener`, centering update, Compose drag gesture,
 * `CompositeOverlayHandle` + `geometryNow`) needs real windows and is verified by code
 * review / on-device only. What is pinned here is every observable seam around it:
 * attach/hide publication, the active-handle publish path the drag tick uses, the
 * identity guard, and the composite handle's provider delegation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListeningOverlayGeometryTest {

    private class FakeHandle(private val fixed: OverlayGeometry? = null) : ListeningOverlay.OverlayHandle {
        @Volatile var destroyed = false
        override fun destroy() { destroyed = true }
        override fun geometry(): OverlayGeometry? = fixed
    }

    private val context: Context = mockk(relaxed = true)
    private val received = mutableListOf<OverlayGeometry?>()

    private val attachGeo = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)

    @Before
    fun setUp() {
        // show() hops through Dispatchers.Main; Unconfined runs it eagerly on the calling thread.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ListeningOverlay.permissionCheck = { true }
        ListeningOverlay.poster = { it.run() }
        ListeningOverlay.attachWindow = { _, _ -> FakeHandle(attachGeo) }
        ListeningOverlay.onGeometryChanged = { received += it }
        // Clear any state a previous test class left in the process-wide singleton.
        ListeningOverlay.hide()
        received.clear()
    }

    @After
    fun tearDown() {
        ListeningOverlay.poster = { it.run() }
        ListeningOverlay.hide()
        ListeningOverlay.onGeometryChanged = null
        ListeningOverlay.attachWindow = { _, initial -> error("attachWindow not stubbed: $initial") }
        ListeningOverlay.permissionCheck = { ctx -> ListeningOverlay.canShow(ctx) }
        received.clear()
        Dispatchers.resetMain()
    }

    @Test fun `computeOverlayGeometry maps window metrics to absolute pixels`() {
        assertEquals(
            OverlayGeometry(x = 10, pillBottomY = 250, dialogBottomY = 420, screenHeightPx = 800),
            computeOverlayGeometry(
                x = 10,
                pillTopY = 200,
                pillHeight = 50,
                dialogTopY = 300,
                dialogHeight = 120,
                screenHeightPx = 800,
            ),
        )
    }

    @Test fun `computeOverlayGeometry keeps edges when windows are empty`() {
        assertEquals(
            OverlayGeometry(x = 0, pillBottomY = 100, dialogBottomY = 100, screenHeightPx = 480),
            computeOverlayGeometry(
                x = 0,
                pillTopY = 100,
                pillHeight = 0,
                dialogTopY = 100,
                dialogHeight = 0,
                screenHeightPx = 480,
            ),
        )
    }

    @Test fun `computeOverlayGeometry carries the full display metrics and window rects`() {
        // The populated path realAttach uses: display size/density, measured pill/dialog
        // rectangles and system-bar insets must all reach the published geometry untouched,
        // with the bottom edges derived from the separate top/height inputs. The dialog top
        // (296) is the pill top (200) plus the 48dp pill/dialog offset at density 2 (96px),
        // so the two rects model a real layout and do not overlap.
        assertEquals(
            OverlayGeometry(
                x = 32,
                pillBottomY = 250,
                dialogBottomY = 468,
                screenHeightPx = 800,
                screenWidthPx = 400,
                density = 2f,
                pillRect = OverlayRect(32, 200, 120, 50),
                dialogRect = OverlayRect(32, 296, 300, 172),
                insetTopPx = 24,
                insetBottomPx = 48,
            ),
            computeOverlayGeometry(
                x = 32,
                pillTopY = 200,
                pillHeight = 50,
                dialogTopY = 296,
                dialogHeight = 172,
                screenHeightPx = 800,
                screenWidthPx = 400,
                density = 2f,
                pillRect = OverlayRect(32, 200, 120, 50),
                dialogRect = OverlayRect(32, 296, 300, 172),
                insetTopPx = 24,
                insetBottomPx = 48,
            ),
        )
    }

    @Test fun `show publishes geometry to the flow and the callback`() = runBlocking {
        ListeningOverlay.show(context, "Слушаю")

        assertEquals(attachGeo, ListeningOverlay.overlayGeometry.value)
        assertEquals(listOf(attachGeo), received)
    }

    @Test fun `hide publishes null to the flow and the callback`() = runBlocking {
        ListeningOverlay.show(context, "Слушаю")
        received.clear()

        ListeningOverlay.hide()

        assertNull(ListeningOverlay.overlayGeometry.value)
        assertEquals(listOf<OverlayGeometry?>(null), received)
    }

    @Test fun `publish from the active handle updates the flow and the callback`() = runBlocking {
        val handle = FakeHandle(attachGeo)
        ListeningOverlay.attachWindow = { _, _ -> handle }
        ListeningOverlay.show(context, "Слушаю")
        received.clear()
        val dragged = attachGeo.copy(x = 64, pillBottomY = 210, dialogBottomY = 330)

        ListeningOverlay.publishGeometry(handle, dragged)

        assertEquals(dragged, ListeningOverlay.overlayGeometry.value)
        assertEquals(listOf(dragged), received)
    }

    @Test fun `stale publish from a torn-down handle after hide is dropped`() = runBlocking {
        val handle = FakeHandle(attachGeo)
        ListeningOverlay.attachWindow = { _, _ -> handle }
        ListeningOverlay.show(context, "Слушаю")
        ListeningOverlay.hide()
        received.clear()

        ListeningOverlay.publishGeometry(handle, attachGeo.copy(x = 999))

        assertNull(ListeningOverlay.overlayGeometry.value)
        assertTrue(received.isEmpty())
    }

    @Test fun `stale publish from a replaced handle is dropped`() = runBlocking {
        val old = FakeHandle(attachGeo)
        ListeningOverlay.attachWindow = { _, _ -> old }
        ListeningOverlay.show(context, "Слушаю")
        ListeningOverlay.hide()
        val current = FakeHandle(attachGeo.copy(x = 32))
        ListeningOverlay.attachWindow = { _, _ -> current }
        ListeningOverlay.show(context, "Слушаю")
        received.clear()

        ListeningOverlay.publishGeometry(old, attachGeo.copy(x = 999))

        assertEquals(attachGeo.copy(x = 32), ListeningOverlay.overlayGeometry.value)
        assertTrue(received.isEmpty())
    }

    // Containment matters on the unprotected callers: unlike show() (which catches every
    // exception from attach/publish), publishGeometry() and hide() have no outer catch, so a
    // throwing card-overlay listener must be contained inside publishGeometryLocked.
    @Test fun `throwing listener does not break drag-tick publish or hide`() = runBlocking {
        val handle = FakeHandle(attachGeo)
        ListeningOverlay.attachWindow = { _, _ -> handle }
        ListeningOverlay.show(context, "Слушаю")
        ListeningOverlay.onGeometryChanged = { throw UnsupportedOperationException("card overlay dead") }
        val dragged = attachGeo.copy(x = 64, pillBottomY = 210, dialogBottomY = 330)

        ListeningOverlay.publishGeometry(handle, dragged)

        assertEquals(dragged, ListeningOverlay.overlayGeometry.value)
        ListeningOverlay.hide()

        assertNull(ListeningOverlay.overlayGeometry.value)
    }

    @Test fun `composite handle reports the provider geometry`() {
        val handle = ListeningOverlay.CompositeOverlayHandle(
            handles = listOf(FakeHandle()),
            geometryProvider = { attachGeo },
        )

        assertEquals(attachGeo, handle.geometry())
    }

    @Test fun `composite handle without a provider reports null`() {
        val handle = ListeningOverlay.CompositeOverlayHandle(handles = listOf(FakeHandle()))

        assertNull(handle.geometry())
    }

    @Test fun `listener is not replayed on assignment and the flow holds the current value`() = runBlocking {
        ListeningOverlay.show(context, "Слушаю")
        received.clear()
        ListeningOverlay.onGeometryChanged = null
        val late = mutableListOf<OverlayGeometry?>()
        ListeningOverlay.onGeometryChanged = { late += it }

        assertTrue(late.isEmpty())
        assertEquals(attachGeo, ListeningOverlay.overlayGeometry.value)
    }
}

/*
 * Logic Verified: computeOverlayGeometry pure mapping incl. empty-window edges and the
 * populated display-metrics/rects/insets path (U4-A); show/hide
 * publish geometry/null to both the StateFlow and onGeometryChanged; active-handle publishes
 * flow through while torn-down/replaced handles are dropped by the identity guard; a throwing
 * listener is contained on the unprotected publishGeometry/hide paths; the composite handle
 * delegates to its geometry provider (null without one); a late listener is not replayed and
 * the flow stays readable. Wiring inside realAttach stays code-review/on-device scope.
 * Bugs Documented: none (no production defect found).
 * Fakes Updated: none (local FakeHandle only; no shared doubles touched).
 * Review Status: not yet reviewed.
 */
