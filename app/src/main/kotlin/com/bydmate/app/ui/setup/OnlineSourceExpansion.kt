package com.bydmate.app.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.settings.SettingChipRow
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.SpeechModelOption
import com.bydmate.app.voice.online.SpeechModelTier

/**
 * Description of the Gemini tile naming the key that will actually carry the request: the Google
 * AI Studio key wins whenever it is stored (see `GeminiTtsBackend`), OpenRouter is the fallback.
 */
@Composable
internal fun geminiTileDescription(googleKeySet: Boolean, openRouterKeySet: Boolean): String = stringResource(
    when {
        googleKeySet -> R.string.setup_voice_gemini_meta_google
        openRouterKeySet -> R.string.setup_voice_gemini_meta
        else -> R.string.setup_voice_gemini_meta_either
    },
)

/**
 * Hint line for an unselected online tile that opens a model and/or voice choice once selected,
 * or null when the tile has nothing to choose (or the chooser hosts no picker, as in the wizard).
 */
internal fun onlineChoiceHint(
    source: String,
    gender: TtsGender,
    language: VoiceLanguage,
    pickerShown: Boolean,
    selected: Boolean,
): (@Composable ColumnScope.() -> Unit)? {
    if (!pickerShown || selected) return null
    if (!hasOnlineChoices(source, gender, language)) return null
    return {
        Text(
            text = stringResource(R.string.setup_voice_choose_model_voice),
            color = BydTheme.colors.textSecondary,
            fontSize = 12.sp,
        )
    }
}

private fun hasOnlineChoices(source: String, gender: TtsGender, language: VoiceLanguage): Boolean =
    OnlineProviderCatalog.models(source).size >= 2 ||
        OnlineVoiceCatalog.voices(source, gender, language).isNotEmpty()

/**
 * Expansion rendered under the selected online tile: the model options for multi-model providers
 * (Gemini, ElevenLabs), then the per-gender voice list. Tapping the active model keeps it.
 */
@Composable
@Suppress("LongParameterList") // thin stateless wiring between the chooser and the ViewModel callbacks
internal fun OnlineSourceExpansion(
    source: String,
    gender: TtsGender,
    language: VoiceLanguage,
    onlineVoiceSelection: Map<String, String>,
    onlineTtsModels: Map<String, String>,
    previewEnabled: Boolean,
    onSelectModel: (source: String, modelId: String) -> Unit,
    onSelectVoice: (source: String, voiceId: String) -> Unit,
    onListenVoice: (source: String, voiceId: String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OnlineModelChips(source, onlineTtsModels[source], onSelectModel)
        OnlineVoiceList(
            source = source,
            gender = gender,
            language = language,
            onlineVoiceSelection = onlineVoiceSelection,
            previewEnabled = previewEnabled,
            onSelect = onSelectVoice,
            onListen = onListenVoice,
        )
    }
}

@Composable
private fun OnlineModelChips(
    source: String,
    selectedModel: String?,
    onSelectModel: (source: String, modelId: String) -> Unit,
) {
    val models = OnlineProviderCatalog.models(source)
    if (models.size < 2) return
    val current = selectedModel ?: OnlineProviderCatalog.defaultModel(source)
    Column(modifier = Modifier.fillMaxWidth().padding(start = 12.dp)) {
        SettingChipRow(
            title = stringResource(R.string.settings_tts_model_label),
            options = models.map { model -> ttsModelOptionLabel(source, model) },
            selectedIndex = models.indexOfFirst { it.id == current }.coerceAtLeast(0),
            onSelect = { index ->
                val model = models.getOrNull(index) ?: return@SettingChipRow
                if (model.id == current) return@SettingChipRow
                Trace.event(TraceArea.USER, "settings_tts_model", "src" to source, "id" to model.id)
                onSelectModel(source, model.id)
            },
        )
    }
}

/** Label of one model option: the model's name plus its tier for Gemini, the tier otherwise. */
@Composable
private fun ttsModelOptionLabel(providerId: String, model: SpeechModelOption): String = when {
    providerId == OnlineProviderCatalog.GEMINI && model.id == OnlineProviderCatalog.GEMINI_FAST_MODEL ->
        stringResource(R.string.settings_tts_model_gemini_flash_lite)
    providerId == OnlineProviderCatalog.GEMINI && model.id == OnlineProviderCatalog.GEMINI_QUALITY_MODEL ->
        stringResource(R.string.settings_tts_model_gemini_flash)
    model.tier == SpeechModelTier.FAST -> stringResource(R.string.settings_tts_model_fast)
    else -> stringResource(R.string.settings_tts_model_quality)
}

@Composable
private fun OnlineVoiceList(
    source: String,
    gender: TtsGender,
    language: VoiceLanguage,
    onlineVoiceSelection: Map<String, String>,
    previewEnabled: Boolean,
    onSelect: (source: String, voiceId: String) -> Unit,
    onListen: (source: String, voiceId: String) -> Unit,
) {
    val voices = OnlineVoiceCatalog.voices(source, gender, language)
    val selectedId = OnlineVoiceCatalog.resolve(
        source,
        gender,
        onlineVoiceSelection[OnlineVoiceCatalog.prefKey(source, gender)],
        language,
    )?.id
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        voices.forEach { voice ->
            val label = voice.labelRes?.let { stringResource(it) } ?: voice.id
            SetupOptionCard(
                title = label,
                selected = voice.id == selectedId,
                centerVertically = true,
                onClick = {
                    Trace.event(TraceArea.USER, "settings_online_voice_select", "src" to source, "id" to voice.id)
                    onSelect(source, voice.id)
                },
                trailing = {
                    VoicePlayButton(
                        enabled = previewEnabled,
                        onClick = {
                            Trace.event(TraceArea.USER, "settings_online_voice_listen", "src" to source, "id" to voice.id)
                            onListen(source, voice.id)
                        },
                    )
                },
            )
        }
    }
}
