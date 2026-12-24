@file:Suppress("TooManyFunctions") // one debug screen: a card composable per check of Section 6.2 P8-S2

package com.bydmate.app.ui.debug

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.bydmate.app.R
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.theme.BydTheme
import dagger.hilt.android.EntryPointAccessors

/**
 * Debug-only head-unit spike screen (plan Section 6.2 P8-S2, checks 1-12).
 *
 * Reached from the debug entry on the session-transcripts screen when `BuildConfig.DEBUG` is set;
 * nothing on this screen is part of a production feature. Each card shows the live readout of one
 * check and records a result line that the user can copy into plan Section 11.
 *
 * Polling is bound to the screen lifecycle: [HeadUnitSpikeViewModel.pollWhileVisible] runs while
 * the lifecycle is at least STARTED, so the last-seen anchor of check 10 is stored when the screen
 * goes away and a fresh sleep observation is computed the next time it is shown.
 *
 * The view model is built through [HeadUnitSpikeEntryPoint] rather than `hiltViewModel()` so no
 * Hilt view-model binding for the debug-only class exists in the release component.
 */
@Composable
fun HeadUnitSpikeScreen(
    onBack: () -> Unit,
    viewModel: HeadUnitSpikeViewModel = viewModel(factory = rememberSpikeViewModelFactory()),
) {
    val colors = BydTheme.colors
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.pollWhileVisible() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BydBackButton(onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.spike_title),
                color = colors.textPrimary,
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.weight(1f),
            )
            if (state.busy != SpikeBusy.NONE) {
                Text(text = state.busy.name, color = colors.textSecondary, fontSize = 11.sp)
                Spacer(Modifier.width(8.dp))
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentGreen,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = colors.divider)
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 10.dp),
        ) {
            item(key = "results") { ResultsCard(state, viewModel) }
            item(key = "tts") { TtsCheckCard(state, viewModel) }
            item(key = "mic") { MicCheckCard(state, viewModel) }
            item(key = "audio") { AudioCheckCard(state, viewModel) }
            item(key = "timeline") { TimelineCheckCard(state, viewModel) }
            item(key = "keystore") { KeystoreCheckCard(state, viewModel) }
            item(key = "clock") { ClockCheckCard(state, viewModel) }
            item(key = "pbap") { PbapCheckCard(state, viewModel) }
            item(key = "seatbelt") { SeatbeltCheckCard(state, viewModel) }
            item(key = "sleep") { SleepCheckCard(state, viewModel) }
            item(key = "rfcomm") { RfcommCheckCard(state, viewModel) }
            item(key = "guide") { GuideCard() }
        }
    }
}

@Composable
private fun rememberSpikeViewModelFactory(): ViewModelProvider.Factory {
    val context = LocalContext.current
    return remember(context) { spikeViewModelFactory(context) }
}

/**
 * Builds the debug-only spike view model from [HeadUnitSpikeEntryPoint] collaborators.
 *
 * Kept out of Hilt's view-model bindings so the release `ViewModelComponent` never references the
 * spike classes; the spike is reachable only behind `BuildConfig.DEBUG`.
 */
