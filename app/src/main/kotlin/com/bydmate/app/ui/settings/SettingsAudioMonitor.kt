package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.diagnostics.AudioMonitorRecorder
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea

/**
 * The audio and voice monitoring toggle with the button that saves its logs, as rows of a settings
 * card. Starts with a divider, so it follows another row.
 */
@Composable
internal fun AudioMonitorRows(viewModel: AudioMonitorViewModel = hiltViewModel()) {
    val recorder by viewModel.recorderState.collectAsStateWithLifecycle()
    val save by viewModel.saveState.collectAsStateWithLifecycle()

    SettingDivider()
    SettingToggleRow(
        title = stringResource(R.string.settings_audio_monitor_title),
        traceId = "audio_monitor",
        description = stringResource(R.string.settings_audio_monitor_description),
        checked = recorder.isOn,
        onCheckedChange = viewModel::setEnabled,
    )
    SettingActionRow(
        title = stringResource(R.string.settings_audio_monitor_logs_title),
        description = stringResource(R.string.settings_audio_monitor_logs_description),
        buttonLabel = stringResource(
            if (save.isSaving) R.string.settings_audio_monitor_saving else R.string.settings_audio_monitor_save,
        ),
        onClick = {
            Trace.event(TraceArea.USER, "settings_audio_monitor_save")
            viewModel.save()
        },
        enabled = !save.isSaving,
    )
    save.result?.let { SettingHint(saveResultText(it)) }
}

@Composable
private fun saveResultText(result: AudioMonitorRecorder.Export): String = when (result) {
    is AudioMonitorRecorder.Export.Saved -> stringResource(R.string.settings_audio_monitor_saved, result.path)
    AudioMonitorRecorder.Export.Empty -> stringResource(R.string.settings_audio_monitor_empty)
    is AudioMonitorRecorder.Export.Failed -> stringResource(R.string.settings_audio_monitor_failed, result.reason)
}
