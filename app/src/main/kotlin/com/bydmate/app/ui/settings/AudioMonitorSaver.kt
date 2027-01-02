package com.bydmate.app.ui.settings

import com.bydmate.app.di.AssistantApplicationScope
import com.bydmate.app.diagnostics.AudioMonitorRecorder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Saves the audio monitor logs for the settings page. Process-wide, so a running save and its
 * result outlive the page and its view model.
 */
@Singleton
class AudioMonitorSaver @Inject constructor(
    private val recorder: AudioMonitorRecorder,
    @AssistantApplicationScope private val scope: CoroutineScope,
    @Named("io") private val io: CoroutineDispatcher,
) {
    /** [result] is the outcome of the latest finished save, null before the first and while saving. */
    data class State(val isSaving: Boolean = false, val result: AudioMonitorRecorder.Export? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Exports the logs off the main thread; ignored while a save is running. A throwing export is
     * published as [AudioMonitorRecorder.Export.Failed], so the save always ends.
     */
    fun save() {
        val previous = _state.value
        if (previous.isSaving || !_state.compareAndSet(previous, State(isSaving = true))) return
        scope.launch(io) {
            val result = runCatching { recorder.export() }.getOrElse { error ->
                AudioMonitorRecorder.Export.Failed(error.message ?: error.javaClass.simpleName)
            }
            _state.value = State(result = result)
        }
    }
}
