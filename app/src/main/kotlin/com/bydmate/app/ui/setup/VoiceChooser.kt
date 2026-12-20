package com.bydmate.app.ui.setup

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineProviderCatalog
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter

/** Catalog id of the MiniMax source, kept local so the chooser never hardcodes provider ids. */
private const val MINIMAX_SOURCE = OnlineProviderCatalog.MINIMAX

/** TTS source tiles available for [language] and [gender], in catalog order. Offline voices
 *  come first; every visible online provider follows when it can speak the language (selectable
 *  voices need a voice for this gender, others declare their languages in the catalog). */
fun ttsSourcesFor(language: VoiceLanguage, gender: TtsGender): List<String> = buildList {
    if (TtsVoiceCatalog.byGender(gender, language).isNotEmpty()) {
        add(TtsRouter.OFFLINE)
    }
    for (provider in OnlineProviderCatalog.VISIBLE) {
        val id = provider.id
        val available = if (id in OnlineVoiceCatalog.SELECTABLE_SOURCES) {
            OnlineVoiceCatalog.voices(id, gender, language).isNotEmpty()
        } else {
            OnlineVoiceCatalog.supports(id, language)
        }
        if (available) add(id)
    }
}

/**
 * Whether the preview listen button for an online TTS [source] can play audio right now:
 * Gemini and Seed have packaged Russian samples (no key needed); other languages synthesize live
 * through OpenRouter. Gemini also synthesizes live through the Google AI Studio key, so either
 * cloud key unlocks a Gemini preview; Seed stays OpenRouter-only. Chirp 3: HD synthesizes live
 * through the Google key. MiniMax and ElevenLabs always synthesize live and require their own key.
 */
@Suppress("LongParameterList") // preview gates stay explicit; call sites read as named flags
fun onlinePreviewAvailable(
    source: String,
    language: VoiceLanguage,
    openRouterKeySet: Boolean,
    minimaxKeySet: Boolean,
    googleKeySet: Boolean = false,
    elevenLabsKeySet: Boolean = false,
): Boolean = when (source) {
    OnlineVoiceCatalog.GEMINI ->
        language == VoiceLanguage.RU || openRouterKeySet || googleKeySet
    OnlineVoiceCatalog.CHIRP -> googleKeySet
    OnlineVoiceCatalog.SEED -> language == VoiceLanguage.RU || openRouterKeySet
    MINIMAX_SOURCE -> minimaxKeySet
    OnlineVoiceCatalog.ELEVENLABS -> elevenLabsKeySet
    else -> false
}

/**
 * Reusable voice picker shared between the setup wizard's VOICE step and the manual Voice settings
 * page. Filters local and online voices by [voiceLanguage] and the top «Мужской / Женский» switch.
 */
