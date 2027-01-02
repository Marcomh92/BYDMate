package com.bydmate.app.ui.settings

import androidx.lifecycle.ViewModel
import com.bydmate.app.diagnostics.AudioMonitorRecorder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** Binds [AudioMonitorRows] to the monitor switch and to saving its logs. */
@HiltViewModel
class AudioMonitorViewModel @Inject constructor(
    private val recorder: AudioMonitorRecorder,
    private val saver: AudioMonitorSaver,
) : ViewModel() {

    val recorderState: StateFlow<AudioMonitorRecorder.State> = recorder.state

    val saveState: StateFlow<AudioMonitorSaver.State> = saver.state

    /** Switches monitoring on or off; the choice is persisted. */
    fun setEnabled(isEnabled: Boolean) {
        recorder.setEnabled(isEnabled)
    }

    /** Saves the collected logs to Downloads, also while monitoring is off. */
    fun save() {
        saver.save()
    }
}
