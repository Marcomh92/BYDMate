package com.bydmate.app.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.CardActionExecutor
import com.bydmate.app.agent.cards.CardActionOutcome
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.ui.overlay.CardOverlayManager
import com.bydmate.app.ui.overlay.ListeningOverlay
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * U5 voice wiring: [VoiceController.injectCards] hands the card overlay the assistant geometry
 * and routes tapped card actions through [CardActionExecutor] on the controller scope with an
 * in-flight guard, surfacing the outcome as a Toast via the [VoiceController.showToast] seam.
 *
 * Adversary notes: the wiring is two opaque hook assignments (a wrong target compiles fine), the
 * guard is a single nullable job (a second tap while busy must surface the localized busy toast
 * and be dropped, not queued), and the executor is an untrusted collaborator (blank messages,
 * thrown failures, cancellation). Each test below attacks one of those from a distinct angle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CardActionWiringTest {

    private lateinit var toasts: MutableList<String>
    private lateinit var executor: CardActionExecutor
    private lateinit var overlay: CardOverlayManager
    private lateinit var appStrings: AppStrings
    private lateinit var controller: VoiceController

    @Before
    fun setUp() {
        ListeningOverlay.onGeometryChanged = null
        ListeningOverlay.overlayGeometry.value = null
        // Guarded: toasts are appended from the controller scope thread and polled here.
        toasts = java.util.Collections.synchronizedList(mutableListOf())
        executor = mockk()
        val appContext: Context = ApplicationProvider.getApplicationContext()
        overlay = spyk(CardOverlayManager(appContext, mockk(relaxed = true)))
        appStrings = mockk()
        every { appStrings.get(R.string.card_action_done) } returns DONE_FALLBACK
        every { appStrings.get(R.string.card_action_failed) } returns FAILED_FALLBACK
        every { appStrings.get(R.string.card_action_busy) } returns BUSY_FALLBACK
        controller = makeController(appStrings)
        controller.showToast = { toasts += it }
    }

    @After
    fun tearDown() {
        ListeningOverlay.onGeometryChanged = null
        ListeningOverlay.overlayGeometry.value = null
    }

    @Test fun `injectCards routes assistant geometry changes to the card overlay anchor`() {
        controller.injectCards(overlay, executor)

        assertNotNull(ListeningOverlay.onGeometryChanged)
        val geo = OverlayGeometry(x = 16, pillBottomY = 200, dialogBottomY = 320, screenHeightPx = 800)
        ListeningOverlay.onGeometryChanged?.invoke(geo)

        verify { overlay.onAnchor(geo) }
    }

    @Test fun `injectCards seeds the overlay with the current assistant geometry`() {
        val geo = OverlayGeometry(x = 4, pillBottomY = 120, dialogBottomY = 260, screenHeightPx = 800)
        ListeningOverlay.overlayGeometry.value = geo

        controller.injectCards(overlay, executor)

        verify { overlay.onAnchor(geo) }
    }

    @Test fun `injectCards exposes a tap hook that runs the tapped action`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("Маршрут построен")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом, Ленина 1"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        // Untagged outcome: the raw model-facing message is never shown; the generic
        // localized done string is toasted instead.
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
        verify { appStrings.get(R.string.card_action_done) }
        coVerify { executor.execute(CardAction.StartRoute("Дом, Ленина 1")) }
    }

    @Test fun `failed outcome toasts the localized failed fallback, never the raw message`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Failed("Нет связи с навигатором")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.AddStop("АЗС"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(FAILED_FALLBACK), toasts.toList())
        verify { appStrings.get(R.string.card_action_failed) }
    }

    @Test fun `blank success message falls back to the localized done string`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("   ")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
        verify { appStrings.get(R.string.card_action_done) }
    }

    @Test fun `missing failure message falls back to the localized failed string`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Failed(null)
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.AddStop("АЗС"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(FAILED_FALLBACK), toasts.toList())
        verify { appStrings.get(R.string.card_action_failed) }
    }

    @Test fun `second tap while one is in flight gets a busy toast without re-executing`() {
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<CardActionOutcome>()
        coEvery { executor.execute(any()) } coAnswers { calls.incrementAndGet(); gate.await() }
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("A"))
            ?: fail("injectCards must wire overlay.onAction")
        awaitTrue { calls.get() == 1 }
        overlay.onAction?.invoke(CardAction.AddStop("B"))
        awaitTrue { toasts.isNotEmpty() }

        assertEquals("an in-flight tap must be dropped, not queued", 1, calls.get())
        assertEquals(
            "a busy tap must surface the localized busy string, not silence",
            listOf(BUSY_FALLBACK),
            toasts,
        )
        verify { appStrings.get(R.string.card_action_busy) }

        gate.complete(CardActionOutcome.Ok("ok-msg"))
        awaitTrue { toasts.size == 2 }
        // The completed first tap toasts the generic localized fallback, never its raw message.
        assertEquals(listOf(BUSY_FALLBACK, DONE_FALLBACK), toasts.toList())
        assertEquals(1, calls.get())
    }

    @Test fun `tagged outcome toasts the localized reason instead of the raw Russian message`() {
        every { appStrings.get(R.string.nav_feedback_guidance_started) } returns "NAV-STARTED"
        coEvery { executor.execute(any()) } returns
            CardActionOutcome.Ok("Навигация запущена.", "guidance_started", null)
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("NAV-STARTED"), toasts.toList())
    }

    @Test fun `reason and manual tags join reason-first`() {
        every { appStrings.get(R.string.nav_feedback_guidance_started) } returns "REASON"
        every { appStrings.get(R.string.nav_feedback_tap_start) } returns "MANUAL"
        coEvery { executor.execute(any()) } returns
            CardActionOutcome.Ok(
                "Навигация запущена. Нажмите кнопку.",
                "guidance_started",
                "tap_the_start_button",
            )
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("REASON MANUAL"), toasts.toList())
    }

    @Test fun `waypoints dropped prefix maps to the shared dropped feedback`() {
        every { appStrings.get(R.string.nav_feedback_waypoints_dropped) } returns "DROPPED"
        every { appStrings.get(R.string.nav_feedback_stops_dropped) } returns "PICK-STOPS"
        coEvery { executor.execute(any()) } returns
            CardActionOutcome.Ok("Часть остановок. Оставшиеся.", "waypoints_dropped_2", "stops_dropped_add_them_in_maps")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("DROPPED PICK-STOPS"), toasts.toList())
    }

    @Test fun `unknown reason tag falls back to the localized done string, never the raw message`() {
        coEvery { executor.execute(any()) } returns
            CardActionOutcome.Ok("Сырое сообщение.", "future_tag_xyz", null)
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
        verify(exactly = 0) { appStrings.get(R.string.nav_feedback_guidance_started) }
    }

    @Test fun `unknown manual tag poisons the pair back to the localized done string`() {
        every { appStrings.get(R.string.nav_feedback_guidance_started) } returns "REASON"
        coEvery { executor.execute(any()) } returns
            CardActionOutcome.Ok("Сырое сообщение.", "guidance_started", "future_manual_xyz")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
        verify(exactly = 0) { appStrings.get(R.string.nav_feedback_guidance_started) }
    }

    @Test fun `blank message with an unknown tag falls back to the generic strings`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("   ", "future_tag_xyz", null)
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())

        coEvery { executor.execute(any()) } returns CardActionOutcome.Failed(" ", "future_tag_xyz", null)
        overlay.onAction?.invoke(CardAction.AddStop("АЗС"))
        awaitTrue { cardActionJob()?.isCompleted == true }
        awaitTrue { toasts.size == 2 }
        assertEquals(listOf(DONE_FALLBACK, FAILED_FALLBACK), toasts.toList())
    }

    @Test fun `executor failure is contained without a toast and releases the guard`() {
        coEvery { executor.execute(any()) } throws RuntimeException("nav down")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("A"))
            ?: fail("injectCards must wire overlay.onAction")
        awaitTrue { cardActionJob()?.isCompleted == true }
        assertTrue("a failed tap must stay silent", toasts.isEmpty())

        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("recovered")
        overlay.onAction?.invoke(CardAction.StartRoute("A"))
        awaitTrue { toasts.isNotEmpty() }
        // Guard released: the next untagged tap executes and toasts the localized done fallback.
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
    }

    @Test fun `cancellation is rethrown instead of swallowed and releases the guard`() {
        coEvery { executor.execute(any()) } throws CancellationException("scope gone")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("A"))
            ?: fail("injectCards must wire overlay.onAction")

        // The only observation point for the rethrow: a swallowed CancellationException would
        // complete the tap job normally through the generic catch below it.
        awaitTrue { cardActionJob()?.isCompleted == true }
        assertTrue(
            "CancellationException must cancel the tap job, not be swallowed by the generic catch",
            cardActionJob()?.isCancelled == true,
        )

        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("after-cancel")
        overlay.onAction?.invoke(CardAction.AddStop("B"))
        awaitTrue { toasts.isNotEmpty() }
        // Guard released: the next untagged tap executes and toasts the localized done fallback.
        assertEquals(listOf(DONE_FALLBACK), toasts.toList())
    }

    /** Reads the private in-flight tap job: the rethrow contract has no other observation point. */
    private fun cardActionJob(): Job? {
        val field = VoiceController::class.java.getDeclaredField("cardActionJob")
        field.isAccessible = true
        return field.get(controller) as Job?
    }

    private fun awaitTrue(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        if (!condition()) fail("condition not met within ${timeoutMs}ms")
    }

    private fun makeController(appStrings: AppStrings): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns false

        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>(relaxed = true)
        val agentOrchestrator = mockk<AgentOrchestrator>(relaxed = true)

        return VoiceController(
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            gate,
            automationEngine,
            automationResolver,
            agentOrchestrator,
            mockk<Context>(relaxed = true),
            mockk(relaxed = true),
            VoiceJournal(),
            mockk(relaxed = true),
            agentIdentity = { AgentIdentity("Джез", AgentPersona.NAVIGATOR) },
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStrings,
        )
    }

    private companion object {
        const val DONE_FALLBACK = "done-fallback"
        const val FAILED_FALLBACK = "failed-fallback"
        const val BUSY_FALLBACK = "busy-fallback"
    }
}

// Logic Verified: injectCards geometry/action wiring + seed; Ok/Failed message vs fallback mapping;
// in-flight second tap toasts localized busy without re-executing, first tap toast follows; tag-based
// localized feedback (reason-only, reason+manual join order, waypoints_dropped_* prefix, unknown-tag
// generic localized fallback incl. mixed known/unknown pair — the raw outcome message is never toasted);
// executor failure containment + guard release; CancellationException rethrow.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (mockk for CardActionExecutor/CardSurfaceArbiter/AppStrings; real
// CardOverlayManager spied for hook routing; showToast seam records instead of Toast).
// Review Status: not yet reviewed.