@Composable
fun VoiceChooser(
    agentGender: String,
    selectedVoiceId: String,
    selectedSource: String,
    readyVoices: Set<String>,
    downloadProgress: Map<String, Int>,
    downloadFailed: Set<String>,
    openRouterKeySet: Boolean,
    minimaxKeySet: Boolean,
    // Gemini synthesizes live through the Google AI Studio key as well as OpenRouter.
    googleKeySet: Boolean = false,
    // ElevenLabs synthesizes live through its own key only.
    elevenLabsKeySet: Boolean = false,
    onSelectGender: (String) -> Unit,
    onSelectOffline: (String) -> Unit,
    onSelectOnline: (String) -> Unit,
    onListenOffline: (String) -> Unit,
    onListenOnline: (String) -> Unit,
    modifier: Modifier = Modifier,
    voiceLanguage: VoiceLanguage = VoiceLanguage.RU,
    // Settings pass this so a downloaded local voice can be removed; the wizard leaves it null.
    onDeleteOffline: ((String) -> Unit)? = null,
    // Wizard in OFFLINE mode hides the online column so the user stays on local voices.
    showOnline: Boolean = true,
    // Settings pass true so Gemini / Seed open their per-gender voice list below the selected tile.
    showOnlineVoicePicker: Boolean = false,
    onlineVoiceSelection: Map<String, String> = emptyMap(),
    onSelectOnlineVoice: (source: String, voiceId: String) -> Unit = { _, _ -> },
    onListenOnlineVoice: (source: String, voiceId: String) -> Unit = { _, _ -> },
    // Selected model per multi-model provider; rendered above the voice list of the selected tile.
    onlineTtsModels: Map<String, String> = emptyMap(),
    onSelectOnlineModel: (source: String, modelId: String) -> Unit = { _, _ -> },
) {
    val colors = BydTheme.colors
    val isFemale = agentGender == "f"
    val currentGender = if (isFemale) TtsGender.FEMALE else TtsGender.MALE
    val availableSources = ttsSourcesFor(voiceLanguage, currentGender)
    val offlineVoices = TtsVoiceCatalog.byGender(currentGender, voiceLanguage)
    val showOfflineCol = TtsRouter.OFFLINE in availableSources
    val showGemini = OnlineVoiceCatalog.GEMINI in availableSources
    val showChirp = OnlineVoiceCatalog.CHIRP in availableSources
    val showSeed = OnlineVoiceCatalog.SEED in availableSources
    val showMinimax = MINIMAX_SOURCE in availableSources
    val showElevenLabs = OnlineVoiceCatalog.ELEVENLABS in availableSources
    val showOnlineCol = showOnline && (showGemini || showChirp || showSeed || showMinimax || showElevenLabs)
    val genderWord = stringResource(
        if (isFemale) R.string.setup_voice_gender_word_female
        else R.string.setup_voice_gender_word_male,
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GenderSegmentedSwitch(
            selectedFemale = isFemale,
            onSelect = { female ->
                val code = if (female) "f" else "m"
                Trace.event(TraceArea.USER, "setup_voice_gender", "g" to code)
                onSelectGender(code)
            },
        )

        val offlineContent: @Composable ColumnScope.() -> Unit = {
            SetupSectionCaption(stringResource(R.string.setup_voice_offline_heading))
            offlineVoices.forEach { voice ->
                val ready = voice.id in readyVoices
                val progress = downloadProgress[voice.id]
                val failed = voice.id in downloadFailed
                SetupOptionCard(
                    title = stringResource(voice.labelRes),
                    description = stringResource(R.string.setup_voice_local_meta, genderWord, voice.sizeMb),
                    selected = selectedSource == TtsRouter.OFFLINE && selectedVoiceId == voice.id,
                    centerVertically = true,
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to voice.id)
                        onSelectOffline(voice.id)
                    },
                    extraContent = if (progress != null || failed) {
                        {
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { (progress / 100f).coerceIn(0f, 1f) },
                                    color = colors.accentGreen,
                                    trackColor = colors.cardSurface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                )
                                Text(
                                    text = stringResource(R.string.settings_voice_model_downloading, progress),
                                    color = colors.textSecondary,
                                    fontSize = 12.sp,
                                )
                            } else if (failed) {
                                Text(
                                    text = stringResource(R.string.setup_voice_download_failed),
                                    color = colors.socRed,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    } else null,
                    trailing = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            VoicePlayButton(
                                enabled = true,
                                onClick = {
                                    Trace.event(TraceArea.USER, "setup_voice_listen", "id" to voice.id)
                                    onListenOffline(voice.id)
                                },
                            )
                            if (ready && onDeleteOffline != null) {
                                VoiceDeleteButton(
                                    onClick = {
                                        Trace.event(TraceArea.USER, "settings_voice_delete", "id" to voice.id)
                                        onDeleteOffline(voice.id)
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
        val onlineContent: @Composable ColumnScope.() -> Unit = {
            SetupSectionCaption(stringResource(R.string.setup_voice_online_heading))
            if (showGemini) {
                val geminiPreview = onlinePreviewAvailable(
                    OnlineVoiceCatalog.GEMINI,
                    voiceLanguage,
                    openRouterKeySet = openRouterKeySet,
                    minimaxKeySet = minimaxKeySet,
                    googleKeySet = googleKeySet,
                )
                SetupOptionCard(
                    title = "Gemini",
                    description = geminiTileDescription(googleKeySet, openRouterKeySet),
                    selected = selectedSource == OnlineVoiceCatalog.GEMINI,
                    centerVertically = true,
                    extraContent = onlineChoiceHint(
                        OnlineVoiceCatalog.GEMINI, currentGender, voiceLanguage,
                        showOnlineVoicePicker, selectedSource == OnlineVoiceCatalog.GEMINI,
                    ),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.GEMINI)
                        onSelectOnline(OnlineVoiceCatalog.GEMINI)
                    },
                    trailing = {
                        VoicePlayButton(
                            enabled = geminiPreview,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.GEMINI)
                                onListenOnline(OnlineVoiceCatalog.GEMINI)
                            },
                        )
                    },
                )
                if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.GEMINI) {
                    OnlineSourceExpansion(
                        source = OnlineVoiceCatalog.GEMINI,
                        gender = currentGender,
                        language = voiceLanguage,
                        onlineVoiceSelection = onlineVoiceSelection,
                        onlineTtsModels = onlineTtsModels,
                        previewEnabled = geminiPreview,
                        onSelectModel = onSelectOnlineModel,
                        onSelectVoice = onSelectOnlineVoice,
                        onListenVoice = onListenOnlineVoice,
                    )
                }
            }
            if (showChirp) {
                val chirpPreview = onlinePreviewAvailable(
                    OnlineVoiceCatalog.CHIRP,
                    voiceLanguage,
                    openRouterKeySet = openRouterKeySet,
                    minimaxKeySet = minimaxKeySet,
                    googleKeySet = googleKeySet,
                )
                SetupOptionCard(
                    title = OnlineProviderCatalog.byId(OnlineVoiceCatalog.CHIRP)?.label
                        ?: "Chirp 3: HD",
                    description = stringResource(R.string.setup_voice_chirp_meta),
                    selected = selectedSource == OnlineVoiceCatalog.CHIRP,
                    enabled = googleKeySet,
                    centerVertically = true,
                    extraContent = onlineChoiceHint(
                        OnlineVoiceCatalog.CHIRP, currentGender, voiceLanguage,
                        showOnlineVoicePicker && googleKeySet, selectedSource == OnlineVoiceCatalog.CHIRP,
                    ),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.CHIRP)
                        onSelectOnline(OnlineVoiceCatalog.CHIRP)
                    },
                    trailing = {
                        VoicePlayButton(
                            enabled = chirpPreview,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.CHIRP)
                                onListenOnline(OnlineVoiceCatalog.CHIRP)
                            },
                        )
                    },
                )
                if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.CHIRP) {
                    OnlineSourceExpansion(
                        source = OnlineVoiceCatalog.CHIRP,
                        gender = currentGender,
                        language = voiceLanguage,
                        onlineVoiceSelection = onlineVoiceSelection,
                        onlineTtsModels = onlineTtsModels,
                        previewEnabled = chirpPreview,
                        onSelectModel = onSelectOnlineModel,
                        onSelectVoice = onSelectOnlineVoice,
                        onListenVoice = onListenOnlineVoice,
                    )
                }
            }
            if (showSeed) {
                val seedPreview = onlinePreviewAvailable(
                    OnlineVoiceCatalog.SEED,
                    voiceLanguage,
                    openRouterKeySet = openRouterKeySet,
                    minimaxKeySet = minimaxKeySet,
                )
                SetupOptionCard(
                    title = "Seed",
                    description = stringResource(R.string.setup_voice_seed_meta),
                    selected = selectedSource == OnlineVoiceCatalog.SEED,
                    centerVertically = true,
                    extraContent = onlineChoiceHint(
                        OnlineVoiceCatalog.SEED, currentGender, voiceLanguage,
                        showOnlineVoicePicker, selectedSource == OnlineVoiceCatalog.SEED,
                    ),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.SEED)
                        onSelectOnline(OnlineVoiceCatalog.SEED)
                    },
                    trailing = {
                        VoicePlayButton(
                            enabled = seedPreview,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.SEED)
                                onListenOnline(OnlineVoiceCatalog.SEED)
                            },
                        )
                    },
                )
                if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.SEED) {
                    OnlineSourceExpansion(
                        source = OnlineVoiceCatalog.SEED,
                        gender = currentGender,
                        language = voiceLanguage,
                        onlineVoiceSelection = onlineVoiceSelection,
                        onlineTtsModels = onlineTtsModels,
                        previewEnabled = seedPreview,
                        onSelectModel = onSelectOnlineModel,
                        onSelectVoice = onSelectOnlineVoice,
                        onListenVoice = onListenOnlineVoice,
                    )
                }
            }
            if (showMinimax) {
                val minimaxPreview = onlinePreviewAvailable(
                    MINIMAX_SOURCE,
                    voiceLanguage,
                    openRouterKeySet = openRouterKeySet,
                    minimaxKeySet = minimaxKeySet,
                )
                SetupOptionCard(
                    title = "MiniMax",
                    description = stringResource(R.string.setup_voice_minimax_meta),
                    selected = selectedSource == MINIMAX_SOURCE,
                    enabled = minimaxKeySet,
                    centerVertically = true,
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to MINIMAX_SOURCE)
                        onSelectOnline(MINIMAX_SOURCE)
                    },
                    trailing = {
                        VoicePlayButton(
                            enabled = minimaxPreview,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_listen", "id" to MINIMAX_SOURCE)
                                onListenOnline(MINIMAX_SOURCE)
                            },
                        )
                    },
                )
            }
            if (showElevenLabs) {
                val elevenLabsPreview = onlinePreviewAvailable(
                    OnlineVoiceCatalog.ELEVENLABS,
                    voiceLanguage,
                    openRouterKeySet = openRouterKeySet,
                    minimaxKeySet = minimaxKeySet,
                    elevenLabsKeySet = elevenLabsKeySet,
                )
                SetupOptionCard(
                    title = OnlineProviderCatalog.byId(OnlineVoiceCatalog.ELEVENLABS)?.label
                        ?: OnlineVoiceCatalog.ELEVENLABS,
                    description = stringResource(R.string.setup_voice_elevenlabs_meta),
                    selected = selectedSource == OnlineVoiceCatalog.ELEVENLABS,
                    enabled = elevenLabsKeySet,
                    centerVertically = true,
                    extraContent = onlineChoiceHint(
                        OnlineVoiceCatalog.ELEVENLABS, currentGender, voiceLanguage,
                        showOnlineVoicePicker && elevenLabsKeySet, selectedSource == OnlineVoiceCatalog.ELEVENLABS,
                    ),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.ELEVENLABS)
                        onSelectOnline(OnlineVoiceCatalog.ELEVENLABS)
                    },
                    trailing = {
                        VoicePlayButton(
                            enabled = elevenLabsPreview,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.ELEVENLABS)
                                onListenOnline(OnlineVoiceCatalog.ELEVENLABS)
                            },
                        )
                    },
                )
                if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.ELEVENLABS) {
                    OnlineSourceExpansion(
                        source = OnlineVoiceCatalog.ELEVENLABS,
                        gender = currentGender,
                        language = voiceLanguage,
                        onlineVoiceSelection = onlineVoiceSelection,
                        onlineTtsModels = onlineTtsModels,
                        previewEnabled = elevenLabsPreview,
                        onSelectModel = onSelectOnlineModel,
                        onSelectVoice = onSelectOnlineVoice,
                        onListenVoice = onListenOnlineVoice,
                    )
                }
            }
            if (showOfflineCol) {
                Text(
                    text = stringResource(R.string.setup_voice_offline_fallback),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val stackColumns = maxWidth < 600.dp
            if (stackColumns) {
                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    if (showOfflineCol) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = offlineContent,
                        )
                    }
                    if (showOnlineCol) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = onlineContent,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    if (showOfflineCol) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = offlineContent,
                        )
                    }
                    if (showOnlineCol) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            content = onlineContent,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GenderSegmentedSwitch(
    selectedFemale: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            GenderSegment(
                label = stringResource(R.string.settings_agent_gender_male),
                selected = !selectedFemale,
                onClick = { onSelect(false) },
            )
            GenderSegment(
                label = stringResource(R.string.settings_agent_gender_female),
                selected = selectedFemale,
                onClick = { onSelect(true) },
            )
        }
    }
}

@Composable
private fun GenderSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) colors.accentGreen else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = if (selected) colors.onAccent else colors.textSecondary,
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VoiceDeleteButton(onClick: () -> Unit) {
    val colors = BydTheme.colors
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(48.dp)
            .border(1.dp, colors.cardBorder, CircleShape),
    ) {
        Icon(
            imageVector = Icons.Outlined.Delete,
            contentDescription = stringResource(R.string.setup_voice_delete_cd),
            tint = colors.socRed,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
internal fun VoicePlayButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(48.dp)
            .border(1.dp, if (enabled) colors.cardBorder else colors.cardBorder.copy(alpha = 0.4f), CircleShape),
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = stringResource(R.string.setup_voice_listen_cd),
            tint = if (enabled) colors.accentGreen else colors.textMuted,
            modifier = Modifier.size(24.dp),
        )
    }
}
