package com.bydmate.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.setup.SetupGhostButton
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.AssistantOutputMethod
import com.bydmate.app.voice.AssistantOutputRoute
import com.bydmate.app.voice.VoiceModeProblem

/** The row under the output channel selector that opens the in-car output check for [route]. */
@Composable
internal fun OutputCheckRow(route: AssistantOutputRoute, viewModel: OutputCheckViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var isOpen by remember { mutableStateOf(false) }
    LaunchedEffect(route) { viewModel.showRoute(route) }

    val saved = state.saved
    val description = when {
        route == AssistantOutputRoute.AUTO -> stringResource(R.string.settings_output_check_auto_hint)
        saved != null -> stringResource(R.string.settings_output_check_saved, stringResource(saved.labelRes()))
        else -> stringResource(R.string.settings_output_check_hint)
    }
    SettingActionRow(
        title = stringResource(R.string.settings_output_check_title),
        description = description,
        buttonLabel = stringResource(R.string.settings_output_check_button),
        onClick = {
            Trace.event(TraceArea.USER, "settings_output_check_open", "route" to route.prefValue)
            isOpen = true
        },
        enabled = route != AssistantOutputRoute.AUTO,
    )
    if (isOpen) {
        OutputCheckDialog(state = state, viewModel = viewModel, onClose = { isOpen = false })
    }
}

@Composable
private fun OutputCheckDialog(state: OutputCheckUiState, viewModel: OutputCheckViewModel, onClose: () -> Unit) {
    val colors = BydTheme.colors
    // Closing the dialog, leaving the screen or the app ends a running check.
    DisposableEffect(viewModel) { onDispose { viewModel.cancel() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.cancel() }

    AppAlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.settings_output_check_title), color = colors.textPrimary) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutputCheckContent(state = state, viewModel = viewModel)
            }
        },
        confirmButton = {
            TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_output_check_close), color = colors.accentGreen)
            }
        },
    )
}

@Composable
private fun OutputCheckContent(state: OutputCheckUiState, viewModel: OutputCheckViewModel) {
    val methods = state.methods
    when (val phase = state.phase) {
        OutputCheckPhase.Idle -> {
            SettingHint(stringResource(R.string.settings_output_check_intro))
            if (state.isNoneHeard) SettingHint(stringResource(R.string.settings_output_check_none_hint))
            StartButton(R.string.settings_output_check_start, viewModel)
            if (state.saved != null) {
                SetupGhostButton(
                    text = stringResource(R.string.settings_output_check_clear),
                    onClick = { viewModel.choose(null) },
                )
            }
        }
        OutputCheckPhase.Blocked -> {
            val isStuck = state.voiceModeProblem == VoiceModeProblem.STILL_ON
            SettingHint(
                stringResource(
                    if (isStuck) R.string.settings_output_check_voice_mode_stuck
                    else R.string.settings_output_check_blocked,
                ),
            )
            StartButton(R.string.settings_output_check_again, viewModel)
        }
        is OutputCheckPhase.Playing -> {
            val method = methods.getOrNull(phase.index) ?: return
            Text(
                text = stringResource(
                    R.string.settings_output_check_playing,
                    phase.index + 1,
                    methods.size,
                    stringResource(method.labelRes()),
                ),
                color = BydTheme.colors.textPrimary,
            )
            SetupGhostButton(
                text = stringResource(R.string.settings_cancel_button),
                onClick = viewModel::cancel,
            )
        }
        OutputCheckPhase.Choosing -> {
            val problem = state.voiceModeProblem
            if (problem == VoiceModeProblem.NOT_SWITCHED_ON) {
                SettingHint(stringResource(R.string.settings_output_check_voice_mode_failed))
            }
            if (problem == VoiceModeProblem.STILL_ON) {
                SettingHint(stringResource(R.string.settings_output_check_voice_mode_stuck))
            }
            SettingHint(stringResource(R.string.settings_output_check_question))
            methods.forEachIndexed { index, method ->
                // Not played, so it cannot have been heard; the numbers stay as spoken.
                if (method !in state.playedMethods) return@forEachIndexed
                SetupSecondaryButton(
                    text = "${index + 1}. ${stringResource(method.labelRes())}",
                    onClick = {
                        Trace.event(TraceArea.USER, "settings_output_check_choice", "method" to method.prefValue)
                        viewModel.choose(method)
                    },
                )
            }
            SetupGhostButton(
                text = stringResource(R.string.settings_output_check_none),
                onClick = {
                    Trace.event(TraceArea.USER, "settings_output_check_choice", "method" to "none")
                    viewModel.chooseNone()
                },
            )
            StartButton(R.string.settings_output_check_again, viewModel)
        }
    }
}

@Composable
private fun StartButton(@StringRes label: Int, viewModel: OutputCheckViewModel) {
    SetupSecondaryButton(
        text = stringResource(label),
        onClick = viewModel::start,
        modifier = Modifier.fillMaxWidth(),
    )
}

@StringRes
@Suppress("CyclomaticComplexMethod") // one label per method
private fun AssistantOutputMethod.labelRes(): Int = when (this) {
    AssistantOutputMethod.VOICE_MODE_STREAM_17 -> R.string.settings_output_method_voice_mode_17
    AssistantOutputMethod.STREAM_17 -> R.string.settings_output_method_stream_17
    AssistantOutputMethod.FOCUS_STREAM_17 -> R.string.settings_output_method_focus_stream_17
    AssistantOutputMethod.FOCUS_STREAM_15 -> R.string.settings_output_method_focus_stream_15
    AssistantOutputMethod.ASSISTANT_USAGE -> R.string.settings_output_method_assistant
    AssistantOutputMethod.ACCESSIBILITY_USAGE -> R.string.settings_output_method_accessibility
    AssistantOutputMethod.CALL_USAGE -> R.string.settings_output_method_call
    AssistantOutputMethod.CALL_USAGE_SPEAKER -> R.string.settings_output_method_call_speaker
    AssistantOutputMethod.STREAM_6 -> R.string.settings_output_method_stream_6
    AssistantOutputMethod.STREAM_14 -> R.string.settings_output_method_stream_14
    AssistantOutputMethod.STREAM_15 -> R.string.settings_output_method_stream_15
    AssistantOutputMethod.NAVIGATION_USAGE -> R.string.settings_output_method_navigation
    AssistantOutputMethod.NOTIFICATION_EVENT_USAGE -> R.string.settings_output_method_notification_event
    AssistantOutputMethod.NOTIFICATION_USAGE -> R.string.settings_output_method_notification
}
