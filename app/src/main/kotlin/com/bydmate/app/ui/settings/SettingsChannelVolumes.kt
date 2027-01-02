package com.bydmate.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.platform.LegacyHeadUnit
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.theme.BydTheme

/** The settings row that opens the dialog with the level of every audio channel of the car. */
@Composable
internal fun ChannelVolumesRow(viewModel: ChannelVolumesViewModel = hiltViewModel()) {
    var isOpen by remember { mutableStateOf(false) }
    SettingActionRow(
        title = stringResource(R.string.settings_channel_volumes_title),
        description = stringResource(R.string.settings_channel_volumes_description),
        buttonLabel = stringResource(R.string.settings_channel_volumes_button),
        onClick = {
            Trace.event(TraceArea.USER, "settings_channel_volumes_open")
            isOpen = true
        },
    )
    if (isOpen) {
        ChannelVolumesDialog(viewModel = viewModel, onClose = { isOpen = false })
    }
}

@Composable
private fun ChannelVolumesDialog(viewModel: ChannelVolumesViewModel, onClose: () -> Unit) {
    val colors = BydTheme.colors
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    // Reading stops with the dialog and while the app is not visible.
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.watch() }
    }

    AppAlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.settings_channel_volumes_title), color = colors.textPrimary) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingHint(stringResource(R.string.settings_channel_volumes_hint))
                entries.forEach { entry -> ChannelRow(entry = entry, onStep = viewModel::step) }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_channel_volumes_close), color = colors.accentGreen)
            }
        },
    )
}

@Composable
private fun ChannelRow(entry: ChannelEntry, onStep: (stream: Int, delta: Int) -> Unit) {
    val colors = BydTheme.colors
    val channel = entry.channel
    val canChange = channel.stream != ChannelVolumesViewModel.MUTE_STREAM
    val nameRes = channelNameRes(channel.stream, LegacyHeadUnit.isAndroid10)
    val name = if (nameRes != null) {
        stringResource(nameRes)
    } else {
        stringResource(R.string.settings_channel_volumes_unknown, channel.stream)
    }
    val level = stringResource(
        R.string.settings_channel_volumes_level,
        channel.stream,
        channel.level,
        channel.max,
    )
    val details = if (channel.isMuted) {
        "$level · ${stringResource(R.string.settings_channel_volumes_muted)}"
    } else {
        level
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = name, color = colors.textPrimary, fontSize = 16.sp)
            Text(text = details, color = colors.textSecondary, fontSize = 14.sp)
            entry.notTaken?.let {
                Text(
                    text = stringResource(R.string.settings_channel_volumes_not_taken, it),
                    color = colors.accentOrange,
                    fontSize = 14.sp,
                )
            }
        }
        StepButton(
            label = "−",
            enabled = canChange && channel.level > channel.min,
            onClick = { onStep(channel.stream, -1) },
        )
        StepButton(
            label = "+",
            enabled = canChange && channel.level < channel.max,
            onClick = { onStep(channel.stream, 1) },
        )
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    SetupSecondaryButton(
        text = label,
        onClick = onClick,
        modifier = Modifier.widthIn(min = 56.dp).heightIn(min = 48.dp),
        enabled = enabled,
    )
}

/**
 * Returns the name of [stream], or null when it has none we know. The car's own streams (12 and
 * up) are numbered differently on Android 10, where only 14, navigation, is known.
 */
@StringRes
internal fun channelNameRes(stream: Int, isAndroid10: Boolean): Int? {
    if (isAndroid10 && stream >= FIRST_CUSTOM_STREAM) {
        return R.string.settings_channel_volumes_stream_navigation.takeIf { stream == ANDROID_10_NAVIGATION }
    }
    return STREAM_NAMES.getOrNull(stream)
}

private const val FIRST_CUSTOM_STREAM = 12
private const val ANDROID_10_NAVIGATION = 14

// Indexed by stream number, as on the Android 13 head units.
private val STREAM_NAMES = listOf(
    R.string.settings_channel_volumes_stream_call,
    R.string.settings_channel_volumes_stream_system,
    R.string.settings_channel_volumes_stream_ring,
    R.string.settings_channel_volumes_stream_media,
    R.string.settings_channel_volumes_stream_alarm,
    R.string.settings_channel_volumes_stream_notification,
    R.string.settings_channel_volumes_stream_bluetooth_call,
    R.string.settings_channel_volumes_stream_enforced_system,
    R.string.settings_channel_volumes_stream_dtmf,
    R.string.settings_channel_volumes_stream_tts,
    R.string.settings_channel_volumes_stream_accessibility,
    R.string.settings_channel_volumes_stream_assistant,
    R.string.settings_channel_volumes_stream_fm,
    R.string.settings_channel_volumes_stream_aux,
    R.string.settings_channel_volumes_stream_bluetooth_music,
    R.string.settings_channel_volumes_stream_navigation,
    R.string.settings_channel_volumes_stream_mute,
    R.string.settings_channel_volumes_stream_voice,
)
