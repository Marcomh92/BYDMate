package com.bydmate.app.ui.debug

import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P4-T1/L8 successor for the deleted v1 AgentChatViewModelTest: the rewritten debug VM maps a
 * typed [AssistantEngine.startTurn] outcome onto chat lines. Adversary angles: a completed turn
 * with no usable reply text, a failure with no typed key, and sends racing the busy flag.
 *
 * P7-U3: the VM carries no display text for notices — it emits
 * [AgentChatViewModel.ChatLine.notice] (`CANCELLED`/`NO_REPLY`/`DISABLED`/`ERROR`) and the screen
 * maps each kind to a string resource. Only `ERROR` lines carry text, and that text is the raw
 * diagnostic `failure.key` the screen formats into `agent_chat_error`; it is never localized here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val engine = mockk<AssistantEngine>()

    @Before fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun output(
        outcome: TurnOutcome,
        reply: String? = null,
        failure: AssistantFailure? = null,
    ): TurnOutput = mockk {
        every { this@mockk.outcome } returns outcome
        every { finalReply } returns reply
        every { this@mockk.failure } returns failure
    }

    private fun stubTurn(output: TurnOutput) {
        coEvery { engine.startTurn(any()) } returns output
    }

    @Test fun `send runs a typed turn and shows the reply after the user line`() = runTest {
        stubTurn(output(TurnOutcome.COMPLETED, reply = "The charge is fine."))
        val vm = AgentChatViewModel(engine)

        vm.send("  how is the charge  ")
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.uiState.value.busy)
        assertEquals(
            listOf(
                AgentChatViewModel.ChatLine(true, "how is the charge"),
                AgentChatViewModel.ChatLine(false, "The charge is fine."),
            ),
            vm.uiState.value.lines,
        )
        coVerify(exactly = 1) { engine.startTurn(TurnInput.typed("how is the charge")) }
    }

    @Test fun `completed turn with blank reply emits a NO_REPLY notice with empty text`() = runTest {
        stubTurn(output(TurnOutcome.COMPLETED, reply = "   "))
        val vm = AgentChatViewModel(engine)

        vm.send("status")
        testDispatcher.scheduler.advanceUntilIdle()

        // The screen renders agent_chat_no_reply from the notice kind; the VM carries no display text.
        assertEquals(
            AgentChatViewModel.ChatLine(false, "", AgentChatViewModel.Notice.NO_REPLY),
            vm.uiState.value.lines.last(),
        )
        assertFalse(vm.uiState.value.busy)
    }

    @Test fun `completed turn with null reply emits a NO_REPLY notice`() = runTest {
        stubTurn(output(TurnOutcome.COMPLETED, reply = null))
        val vm = AgentChatViewModel(engine)

        vm.send("status")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            AgentChatViewModel.ChatLine(false, "", AgentChatViewModel.Notice.NO_REPLY),
            vm.uiState.value.lines.last(),
        )
    }

    @Test fun `cancelled turn emits a CANCELLED notice with empty text`() = runTest {
        stubTurn(output(TurnOutcome.CANCELLED))
        val vm = AgentChatViewModel(engine)

        vm.send("status")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(
            AgentChatViewModel.ChatLine(false, "", AgentChatViewModel.Notice.CANCELLED),
            vm.uiState.value.lines.last(),
        )
        assertFalse(vm.uiState.value.busy)
    }

    @Test fun `failed turn with DISABLED emits a DISABLED notice not the failure key`() = runTest {
        stubTurn(output(TurnOutcome.FAILED, failure = AssistantFailure.DISABLED))
        val vm = AgentChatViewModel(engine)

        vm.send("status")
        testDispatcher.scheduler.advanceUntilIdle()

        // DISABLED is its own notice kind: full-line equality pins text == "" — the diagnostic
        // key (AssistantFailure.DISABLED.key) must not leak into the display text.
        assertEquals(
            AgentChatViewModel.ChatLine(false, "", AgentChatViewModel.Notice.DISABLED),
            vm.uiState.value.lines.last(),
        )
    }

    @Test fun `failed turn emits an ERROR notice carrying the failure key verbatim`() = runTest {
        stubTurn(output(TurnOutcome.FAILED, failure = AssistantFailure.NO_CONNECTION))
        val vm = AgentChatViewModel(engine)

        vm.send("status")
        testDispatcher.scheduler.advanceUntilIdle()
        // agent_chat_error ("Error: %1$s" / "Ошибка: %1$s") is formatted by the screen with this key:
        // the VM text is the raw diagnostic key, never a localized "Error: ..." prefix.
        assertEquals(
            AgentChatViewModel.ChatLine(false, "no_connection", AgentChatViewModel.Notice.ERROR),
            vm.uiState.value.lines.last(),
        )

        stubTurn(output(TurnOutcome.FAILED, failure = null))
        vm.send("again")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(
            AgentChatViewModel.ChatLine(false, "internal_error", AgentChatViewModel.Notice.ERROR),
            vm.uiState.value.lines.last(),
        )
        assertFalse(vm.uiState.value.busy)
    }

    @Test fun `blank send is ignored without calling the engine`() = runTest {
        stubTurn(output(TurnOutcome.COMPLETED, reply = "never"))
        val vm = AgentChatViewModel(engine)

        vm.send("   ")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value.lines.isEmpty())
        coVerify(exactly = 0) { engine.startTurn(any()) }
    }

    @Test fun `send while a turn is in flight is ignored`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { engine.startTurn(any()) } coAnswers {
            gate.await()
            output(TurnOutcome.COMPLETED, reply = "done")
        }
        val vm = AgentChatViewModel(engine)

        vm.send("first")
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.uiState.value.busy)

        vm.send("second")
        testDispatcher.scheduler.runCurrent()
        gate.complete(Unit)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { engine.startTurn(any()) }
        assertEquals(listOf("first", "done"), vm.uiState.value.lines.map { it.text })
    }
}
