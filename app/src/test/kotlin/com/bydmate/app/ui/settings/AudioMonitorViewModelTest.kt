package com.bydmate.app.ui.settings

import com.bydmate.app.diagnostics.AudioMonitorRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioMonitorViewModelTest {

    private val recorder = mockk<AudioMonitorRecorder>(relaxUnitFun = true) {
        every { state } returns MutableStateFlow(AudioMonitorRecorder.State(isOn = false, storedBytes = 0L))
    }

    private fun TestScope.saver() = AudioMonitorSaver(recorder, this, StandardTestDispatcher(testScheduler))

    @Test
    fun `a second save is ignored while one runs and the result is published`() = runTest {
        val running = CompletableDeferred<AudioMonitorRecorder.Export>()
        coEvery { recorder.export() } coAnswers { running.await() }
        val viewModel = AudioMonitorViewModel(recorder, saver())

        viewModel.save()
        viewModel.save()
        runCurrent()
        assertEquals(AudioMonitorSaver.State(isSaving = true), viewModel.saveState.value)
        coVerify(exactly = 1) { recorder.export() }

        running.complete(AudioMonitorRecorder.Export.Empty)
        runCurrent()
        assertEquals(
            AudioMonitorSaver.State(isSaving = false, result = AudioMonitorRecorder.Export.Empty),
            viewModel.saveState.value,
        )

        viewModel.save()
        runCurrent()
        coVerify(exactly = 2) { recorder.export() }
    }

    @Test
    fun `a throwing export ends the save as failed`() = runTest {
        coEvery { recorder.export() } throws IllegalStateException("boom")
        val saver = saver()

        saver.save()
        runCurrent()

        assertEquals(
            AudioMonitorSaver.State(isSaving = false, result = AudioMonitorRecorder.Export.Failed("boom")),
            saver.state.value,
        )
    }

    @Test
    fun `the toggle goes to the recorder`() = runTest {
        val viewModel = AudioMonitorViewModel(recorder, saver())

        viewModel.setEnabled(true)
        viewModel.setEnabled(false)

        verifyOrder {
            recorder.setEnabled(true)
            recorder.setEnabled(false)
        }
        verify(exactly = 2) { recorder.setEnabled(any()) }
    }
}
