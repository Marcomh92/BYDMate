package com.bydmate.app.voice

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.testutil.awaitTrue
import com.bydmate.app.testutil.awaitVerify
import com.bydmate.app.util.appStringsOver
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * U3: [VoiceController] drives the [AssistantMediaCoordinator] session hooks.
 *
 * Covers the hook calls and their ordering (enterSession before the early media duck,
 * onLeaseSettled after the firmware duck settles, leaveSession after restore/deactivate)
 * through a real PTT session — the policy itself is pinned by AssistantMediaCoordinatorTest.
 * The harness mirrors VoiceControllerSessionTest's factory; no existing test is touched.
 *
 * Explicitly uncovered: the `runChoiceTurn` hooks (private `onChoiceTapped`, no choice
 * harness exists) and the pre-start-cancel teardown (`invokeOnCompletion` when the session
 * never entered — only reachable by cancelling between press and coroutine start).
 */
class VoiceControllerMediaCoordinatorTest {

    private class FakeContinuousAsr(var ready: Boolean) : ContinuousAsr {
        val events = MutableSharedFlow<ContinuousAsrEvent>(extraBufferCapacity = 16)
        override fun isReady(): Boolean = ready
        override fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent> = events
    }

    private fun awaitReleased(controller: VoiceController) = awaitTrue { !controller.sessionActive() }

    private fun quietTtsEngine(): TtsEngine = mockk<TtsEngine>(relaxed = true) {
        every { speaking } returns MutableStateFlow(false)
    }

    @Suppress("LongParameterList") // test factory: mirrors VoiceControllerSessionTest's defaults
    private fun makeController(
        continuousAsr: ContinuousAsr,
        dispatcher: ActionDispatcher,
        ttsEngine: TtsEngine = quietTtsEngine(),
        audioCapture: AudioCapture = mockk<AudioCapture>(relaxed = true).also {
            every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        },
        journal: VoiceJournal = VoiceJournal(),
        earcon: VoiceEarcon = mockk(relaxed = true),
        context: Context = mockk<Context>(relaxed = true),
        agentIdentity: () -> AgentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
        closeAfterCommand: Boolean = false,
        ttsEnabled: Boolean = false,
    ): VoiceController {
        val gate = mockk<VoiceGate>()
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.ttsEnabled() } returns ttsEnabled
        every { gate.closeAfterCommand() } returns closeAfterCommand

        val automationEngine = mockk<AutomationEngine>(relaxed = true)
        val automationResolver = mockk<VoiceAutomationResolver>()
        coEvery { automationResolver.match(any()) } returns null

        return VoiceController(
            audioCapture, dispatcher, earcon, gate,
            automationEngine, automationResolver, context,
            ttsEngine, journal, continuousAsr, agentIdentity = agentIdentity,
            ttsModelManager = mockk(relaxed = true),
            ruStressMarker = RuStressMarker { null },
            selectedTtsVoice = { TtsVoiceCatalog.byId("dmitri") },
            appStrings = appStringsOver(context),
        )
    }

    @Test fun `ptt session start settles the lease and stop leaves the media session`() {
        val audioCapture = mockk<AudioCapture>(relaxed = true).also {
            every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
        }
        val controller = makeController(
            FakeContinuousAsr(ready = true),
            mockk(relaxed = true),
            audioCapture = audioCapture,
        )
        val coordinator = mockk<AssistantMediaCoordinator>(relaxed = true)
        controller.injectAssistantMediaCoordinator(coordinator)

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        // U3.5 ordering: the coordinator session opens before the early media duck, and the
        // lease settles only after the firmware duck had its chance.
        awaitVerify {
            verify(exactly = 1) { coordinator.enterSession() }
            verify(exactly = 1) { coordinator.onLeaseSettled() }
            verifyOrder {
                coordinator.enterSession()
                audioCapture.duckMusic()
                coordinator.onLeaseSettled()
            }
        }

        controller.onPttPressed() // second press stops the session
        awaitReleased(controller)
        // Teardown order: restore/deactivate first, the coordinator resumes last.
        awaitVerify {
            verify(atLeast = 1) { coordinator.leaveSession() }
            verifyOrder {
                audioCapture.restoreMusic(any())
                coordinator.leaveSession()
            }
        }
    }

    // A focus-taking cue before the media handling makes a player stop that then cannot be paused.
    @Test fun `the start cue comes after the media handling only when it takes focus`() {
        for (takesFocus in listOf(false, true)) {
            val audioCapture = mockk<AudioCapture>(relaxed = true).also {
                every { it.captureSession(any(), any<(ShortArray) -> Any?>()) } returns flow { }
            }
            val earcon = mockk<VoiceEarcon>(relaxed = true) { every { stopsPlayers } returns takesFocus }
            val controller = makeController(
                FakeContinuousAsr(ready = true),
                mockk(relaxed = true),
                audioCapture = audioCapture,
                earcon = earcon,
            )
            val coordinator = mockk<AssistantMediaCoordinator>(relaxed = true)
            controller.injectAssistantMediaCoordinator(coordinator)

            controller.onPttPressed()
            awaitTrue { controller.listening.value }

            verify(exactly = 1) { earcon.ok() }
            verifyOrder {
                if (takesFocus) {
                    coordinator.enterSession()
                    audioCapture.duckMusic()
                    earcon.ok()
                } else {
                    earcon.ok()
                    coordinator.enterSession()
                }
            }

            controller.onPttPressed()
            awaitReleased(controller)
        }
    }

    // A focus-taking cue after the resume would stop the player that was just resumed.
    @Test fun `the end cue comes before the resume only when it takes focus`() {
        for (takesFocus in listOf(false, true)) {
            for (isCancelledBeforeStart in listOf(false, true)) {
                val name = "takesFocus=$takesFocus cancelledBeforeStart=$isCancelledBeforeStart"
                val earcon = mockk<VoiceEarcon>(relaxed = true) { every { stopsPlayers } returns takesFocus }
                val controller = makeController(FakeContinuousAsr(ready = true), mockk(relaxed = true), earcon = earcon)
                // Held back until advanced, so the second press lands before the session body runs.
                val held = StandardTestDispatcher()
                if (isCancelledBeforeStart) controller.coroutineDispatcher = held
                val coordinator = mockk<AssistantMediaCoordinator>(relaxed = true)
                controller.injectAssistantMediaCoordinator(coordinator)

                controller.onPttPressed()
                awaitTrue { controller.listening.value }
                controller.onPttPressed()
                if (isCancelledBeforeStart) held.scheduler.advanceUntilIdle()
                awaitReleased(controller)

                awaitVerify {
                    verify(exactly = 1) { earcon.off() }
                    verify(exactly = 1) { coordinator.leaveSession() }
                }
                verifyOrder {
                    if (takesFocus) {
                        earcon.off()
                        coordinator.leaveSession()
                    } else {
                        coordinator.leaveSession()
                        earcon.off()
                    }
                }
                verify(exactly = if (isCancelledBeforeStart) 0 else 1) { coordinator.onLeaseSettled() }
                assertFalse(name, controller.listening.value)
            }
        }
    }

    @Test fun `session without an injected coordinator still starts and stops`() {
        val controller = makeController(FakeContinuousAsr(ready = true), mockk(relaxed = true))

        controller.onPttPressed()
        awaitTrue { controller.listening.value }
        controller.onPttPressed()
        awaitReleased(controller)
    }
}
