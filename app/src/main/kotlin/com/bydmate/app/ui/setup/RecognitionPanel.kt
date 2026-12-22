package com.bydmate.app.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.settings.SettingsUiState
import com.bydmate.app.ui.settings.SettingsViewModel
import com.bydmate.app.ui.settings.SpaceShortfall
import com.bydmate.app.ui.settings.isLargeSttDownload
import com.bydmate.app.ui.settings.sttOfflineTargetFor
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.VoiceLanguage

/** Routes the wizard's recognition step to the language's offline target (explicit choice or Auto baseline) or VAD-only for cloud-only languages or a forced-Cloud selection. */
@Composable
fun LanguageRecognitionPanel(
    language: VoiceLanguage,
    settings: SettingsUiState,
    settingsVm: SettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val spec = sttOfflineTargetFor(language, settings)
    if (spec != null) {
        val ready = spec.id in settings.asrReady
        val sizeLabel = stringResource(R.string.settings_asr_size_mb, spec.sizeMb)
        val description = when (spec.id) {
            AsrModelSpec.CANARY_ES.id -> stringResource(R.string.setup_asr_desc_es)
            AsrModelSpec.GIGAAM_V4_RU_EN.id, AsrModelSpec.GIGAAM_V3_RU.id ->
                stringResource(R.string.setup_asr_desc)
            else -> stringResource(
                R.string.setup_asr_desc_model,
                stringResource(spec.labelRes),
                sizeLabel,
            )
        }
        val warningText = if (isLargeSttDownload(spec, ready)) {
            stringResource(R.string.settings_stt_large_download_warning, sizeLabel)
        } else {
            null
        }
        RecognitionPanel(
            ready = ready,
            downloadProgress = settings.asrDownloadProgress[spec.id] ?: -1,
            downloadPhase = settings.asrDownloadPhase[spec.id],
            downloadFailed = spec.id in settings.asrDownloadFailed,
            spaceShortfall = settings.asrSpaceShortfall[spec.id],
            onRetry = { settingsVm.downloadAsrModel(spec) },
            description = description,
            warningText = warningText,
            modifier = modifier,
        )
    } else {
        RecognitionPanel(
            ready = settings.vadReady,
            downloadProgress = settings.vadDownloadProgress,
            downloadPhase = null,
            downloadFailed = settings.vadDownloadFailed,
            spaceShortfall = null,
            onRetry = settingsVm::downloadVad,
            description = stringResource(R.string.setup_asr_desc_online),
            modifier = modifier,
            readySubtitle = stringResource(R.string.setup_asr_vad_ready),
            genericErrorText = stringResource(R.string.setup_asr_vad_failed),
        )
    }
}

/**
 * Reusable speech-recognition download panel shared between the setup wizard's RECOGNITION step
 * and manual settings. Mirrors the existing GigaAM phase and space-shortfall reporting.
 */
@Composable
fun RecognitionPanel(
    ready: Boolean,
    downloadProgress: Int,
    downloadPhase: GigaAmModelManager.Phase?,
    downloadFailed: Boolean,
    spaceShortfall: SpaceShortfall?,
    onRetry: () -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    warningText: String? = null,
    readySubtitle: String = stringResource(R.string.settings_asr_gigaam_ready),
    genericErrorText: String = stringResource(R.string.settings_asr_gigaam_download_failed),
) {
    val colors = BydTheme.colors
    val downloading = downloadProgress >= 0

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = description,
            color = colors.textPrimary,
            fontSize = 17.sp,
            lineHeight = 24.sp,
        )
        if (warningText != null) {
            SetupStatusBanner(
                icon = Icons.Outlined.Info,
                title = warningText,
                tone = SetupBannerTone.Neutral,
            )
        }

        when {
            downloading -> {
                LinearProgressIndicator(
                    progress = { (downloadProgress / 100f).coerceIn(0f, 1f) },
                    color = colors.accentGreen,
                    trackColor = colors.navyMid,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp)),
                )
                val phaseRes = when (downloadPhase) {
                    GigaAmModelManager.Phase.UNPACK -> R.string.settings_voice_model_unpacking
                    else -> R.string.settings_voice_model_downloading
                }
                Text(
                    text = stringResource(phaseRes, downloadProgress),
                    color = colors.textSecondary,
                    fontSize = 15.sp,
                )
                SetupStatusBanner(
                    icon = Icons.Outlined.Info,
                    title = stringResource(R.string.setup_asr_background_hint),
                    tone = SetupBannerTone.Neutral,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            ready -> {
                SetupStatusBanner(
                    icon = Icons.Outlined.CheckCircle,
                    title = stringResource(R.string.setup_asr_done),
                    subtitle = readySubtitle,
                    tone = SetupBannerTone.Positive,
                )
            }
            downloadFailed -> {
                val errorText = if (spaceShortfall != null) {
                    stringResource(
                        R.string.settings_asr_gigaam_no_space,
                        spaceShortfall.requiredMb,
                        spaceShortfall.availableMb,
                    )
                } else {
                    genericErrorText
                }
                SetupStatusBanner(
                    icon = Icons.Outlined.ErrorOutline,
                    title = errorText,
                    tone = SetupBannerTone.Error,
                    trailing = {
                        SetupSecondaryButton(
                            text = stringResource(R.string.setup_asr_retry),
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_asr_retry")
                                onRetry()
                            },
                        )
                    },
                )
            }
            else -> {
                SetupSecondaryButton(
                    text = stringResource(R.string.setup_asr_retry),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_asr_retry")
                        onRetry()
                    },
                )
            }
        }
    }
}
