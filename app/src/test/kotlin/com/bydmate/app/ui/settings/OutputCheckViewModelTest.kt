package com.bydmate.app.ui.settings

import android.content.Context
import com.bydmate.app.split.fakeSplitSharedPrefs
import com.bydmate.app.voice.AssistantOutputMethod
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.OutputCheck
import com.bydmate.app.voice.SpeechStreamRecord
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceUiState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OutputCheckViewModelTest {

    private val backing = mutableMapOf<String, Any?>()
    private val voiceState = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    private val speaking = MutableStateFlow(false)
    private val listening = MutableStateFlow(false)
    private val outputCheck = mockk<OutputCheck>(relaxed = true)
    private val tts = mockk<TtsEngine>(relaxed = true) {
        every { speaking } returns this@OutputCheckViewModelTest.speaking
    }
    private val stream = mockk<SpeechStreamRecord>(relaxed = true)

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(): OutputCheckViewModel {
        val context = mockk<Context> {
            every { getSharedPreferences(any(), any()) } returns fakeSplitSharedPrefs(backing)
        }
        val controller = mockk<VoiceController> {
            every { state } returns voiceState
            every { this@mockk.listening } returns this@OutputCheckViewModelTest.listening
        }
        coEvery { outputCheck.run(any(), any()) } coAnswers { awaitCancellation() }
        return OutputCheckViewModel(context, outputCheck, controller, tts, stream)
    }

    @Test fun `the choice is saved per channel, none removes only that channel, speech picks it up`() {
        val vm = viewModel()
        val voiceKey = VoiceAudioPrefs.outputMethodKey(AssistantOutputRoute.VOICE)
        val navKey = VoiceAudioPrefs.outputMethodKey(AssistantOutputRoute.NAVIGATION)

        vm.showRoute(AssistantOutputRoute.VOICE)
        vm.choose(AssistantOutputMethod.STREAM_17)
        vm.showRoute(AssistantOutputRoute.NAVIGATION)
        vm.choose(AssistantOutputMethod.STREAM_15)
        assertEquals(mapOf<String, Any?>(voiceKey to "stream_17", navKey to "stream_15"), backing)

        vm.choose(null)

        assertEquals(mapOf<String, Any?>(voiceKey to "stream_17"), backing)
        verify(exactly = 3) { stream.forget() }
        verify(exactly = 3) { tts.reload() }
    }

    @Test fun `none removes the saved method and shows the hint until the next action`() {
        val vm = viewModel()
        val key = VoiceAudioPrefs.outputMethodKey(AssistantOutputRoute.VOICE)
        val next = listOf<Pair<String, () -> Unit>>(
            "other choice" to { vm.choose(AssistantOutputMethod.STREAM_17) },
            "other channel" to { vm.showRoute(AssistantOutputRoute.NAVIGATION) },
            "new check" to { vm.start() },
        )
        for ((name, action) in next) {
            vm.showRoute(AssistantOutputRoute.VOICE)
            vm.choose(AssistantOutputMethod.FOCUS_STREAM_17)

            vm.chooseNone()

            assertEquals(name, null, backing[key])
            assertEquals(name, null, vm.state.value.saved)
            assertEquals(name, true, vm.state.value.isNoneHeard)

            action()

            assertEquals(name, false, vm.state.value.isNoneHeard)
        }
    }

    @Test fun `start is refused during a session, speech, a call or another volume hold`() {
        val vm = viewModel()
        val blockers: List<Pair<String, (Boolean) -> Unit>> = listOf(
            "session" to { on -> voiceState.value = if (on) VoiceUiState.Listening else VoiceUiState.Idle },
            "listening" to { on -> listening.value = on },
            "speech" to { on -> speaking.value = on },
            "call" to { on -> every { outputCheck.isCallActive() } returns on },
            "volume hold" to { on -> every { outputCheck.isMediaVolumeOwned() } returns on },
        )
        for ((name, block) in blockers) {
            block(true)
            vm.start()
            assertEquals(name, OutputCheckPhase.Blocked, vm.state.value.phase)
            block(false)
        }
        coVerify(exactly = 0) { outputCheck.run(any(), any()) }
    }

    @Test fun `a session or speech that starts mid-check aborts it`() {
        val starts = listOf<Pair<() -> Unit, () -> Unit>>(
            { voiceState.value = VoiceUiState.Listening } to { voiceState.value = VoiceUiState.Idle },
            { speaking.value = true } to { speaking.value = false },
        )
        val vm = viewModel()
        starts.forEachIndexed { index, (begin, end) ->
            vm.start()
            begin()
            verify(exactly = index + 1) { outputCheck.abort() }
            assertEquals(OutputCheckPhase.Blocked, vm.state.value.phase)
            end()
        }
    }

    @Test fun `only the methods the check played are offered`() {
        val vm = viewModel()
        coEvery { outputCheck.run(any(), any()) } returns true
        every { outputCheck.playedMethods } returns listOf(AssistantOutputMethod.STREAM_17)
        every { outputCheck.voiceModeProblem } returns null

        vm.start()

        assertEquals(OutputCheckPhase.Choosing, vm.state.value.phase)
        assertEquals(listOf(AssistantOutputMethod.STREAM_17), vm.state.value.playedMethods)
    }

    @Test fun `cancel aborts the running check`() {
        val vm = viewModel()
        vm.start()

        vm.cancel()

        verify { outputCheck.abort() }
        assertEquals(OutputCheckPhase.Idle, vm.state.value.phase)
    }
}
