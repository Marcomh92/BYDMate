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
 * guard is a single nullable job (a second tap while busy must die silently), and the executor is
 * an untrusted collaborator (blank messages, thrown failures, cancellation). Each test below
 * attacks one of those from a distinct angle.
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
        toasts = mutableListOf()
        executor = mockk()
        val appContext: Context = ApplicationProvider.getApplicationContext()
        overlay = spyk(CardOverlayManager(appContext, mockk(relaxed = true)))
        appStrings = mockk()
        every { appStrings.get(R.string.card_action_done) } returns DONE_FALLBACK
        every { appStrings.get(R.string.card_action_failed) } returns FAILED_FALLBACK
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
        assertEquals(listOf("Маршрут построен"), toasts)
        coVerify { executor.execute(CardAction.StartRoute("Дом, Ленина 1")) }
    }

    @Test fun `failed outcome toasts the navigator message`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Failed("Нет связи с навигатором")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.AddStop("АЗС"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("Нет связи с навигатором"), toasts)
    }

    @Test fun `blank success message falls back to the localized done string`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("   ")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("Дом"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(DONE_FALLBACK), toasts)
        verify { appStrings.get(R.string.card_action_done) }
    }

    @Test fun `missing failure message falls back to the localized failed string`() {
        coEvery { executor.execute(any()) } returns CardActionOutcome.Failed(null)
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.AddStop("АЗС"))
            ?: fail("injectCards must wire overlay.onAction")

        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf(FAILED_FALLBACK), toasts)
        verify { appStrings.get(R.string.card_action_failed) }
    }

    @Test fun `second tap while one is in flight is ignored`() {
        val calls = AtomicInteger(0)
        val gate = CompletableDeferred<CardActionOutcome>()
        coEvery { executor.execute(any()) } coAnswers { calls.incrementAndGet(); gate.await() }
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("A"))
            ?: fail("injectCards must wire overlay.onAction")
        awaitTrue { calls.get() == 1 }
        overlay.onAction?.invoke(CardAction.AddStop("B"))
        Thread.sleep(300)

        assertEquals("an in-flight tap must be dropped, not queued", 1, calls.get())
        assertTrue("no toast while the first tap is still running", toasts.isEmpty())

        gate.complete(CardActionOutcome.Ok("ok-msg"))
        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("ok-msg"), toasts)
        assertEquals(1, calls.get())
    }

    @Test fun `executor failure is contained without a toast and releases the guard`() {
        coEvery { executor.execute(any()) } throws RuntimeException("nav down")
        controller.injectCards(overlay, executor)

        overlay.onAction?.invoke(CardAction.StartRoute("A"))
            ?: fail("injectCards must wire overlay.onAction")
        Thread.sleep(500)
        assertTrue("a failed tap must stay silent", toasts.isEmpty())

        coEvery { executor.execute(any()) } returns CardActionOutcome.Ok("recovered")
        overlay.onAction?.invoke(CardAction.StartRoute("A"))
        awaitTrue { toasts.isNotEmpty() }
        assertEquals(listOf("recovered"), toasts)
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
        assertEquals(listOf("after-cancel"), toasts)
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
    }
}

// Logic Verified: injectCards geometry/action wiring + seed; Ok/Failed message vs fallback mapping;
// in-flight tap drop; executor failure containment + guard release; CancellationException rethrow.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (mockk for CardActionExecutor/CardSurfaceArbiter/AppStrings; real
// CardOverlayManager spied for hook routing; showToast seam records instead of Toast).
// Review Status: not yet reviewed.
