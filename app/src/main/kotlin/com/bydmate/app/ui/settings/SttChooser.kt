package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.SttOfflineSelection
import com.bydmate.app.voice.SttRouteResolver
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.SpeechModelTier
import com.bydmate.app.voice.online.SttModelOption
import com.bydmate.app.voice.online.SttProvider
import com.bydmate.app.voice.online.SttProviderCatalog

/**
 * Settings subpage for speech-recognition model selection: the active language's offline models
 * (download/select/delete, Auto / Cloud-only / selected-model mode chips, and per-model live
 * partial support hints), the online provider and model choice, and the local fallback switch.
 * Mirrors the TTS chooser patterns; state and persistence live in [SettingsViewModel] and
 * [com.bydmate.app.assistant.core.AssistantSettings].
 */
@Composable
internal fun AssistantSttPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenConnection: () -> Unit,
    onOpenLanguage: () -> Unit,
) {
    val colors = BydTheme.colors
    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_stt_title))
    val language = VoiceLanguage.fromCode(state.voiceLanguage)
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_voice_language_row, language.nativeName),
                description = stringResource(R.string.settings_stt_language_hint),
                buttonLabel = stringResource(R.string.settings_voice_language_change),
                onClick = onOpenLanguage,
                style = SettingButtonStyle.Secondary,
            )
        }
    }

    SectionHeader(text = stringResource(R.string.settings_stt_offline_section))
    SettingHint(stringResource(R.string.settings_stt_offline_hint))
    SttOfflineModeCard(state = state, viewModel = viewModel)
    val candidates = AsrModelSpec.candidatesFor(language)
    if (candidates.isEmpty()) {
        SettingHint(stringResource(R.string.settings_stt_no_offline_models, language.nativeName))
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            candidates.forEach { spec ->
                OfflineSpecCard(spec = spec, state = state, viewModel = viewModel)
            }
        }
    }

    SectionHeader(text = stringResource(R.string.settings_stt_online_section))
    SettingHint(stringResource(R.string.settings_stt_online_hint))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SttAutoSourceCard(state = state, onSelectSource = viewModel::setSttSource)
        SttProviderCatalog.ALL.forEach { provider ->
            SttProviderCard(
                provider = provider,
                state = state,
                onSelectSource = viewModel::setSttSource,
                onSelectModel = viewModel::setSttOnlineModel,
                onOpenConnection = onOpenConnection,
            )
        }
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_stt_fallback_title),
                traceId = "stt_local_fallback",
                description = stringResource(R.string.settings_stt_fallback_hint),
                checked = state.sttLocalFallback,
                onCheckedChange = viewModel::setSttLocalFallbackEnabled,
            )
        }
    }
}

@Composable
private fun SttOfflineModeCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    val selected = SttOfflineSelection.fromChoice(state.sttOfflineChoice)
    val explicitSpec = (selected as? SttOfflineSelection.Spec)?.id?.let(AsrModelSpec::byId)
    val autoLabel = stringResource(R.string.settings_stt_mode_auto)
    val cloudLabel = stringResource(R.string.settings_stt_mode_cloud)
    val options = if (explicitSpec != null) {
        listOf(autoLabel, cloudLabel, stringResource(explicitSpec.labelRes))
    } else {
        listOf(autoLabel, cloudLabel)
    }
    val selectedIndex = when {
        selected is SttOfflineSelection.Auto -> 0
        selected is SttOfflineSelection.Cloud -> 1
        explicitSpec != null -> 2
        else -> 0
    }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingChipRow(
                title = stringResource(R.string.settings_stt_mode_title),
                description = stringResource(R.string.settings_stt_mode_hint),
                options = options,
                selectedIndex = selectedIndex,
                onSelect = { index ->
                    when (index) {
                        0 -> viewModel.setSttOfflineChoice(SttRouteResolver.OFFLINE_AUTO)
                        1 -> viewModel.setSttOfflineChoice(SttRouteResolver.OFFLINE_CLOUD)
                    }
                },
            )
        }
    }
}

@Composable
private fun OfflineSpecCard(
    spec: AsrModelSpec,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    val ready = spec.id in state.asrReady
    val progress = state.asrDownloadProgress[spec.id] ?: -1
    val phase = state.asrDownloadPhase[spec.id]
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            if (progress >= 0) {
                val phaseLabel = when (phase) {
                    GigaAmModelManager.Phase.UNPACK -> R.string.settings_voice_model_unpacking
                    else -> R.string.settings_voice_model_downloading
                }
                Text(
                    stringResource(phaseLabel, progress),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = colors.accentGreen,
                )
            } else {
                OfflineSpecHeader(spec = spec, ready = ready)
                SettingDivider()
                OfflineSpecActions(
                    spec = spec,
                    state = state,
                    viewModel = viewModel,
                    ready = ready,
                )
            }
        }
    }
}

@Composable
private fun OfflineSpecHeader(spec: AsrModelSpec, ready: Boolean) {
    val colors = BydTheme.colors
    val sizeLabel = stringResource(R.string.settings_asr_size_mb, spec.sizeMb)
    val languages = spec.languages.joinToString(", ") { VoiceLanguage.fromCode(it).nativeName }
    SettingStatusRow(
        title = stringResource(spec.labelRes),
        description = stringResource(R.string.settings_stt_spec_meta, sizeLabel, languages, spec.licence),
        ok = ready,
    )
    SettingHint(
        stringResource(
            if (spec.partialsCapable) R.string.settings_stt_partials_supported
            else R.string.settings_stt_partials_unsupported,
        ),
        color = colors.textSecondary,
    )
    if (isLargeSttDownload(spec, ready)) {
        SettingHint(
            stringResource(R.string.settings_stt_large_download_warning, sizeLabel),
            color = colors.accentOrange,
        )
    }
}

