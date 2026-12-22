package com.bydmate.app.ui.assistant

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.core.AssistantCardPosition
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurfaceEvent
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.overlay.OverlayRect
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/**
 * A6 anchor retention of [CardWindow]: the last non-null overlay geometry is kept when the
 * voice overlay hides (`onAnchor(null)` at session end), so a card lives for its Card time
 * after the voice session ends instead of being dismissed with the overlay. `showCard`
 * returns false — and attaches nothing — when a precondition fails synchronously (no anchor
 * known, no room below the anchor, or the overlay permission is missing), so the Stage
 * reports the card `Dropped(NOT_SHOWN)` instead of `Shown`.
 *
 * The window manager is a recording proxy (the ConfirmOverlayManagerLeaseTest pattern):
 * `addView` calls are counted and swallowed (or made to throw when configured), and every
 * other call delegates to the real Robolectric `WindowManager` — the proxy must answer
 * `getDefaultDisplay()` for real, or `ComposeView` construction NPEs and every attach fails
 * for the wrong reason. Other services delegate to the real Robolectric context. No looper
 * idle runs, so no composition is driven.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CardWindowAnchorTest {

    private val addViewCalls = AtomicInteger(0)
    private val throwOnAddView = AtomicBoolean(false)

    /**
     * Layout params of the last `addView`; the same params instance is mutated by later
     * window updates, so its x/y always read the current placement.
     */
    private val capturedParams = AtomicReference<WindowManager.LayoutParams?>(null)

    /** Every surface event delivered to a `showCard` callback in the current test, in order. */
    private val surfaceEvents: MutableList<CardSurfaceEvent> = ArrayList()

    private lateinit var context: Context

    private fun recordingWindowContext(base: Context): Context = object : ContextWrapper(base) {
        override fun getSystemService(name: String): Any {
            if (name != Context.WINDOW_SERVICE) return super.getSystemService(name)
            val real = super.getSystemService(name) as WindowManager
            val handler = InvocationHandler { _, method, args ->
                if (method.name == "addView") {
                    addViewCalls.incrementAndGet()
                    capturedParams.set(args?.getOrNull(1) as? WindowManager.LayoutParams)
                    if (throwOnAddView.get()) throw UnsupportedOperationException("addView boom")
                    null
                } else {
                    try {
                        method.invoke(real, *(args ?: emptyArray<Any>()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException ?: e
                    }
                }
            }
            return Proxy.newProxyInstance(
                WindowManager::class.java.classLoader,
                arrayOf(WindowManager::class.java),
                handler,
            ) as WindowManager
        }
    }

    @Before
    fun setUp() {
        ShadowSettings.setCanDrawOverlays(true)
        addViewCalls.set(0)
        throwOnAddView.set(false)
        surfaceEvents.clear()
        capturedParams.set(null)
        context = recordingWindowContext(ApplicationProvider.getApplicationContext())
        AssistantSettings.from(context.applicationContext).setCardPosition(AssistantCardPosition.BELOW)
    }

    @After
    fun tearDown() {
        AssistantSettings.from(context.applicationContext).setCardPosition(AssistantCardPosition.BELOW)
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun entityCard(id: String = "k1"): EntityCard = EntityCard(
        id = id,
        subject = EntityCardSubject.PLACE,
        ref = EntityRef.of(EntityKind.PLACE, 1),
        title = "Albert Heijn Damrak",
        buttons = listOf(
            EntityCardButton("Navigate", CardAction.Navigate(EntityRef.of(EntityKind.PLACE, 1))),
        ),
    )

    private fun countdown() = CardCountdown(totalMs = 15_000L, remainingMs = 15_000L, paused = false, counting = true)

    /** Roomy anchor: pill and dialog end at 320 px of a 1280 px screen. */
    private val roomy = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 1_280)

    /**
     * Measured anchor on a fully published 1000x1280 density-1 frame: pill (16,400,200,50).
     * Above it a card lands at (16,16) 480 px wide; below it at (16,458) — independent of the
     * Robolectric display metrics, which only fill the profile fallback.
     */
    private val measuredAnchor = OverlayGeometry(
        x = 16,
        pillBottomY = 450,
        dialogBottomY = 450,
        screenHeightPx = 1_280,
        screenWidthPx = 1_000,
        density = 1f,
        pillRect = OverlayRect(16, 400, 200, 50),
    )

    @Test
    fun `showCard without any anchor returns false and attaches nothing`() {
        val window = CardWindow(context)

        assertFalse(window.showCard(entityCard(), countdown()) {})
        assertEquals(0, addViewCalls.get())
    }

    @Test
    fun `null anchor keeps the last anchor so a card shows after the overlay hides and stays attached`() {
        val window = CardWindow(context)
        window.onAnchor(roomy)
        window.onAnchor(null)

        assertTrue(
            "the retained anchor lets the card show after the overlay hid",
            window.showCard(entityCard("k1"), countdown()) {},
        )
        assertEquals(1, addViewCalls.get())

        // A second null (repeated overlay hide) must not dismiss the visible card: the
        // next show reuses the still-attached window instead of attaching a new one.
        window.onAnchor(null)
        assertTrue(window.showCard(entityCard("k2"), countdown()) {})
        assertEquals("the window was never dismissed or re-attached", 1, addViewCalls.get())
    }

    @Test
    fun `showCard with no room below the anchor returns false and attaches nothing`() {
        val window = CardWindow(context)
        window.onAnchor(OverlayGeometry(x = 16, pillBottomY = 1_200, dialogBottomY = 1_240, screenHeightPx = 1_280))

        assertFalse(window.showCard(entityCard(), countdown()) {})
        assertEquals(0, addViewCalls.get())
    }

    @Test
    fun `main-thread attach failure returns false after the attempt and fires no callback`() {
        throwOnAddView.set(true)
        val window = CardWindow(context)
        window.onAnchor(roomy)

        assertFalse(window.showCard(entityCard(), countdown()) { surfaceEvents += it })

        assertEquals("an inline attach failure is a synchronous refusal: no event fires",
            emptyList<CardSurfaceEvent>(), surfaceEvents.toList())
        assertEquals(1, addViewCalls.get())
    }

    /** Anchor leaving no room for a card: pill/dialog end at 1240 px of a 1280 px screen. */
    private val noRoom = OverlayGeometry(x = 16, pillBottomY = 1_200, dialogBottomY = 1_240, screenHeightPx = 1_280)

    @Test
    fun `successful show reports Attached through the callback`() {
        val window = CardWindow(context)
        window.onAnchor(roomy)

        assertTrue(window.showCard(entityCard("k1"), countdown()) { surfaceEvents += it })

        assertEquals(listOf(CardSurfaceEvent.Attached("k1")), surfaceEvents.toList())
        assertEquals(1, addViewCalls.get())
    }

    @Test
    fun `posted attach failure reports AttachFailed to the callback`() {
        throwOnAddView.set(true)
        val window = CardWindow(context)
        window.onAnchor(roomy)
        val accepted = AtomicBoolean(false)
        // Off-main show: accepted synchronously, attached (here: failed) on the main looper.
        // The join makes the post deterministic — it is enqueued before `runToNextTask`.
        val poster = Thread {
            accepted.set(window.showCard(entityCard("k1"), countdown()) { surfaceEvents += it })
        }
        poster.start()
        poster.join()

        assertTrue(accepted.get())
        shadowOf(Looper.getMainLooper()).runToNextTask()

        assertEquals(listOf(CardSurfaceEvent.AttachFailed("k1")), surfaceEvents.toList())
        assertEquals(1, addViewCalls.get())
    }

    @Test
    fun `no-room anchor change dismisses only the visible card`() {
        val window = CardWindow(context)
        window.onAnchor(roomy)
        assertTrue(window.showCard(entityCard("k1"), countdown()) { surfaceEvents += it })

        window.onAnchor(noRoom)

        assertEquals(
            listOf(CardSurfaceEvent.Attached("k1"), CardSurfaceEvent.Dismissed("k1")),
            surfaceEvents.toList(),
        )

        window.onAnchor(noRoom)
        assertEquals("no card is visible any more, so nothing fires twice",
            2, surfaceEvents.size)
    }

    @Test
    fun `hidden card gets no Dismissed when the anchor loses room`() {
        val window = CardWindow(context)
        window.onAnchor(roomy)
        assertTrue(window.showCard(entityCard("k1"), countdown()) { surfaceEvents += it })
        window.hideCard("k1", CardHideReason.CLOSED)

        window.onAnchor(noRoom)

        assertEquals(listOf(CardSurfaceEvent.Attached("k1")), surfaceEvents.toList())
    }

    @Test
    fun `hiding a replaced card keeps the replacement card live callback`() {
        val window = CardWindow(context)
        window.onAnchor(roomy)
        assertTrue(window.showCard(entityCard("k1"), countdown()) { surfaceEvents += it })
        assertTrue(window.showCard(entityCard("k2"), countdown()) { surfaceEvents += it })

        // The Stage hides the replaced card after the new one attaches; CardWindow must
        // release only the hidden card's callback, never the replacement's.
        window.hideCard("k1", CardHideReason.REPLACED)
        window.onAnchor(noRoom)

        assertEquals(
            listOf(
                CardSurfaceEvent.Attached("k1"),
                CardSurfaceEvent.Attached("k2"),
                CardSurfaceEvent.Dismissed("k2"),
            ),
            surfaceEvents.toList(),
        )
    }

    @Test
    fun `showCard without the overlay permission returns false and attaches nothing`() {
        ShadowSettings.setCanDrawOverlays(false)
        val window = CardWindow(context)
        window.onAnchor(roomy)

        assertFalse(window.showCard(entityCard(), countdown()) {})
        assertEquals(0, addViewCalls.get())
    }

    @Test
    fun `showCard places the card at the preferred above position from settings`() {
        AssistantSettings.from(context.applicationContext).setCardPosition(AssistantCardPosition.ABOVE)
        val window = CardWindow(context)
        window.onAnchor(measuredAnchor)

        assertTrue(window.showCard(entityCard("k1"), countdown()) {})

        val params = capturedParams.get()
        assertEquals(16, params?.x)
        assertEquals(16, params?.y)
        assertEquals(480, params?.width)
    }

    @Test
    fun `anchor update rereads the preferred position from settings`() {
        val window = CardWindow(context)
        window.onAnchor(measuredAnchor)
        assertTrue(window.showCard(entityCard("k1"), countdown()) {})
        assertEquals(458, capturedParams.get()?.y)

        AssistantSettings.from(context.applicationContext).setCardPosition(AssistantCardPosition.ABOVE)
        window.onAnchor(measuredAnchor)

        assertEquals("the new preference moves the visible card above the anchor", 16, capturedParams.get()?.y)
    }

    @Test
    fun `show, anchor update and hide leave the stored card and pill positions untouched`() {
        val settings = AssistantSettings.from(context.applicationContext)
        settings.setCardPosition(AssistantCardPosition.ABOVE)
        settings.setPillPosition(123, 456)
        val window = CardWindow(context)
        window.onAnchor(measuredAnchor)
        assertTrue(window.showCard(entityCard("k1"), countdown()) {})
        window.onAnchor(measuredAnchor)
        window.hideCard("k1", CardHideReason.CLOSED)

        assertEquals(AssistantCardPosition.ABOVE, settings.cardPosition())
        assertEquals(123, settings.pillX())
        assertEquals(456, settings.pillY())
    }

    /**
     * Seeds the private in-memory drag offset the way the Compose `cardDrag` gesture would
     * (reflection only, no production visibility change), so the reset/preserve wiring in
     * `onAnchor`/`showLocked`/`dismiss` is observable through the captured window params.
     */
    private fun seedDragOffset(window: CardWindow, xPx: Float, yPx: Float) {
        dragField("dragOffsetXPx").setFloat(window, xPx)
        dragField("dragOffsetYPx").setFloat(window, yPx)
    }

    private fun dragOffsetX(window: CardWindow): Float = dragField("dragOffsetXPx").getFloat(window)

    private fun dragOffsetY(window: CardWindow): Float = dragField("dragOffsetYPx").getFloat(window)

    private fun dragField(name: String): Field =
        CardWindow::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test
    fun `drag offset is preserved across anchor updates and reset on show and dismiss`() {
        val window = CardWindow(context)
        window.onAnchor(measuredAnchor)
        assertTrue(window.showCard(entityCard("k1"), countdown()) {})
        assertEquals(16, capturedParams.get()?.x)
        assertEquals(458, capturedParams.get()?.y)

        // A seeded drag offset survives an anchor update: onAnchor reapplies it to the
        // (unchanged) base and writes the renormalized offset back.
        seedDragOffset(window, 40f, 20f)
        window.onAnchor(measuredAnchor)
        assertEquals(56, capturedParams.get()?.x)
        assertEquals(478, capturedParams.get()?.y)
        assertEquals(40f, dragOffsetX(window), 0.001f)
        assertEquals(20f, dragOffsetY(window), 0.001f)

        // Showing a new card resets the offset: the window returns to the base placement.
        assertTrue(window.showCard(entityCard("k2"), countdown()) {})
        assertEquals(16, capturedParams.get()?.x)
        assertEquals(458, capturedParams.get()?.y)
        assertEquals(0f, dragOffsetX(window), 0.001f)
        assertEquals(0f, dragOffsetY(window), 0.001f)

        // Dismissing through a no-room anchor also clears the offset before the next show.
        seedDragOffset(window, 40f, 20f)
        window.onAnchor(noRoom)
        assertEquals(0f, dragOffsetX(window), 0.001f)
        assertEquals(0f, dragOffsetY(window), 0.001f)

        window.onAnchor(measuredAnchor)
        assertTrue(window.showCard(entityCard("k3"), countdown()) {})
        assertEquals(16, capturedParams.get()?.x)
        assertEquals(458, capturedParams.get()?.y)
    }
}

/*
 * Logic Verified: CardWindow.showCard returns false without attaching when no anchor is
 * known, when the anchor leaves no room, and when the overlay permission is missing;
 * onAnchor(null) keeps the last non-null anchor (a card still shows after the overlay
 * hides) and never dismisses an attached window (a later show reuses it); the surface
 * callback reports Attached on a successful show, stays silent on an inline attach
 * failure, reports AttachFailed for a posted attach failure, Dismissed only for a
 * still-visible card destroyed by a no-room anchor, and is released per card id by
 * hideCard (a replaced card's hide never drops its replacement's callback).
 * Placement: showCard reads the preferred side from AssistantSettings.cardPosition (an
 * ABOVE preference attaches above the measured anchor), an anchor update re-reads it (a
 * settings change moves the visible card), and show/anchor/hide never overwrite the stored
 * card position or a pre-seeded pill position. Drag wiring: a reflection-seeded drag
 * offset is preserved/reapplied across onAnchor, reset by a new showCard, and cleared by
 * the no-room dismissal — the gesture itself needs a live composition and its math is
 * covered at the pure placeCardLayout seam (CardPlaceLayoutTest); no existing assertion
 * changed.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none shared (recording WindowManager proxy local to this file).
 * Review Status: reviewed round 1; findings fixed in the fix round.
 */
