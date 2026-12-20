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
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardHideReason
import com.bydmate.app.assistant.stage.CardSurfaceEvent
import com.bydmate.app.ui.overlay.OverlayGeometry
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
        context = recordingWindowContext(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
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
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none shared (recording WindowManager proxy local to this file).
 * Review Status: not yet reviewed.
 */