@Composable
private fun OfflineSpecActions(
    spec: AsrModelSpec,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    ready: Boolean,
) {
    val colors = BydTheme.colors
    val selected = state.sttOfflineChoice == spec.id
    val locked = spec.id in state.sttLockedSpecIds
    val sizeLabel = stringResource(R.string.settings_asr_size_mb, spec.sizeMb)
    if (ready) {
        SettingActionRow(
            title = stringResource(R.string.settings_asr_gigaam_ready),
            buttonLabel = stringResource(
                if (selected) R.string.settings_stt_selected else R.string.settings_stt_select,
            ),
            onClick = { viewModel.setSttOfflineChoice(spec.id) },
            enabled = !selected,
            style = if (selected) SettingButtonStyle.Secondary else SettingButtonStyle.Primary,
        )
        SettingDivider()
        SettingActionRow(
            title = stringResource(R.string.settings_stt_device_storage),
            description = if (locked) stringResource(R.string.settings_stt_delete_locked_hint) else null,
            buttonLabel = stringResource(
                if (locked) R.string.settings_stt_in_use else R.string.settings_asr_gigaam_delete,
            ),
            onClick = { viewModel.deleteAsrModel(spec) },
            enabled = !locked,
            style = SettingButtonStyle.Warning,
        )
        return
    }
    val failed = spec.id in state.asrDownloadFailed
    if (failed) {
        val shortfall = state.asrSpaceShortfall[spec.id]
        Text(
            if (shortfall != null) {
                stringResource(
                    R.string.settings_asr_gigaam_no_space,
                    shortfall.requiredMb,
                    shortfall.availableMb,
                )
            } else {
                stringResource(R.string.settings_asr_gigaam_download_failed)
            },
            color = colors.socRed,
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }
    SettingActionRow(
        title = stringResource(R.string.settings_stt_download_title),
        buttonLabel = stringResource(R.string.settings_asr_gigaam_download, sizeLabel),
        onClick = { viewModel.downloadAsrModel(spec) },
        style = SettingButtonStyle.Primary,
    )
}

@Composable
private fun SttAutoSourceCard(state: SettingsUiState, onSelectSource: (String) -> Unit) {
    val colors = BydTheme.colors
    val selected = state.sttSource == SttProviderCatalog.SOURCE_AUTO
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_stt_source_auto_title),
                description = stringResource(R.string.settings_stt_source_auto_hint),
                buttonLabel = stringResource(
                    if (selected) R.string.settings_stt_selected else R.string.settings_stt_select,
                ),
                onClick = { onSelectSource(SttProviderCatalog.SOURCE_AUTO) },
                enabled = !selected,
                style = if (selected) SettingButtonStyle.Secondary else SettingButtonStyle.Primary,
            )
        }
    }
}

@Composable
private fun SttProviderCard(
    provider: SttProvider,
    state: SettingsUiState,
    onSelectSource: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onOpenConnection: () -> Unit,
) {
    val colors = BydTheme.colors
    val keySet = state.sttProviderReady(provider.id)
    val selected = state.sttSource == provider.id
    val title = stringResource(provider.labelRes)
    val hint = stringResource(provider.hintRes)
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingActionRow(
                title = title,
                description = hint,
                buttonLabel = stringResource(
                    if (selected) R.string.settings_stt_selected else R.string.settings_stt_select,
                ),
                onClick = { onSelectSource(provider.id) },
                enabled = keySet && !selected,
                style = if (selected) SettingButtonStyle.Secondary else SettingButtonStyle.Primary,
            )
            SettingDivider()
            if (!keySet) {
                SettingActionRow(
                    title = stringResource(R.string.settings_conn_key_not_set),
                    description = stringResource(R.string.settings_stt_provider_key_missing_hint, title),
                    buttonLabel = stringResource(R.string.settings_conn_open_connection),
                    onClick = onOpenConnection,
                    style = SettingButtonStyle.Secondary,
                )
            } else {
                SttModelChips(provider = provider, state = state, onSelectModel = onSelectModel)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SttModelChips(provider: SttProvider, state: SettingsUiState, onSelectModel: (String, String) -> Unit) {
    val colors = BydTheme.colors
    val selectedModel = SttProviderCatalog.resolveModel(provider.id, state.sttOnlineModels[provider.id])
    val selectedIndex = provider.models.indexOfFirst { it.id == selectedModel }
    // Wraps under the label at every width: the provider offers up to six models, which would
    // otherwise squeeze the label to zero width and scroll off-card on wide two-pane layouts.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = stringResource(R.string.settings_stt_model_label),
            color = colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(6.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            provider.models.forEachIndexed { index, option ->
                UnitChip(
                    label = sttModelOptionLabel(option),
                    selected = index == selectedIndex,
                    onClick = { onSelectModel(provider.id, option.id) },
                )
            }
        }
    }
}

@Composable
private fun sttModelOptionLabel(option: SttModelOption): String {
    val name = stringResource(option.labelRes)
    val tier = stringResource(
        if (option.tier == SpeechModelTier.FAST) R.string.settings_tts_model_fast else R.string.settings_tts_model_quality,
    )
    return "$name · $tier"
}