private fun spikeViewModelFactory(context: Context): ViewModelProvider.Factory {
    val appContext = context.applicationContext
    val entryPoint = EntryPointAccessors.fromApplication(appContext, HeadUnitSpikeEntryPoint::class.java)
    return viewModelFactory {
        initializer {
            HeadUnitSpikeViewModel(
                context = appContext,
                ttsEngine = entryPoint.ttsEngine(),
                continuousAsr = entryPoint.continuousAsr(),
                tripRecorder = entryPoint.tripRecorder(),
                pbapContactsSource = entryPoint.pbapContactsSource(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultsCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    val colors = BydTheme.colors
    SpikeCard(title = stringResource(R.string.spike_results_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_results_copy),
                onClick = viewModel::copyResults,
                enabled = state.results.isNotEmpty(),
            )
            SpikeButton(
                text = stringResource(R.string.spike_results_clear),
                onClick = viewModel::clearResults,
                enabled = state.results.isNotEmpty(),
                accent = colors.socRed,
            )
        }
        state.status?.let { status ->
            SpikeNote(stringResource(R.string.spike_results_status, status))
        }
        if (state.results.isEmpty()) {
            SpikeNote(stringResource(R.string.spike_results_empty))
        } else {
            state.results.forEach { result ->
                SpikeLine(label = result.item, value = result.value)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TtsCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    val idle = state.busy == SpikeBusy.NONE
    SpikeCard(title = stringResource(R.string.spike_tts_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_tts_speak),
                onClick = viewModel::speakTestPhrase,
                enabled = idle,
            )
            SpikeButton(text = stringResource(R.string.spike_tts_heard), onClick = { viewModel.recordTtsHeard(true) })
            SpikeButton(
                text = stringResource(R.string.spike_tts_not_heard),
                onClick = { viewModel.recordTtsHeard(false) },
            )
        }
        SpikeLine(
            label = stringResource(R.string.spike_tts_state_label),
            value = "ready=${state.ttsReady} speaking=${state.ttsSpeaking}",
        )
        state.ttsProbe?.let { probe ->
            SpikeLine(label = stringResource(R.string.spike_tts_probe_label), value = probe.describe())
        }
        SpikeNote(stringResource(R.string.spike_tts_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MicCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    val idle = state.busy == SpikeBusy.NONE
    SpikeCard(title = stringResource(R.string.spike_mic_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_mic_measure),
                onClick = viewModel::measureMic,
                enabled = idle,
            )
            SpikeButton(
                text = stringResource(R.string.spike_mic_recognize),
                onClick = viewModel::captureAndRecognize,
                enabled = idle,
            )
        }
        SpikeLine(
            label = stringResource(R.string.spike_mic_live_label),
            value = state.micLevelDbfs?.let { formatDb(it) } ?: stringResource(R.string.spike_mic_not_measured),
        )
        SpikeLine(
            label = stringResource(R.string.spike_mic_route_label),
            value = "lang=${state.languageCode.ifBlank { "?" }} ready=${state.asrReady} warm=${state.asrWarm} " +
                "requiresWarm=${state.asrRequiresWarm}",
        )
        state.mic?.let { outcome ->
            SpikeLine(
                label = stringResource(R.string.spike_mic_last_label),
                value = outcome.describe(state.audio.modeName, state.audio.ringerModeName),
            )
        }
        state.stt?.let { outcome ->
            SpikeLine(label = stringResource(R.string.spike_mic_stt_label), value = outcome.describe())
        }
        SpikeNote(stringResource(R.string.spike_mic_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AudioCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_audio_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_audio_record_configs),
                onClick = viewModel::recordPlaybackConfigs,
            )
            SpikeButton(
                text = stringResource(R.string.spike_audio_record_mode),
                onClick = viewModel::recordAudioMode,
            )
        }
        SpikeLine(label = stringResource(R.string.spike_audio_manager_label), value = state.audio.describe())
        val configsError = state.configsError
        if (configsError != null) {
            SpikeLine(
                label = stringResource(R.string.spike_audio_configs_label),
                value = stringResource(R.string.spike_audio_configs_error, configsError),
            )
        } else if (state.configs.isEmpty()) {
            SpikeLine(
                label = stringResource(R.string.spike_audio_configs_label),
                value = stringResource(R.string.spike_audio_configs_none),
            )
        } else {
            val navTag = stringResource(R.string.spike_audio_nav_tag)
            state.configs.forEach { config ->
                val tag = if (config.isNavigationGuidance) " $navTag" else ""
                SpikeLine(
                    label = stringResource(R.string.spike_audio_config_label),
                    value = config.short() + tag,
                )
            }
        }
        SpikeNote(stringResource(R.string.spike_audio_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_timeline_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_timeline_record),
                onClick = viewModel::recordTimelineSummary,
            )
            SpikeButton(
                text = stringResource(R.string.spike_timeline_clear),
                onClick = viewModel::clearTimeline,
                accent = BydTheme.colors.socRed,
            )
        }
        SpikeLine(
            label = stringResource(R.string.spike_timeline_live_label),
            value = "powerState=${state.powerState} tripIgnition=${state.tripIgnition} " +
                "tripStartTs=${state.tripStartTs?.let { formatDateTime(it) } ?: stringResource(R.string.spike_timeline_none)} " +
                "ttsReady=${state.ttsReady} gpsLive=${state.gpsLive} gpsAgeMs=${state.gpsAgeMs} " +
                "gpsAccuracyM=${state.gpsAccuracyM}",
        )
        SpikeLine(
            label = stringResource(R.string.spike_timeline_events_label),
            value = stringResource(R.string.spike_timeline_events_count, state.timeline.size),
        )
        state.timeline.take(MAX_TIMELINE_ROWS).forEach { event ->
            SpikeLine(
                label = formatClock(event.wallMs),
                value = "+${event.elapsedMs / 1000}s ${event.source}: ${event.detail}",
            )
        }
        SpikeNote(stringResource(R.string.spike_timeline_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeystoreCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_keystore_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_keystore_run),
                onClick = viewModel::runKeystoreProbe,
                enabled = state.busy == SpikeBusy.NONE,
            )
        }
        state.keystore?.let { outcome ->
            SpikeLine(
                label = stringResource(R.string.spike_result_label),
                value = "ok=${outcome.ok} ${outcome.summary}",
            )
        }
        SpikeNote(stringResource(R.string.spike_keystore_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClockCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_clock_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(text = stringResource(R.string.spike_clock_record), onClick = viewModel::recordClock)
        }
        SpikeLine(label = stringResource(R.string.spike_clock_now_label), value = formatDateTime(state.clock.nowMs))
        SpikeLine(
            label = stringResource(R.string.spike_clock_tz_label),
            value = "${state.clock.timeZoneId} (${formatOffset(state.clock.offsetMs)})",
        )
        SpikeLine(
            label = stringResource(R.string.spike_clock_boot_label),
            value = formatDateTime(state.clock.bootWallMs),
        )
        SpikeLine(
            label = stringResource(R.string.spike_clock_since_boot_label),
            value = "elapsedMs=${state.clock.elapsedMs} uptimeMs=${state.clock.uptimeMs} " +
                "autoTime=${state.clock.autoTime} autoTimeZone=${state.clock.autoTimeZone} " +
                "persistedTz=${state.clock.persistedTimeZone ?: "?"} locale=${state.clock.localeTag}",
        )
        SpikeNote(stringResource(R.string.spike_clock_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PbapCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_pbap_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_pbap_pull),
                onClick = viewModel::pullCallHistory,
                enabled = state.busy == SpikeBusy.NONE,
            )
        }
        SpikeLine(
            label = stringResource(R.string.spike_pbap_phone_label),
            value = state.phoneConnected.toString(),
        )
        if (state.pbap.isEmpty()) {
            SpikeNote(stringResource(R.string.spike_pbap_empty))
        } else {
            state.pbap.forEach { report ->
                SpikeLine(label = report.path, value = report.describe())
            }
        }
        SpikeNote(stringResource(R.string.spike_pbap_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeatbeltCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_seatbelt_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_seatbelt_buckled),
                onClick = { viewModel.recordSeatbelt(true) },
            )
            SpikeButton(
                text = stringResource(R.string.spike_seatbelt_unbuckled),
                onClick = { viewModel.recordSeatbelt(false) },
            )
        }
        SpikeLine(
            label = stringResource(R.string.spike_seatbelt_live_label),
            value = "seatbeltFL=${state.seatbeltFL} seatbeltFR=${state.seatbeltFR} " +
                "distinctLast5s=${state.seatbeltDistinct}",
        )
        SpikeNote(stringResource(R.string.spike_seatbelt_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SleepCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_sleep_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_sleep_record),
                onClick = viewModel::recordSleep,
            )
        }
        state.sleep?.let { observation ->
            SpikeLine(label = stringResource(R.string.spike_sleep_observation_label), value = observation.describe())
        } ?: SpikeNote(stringResource(R.string.spike_sleep_empty))
        SpikeNote(stringResource(R.string.spike_sleep_note))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RfcommCheckCard(state: HeadUnitSpikeViewModel.UiState, viewModel: HeadUnitSpikeViewModel) {
    SpikeCard(title = stringResource(R.string.spike_rfcomm_title)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SpikeButton(
                text = stringResource(R.string.spike_rfcomm_run),
                onClick = viewModel::runRfcommCoexistence,
                enabled = state.busy == SpikeBusy.NONE,
            )
        }
        state.rfcomm?.let { report ->
            SpikeLine(label = stringResource(R.string.spike_result_label), value = report.describe())
        }
        SpikeNote(stringResource(R.string.spike_rfcomm_note))
    }
}

@Composable
private fun GuideCard() {
    SpikeCard(title = stringResource(R.string.spike_guide_title)) {
        SpikeNote(stringResource(R.string.spike_guide_note))
    }
}

@Composable
private fun SpikeCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = BydTheme.colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = title,
                color = BydTheme.colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
private fun SpikeButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    accent: Color = BydTheme.colors.accentGreen,
) {
    val colors = BydTheme.colors
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(
            text = text,
            color = if (enabled) accent else colors.textMuted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun SpikeLine(label: String, value: String) {
    val colors = BydTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(text = label, color = colors.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(
            text = value,
            color = colors.textPrimary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun SpikeNote(text: String) {
    Text(text = text, color = BydTheme.colors.textMuted, fontSize = 11.sp, lineHeight = 15.sp)
}

private const val MAX_TIMELINE_ROWS = 30
