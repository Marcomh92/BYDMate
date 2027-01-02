package com.bydmate.app.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.voice.AssistantOutputMethod
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.OutputCheck
import com.bydmate.app.voice.SpeechStreamRecord
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceModeProblem
import com.bydmate.app.voice.VoiceUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Where the output check dialog is. */
sealed interface OutputCheckPhase {
    data object Idle : OutputCheckPhase

    /** The method at [index] of the route sounds. */
    data class Playing(val index: Int) : OutputCheckPhase

    /** All methods played: the driver names the one heard. */
    data object Choosing : OutputCheckPhase

    /** A call, the assistant or a stuck voice mode kept the check from running or cut it short. */
    data object Blocked : OutputCheckPhase
}

/** The selected route, its methods and confirmed one, and the check's progress and trouble. */
data class OutputCheckUiState(
    val route: AssistantOutputRoute = VoiceAudioPrefs.DEFAULT_OUTPUT_ROUTE,
    val saved: AssistantOutputMethod? = null,
    val phase: OutputCheckPhase = OutputCheckPhase.Idle,
    val methods: List<AssistantOutputMethod> = emptyList(),
    val voiceModeProblem: VoiceModeProblem? = null,
    /** Methods that made a sound in the last check: the ones the driver can choose. */
    val playedMethods: List<AssistantOutputMethod> = emptyList(),
    /** The driver heard none of the methods in the check just answered. */
    val isNoneHeard: Boolean = false,
)

/** Runs [OutputCheck] for the settings dialog and stores the driver's answer. */
@HiltViewModel
class OutputCheckViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val outputCheck: OutputCheck,
    private val voiceController: VoiceController,
    private val ttsEngine: TtsEngine,
    private val speechStream: SpeechStreamRecord,
) : ViewModel() {

    private val prefs = context.getSharedPreferences(VoiceAudioPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(OutputCheckUiState())
    val state: StateFlow<OutputCheckUiState> = _state.asStateFlow()

    private var checkJob: Job? = null

    /** Shows [route] and its confirmed method. */
    fun showRoute(route: AssistantOutputRoute) {
        val saved = VoiceAudioPrefs.savedMethod(prefs, route)
        _state.update {
            it.copy(route = route, saved = saved, methods = outputCheck.methods(route), isNoneHeard = false)
        }
    }

    /** Plays all methods of the shown route; refused during a call or an assistant session. */
    fun start() {
        if (checkJob?.isCompleted == false) return
        if (isAssistantBusy() || outputCheck.isMediaVolumeOwned() || outputCheck.isCallActive()) {
            showPhase(OutputCheckPhase.Blocked)
            return
        }
        _state.update { it.copy(voiceModeProblem = null, isNoneHeard = false) }
        checkJob = viewModelScope.launch {
            // Main.immediate: a session that starts restores the volume before it ducks anything.
            val watchers = listOf(
                launch {
                    voiceController.state.first { it !is VoiceUiState.Idle }
                    interrupt()
                },
                launch {
                    ttsEngine.speaking.first { it }
                    interrupt()
                },
            )
            val completed = outputCheck.run(_state.value.route) { showPhase(OutputCheckPhase.Playing(it)) }
            watchers.forEach { it.cancel() }
            _state.update {
                it.copy(voiceModeProblem = outputCheck.voiceModeProblem, playedMethods = outputCheck.playedMethods)
            }
            showPhase(if (completed) OutputCheckPhase.Choosing else OutputCheckPhase.Blocked)
        }
    }

    /** Ends a running check, restoring volume and voice mode at once. */
    fun cancel() {
        outputCheck.abort()
        checkJob?.cancel()
        showPhase(OutputCheckPhase.Idle)
    }

    /** Saves [method] for the shown route; null (none heard, or cleared) keeps the default. */
    fun choose(method: AssistantOutputMethod?) {
        val key = VoiceAudioPrefs.outputMethodKey(_state.value.route)
        val editor = prefs.edit()
        if (method == null) editor.remove(key) else editor.putString(key, method.prefValue)
        editor.apply()
        speechStream.forget()
        ttsEngine.reload()
        _state.update { it.copy(saved = method, phase = OutputCheckPhase.Idle, isNoneHeard = false) }
    }

    /** The driver heard no method: keeps the default and says what that means. */
    fun chooseNone() {
        choose(null)
        _state.update { it.copy(isNoneHeard = true) }
    }

    override fun onCleared() {
        outputCheck.abort()
    }

    private fun interrupt() {
        outputCheck.abort()
        checkJob?.cancel()
        showPhase(OutputCheckPhase.Blocked)
    }

    private fun isAssistantBusy(): Boolean = voiceController.state.value !is VoiceUiState.Idle ||
        voiceController.listening.value || ttsEngine.speaking.value

    private fun showPhase(phase: OutputCheckPhase) {
        _state.update { it.copy(phase = phase) }
    }
}
