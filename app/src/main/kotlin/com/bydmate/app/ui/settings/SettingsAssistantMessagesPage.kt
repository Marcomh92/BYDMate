package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.MessageTextDisplay
import com.bydmate.app.assistant.core.MessagesAiText
import com.bydmate.app.assistant.core.MessagesGroups
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage

/** The six message apps of LP.10 with their display-name resources, in chip order. */
private val KNOWN_MESSAGE_APPS: List<Pair<String, Int>> = listOf(
    "com.whatsapp" to R.string.settings_v3_messages_app_whatsapp,
    "com.whatsapp.w4b" to R.string.settings_v3_messages_app_whatsapp_business,
    "com.google.android.apps.messaging" to R.string.settings_v3_messages_app_google_messages,
    "com.samsung.android.messaging" to R.string.settings_v3_messages_app_samsung_messages,
    "org.thoughtcrime.securesms" to R.string.settings_v3_messages_app_signal,
    "org.telegram.messenger" to R.string.settings_v3_messages_app_telegram,
)

/**
 * Settings -> Assistant -> Messages page (Section 4.13): the phone messages capability, the
 * app allowlist, the way to the muted chats, strip and read-out behaviour, when message text is on
 * screen, model text policy, unread handling and saved reply links.
 *
 * Stateless: values come from [state] and changes go through [viewModel] (PAT-001); the
 * phone's persisted capabilities come from [linkModel] and the number of mutes from [mutedModel]. The page has one main switch bound to
 * both `link_use_messages` and `messages_enabled` (SET-17). Phone-message rows are disabled
 * with the link/capability reason while the phone does not grant messages; `messages_offline_voice`
 * is additionally disabled with a hint when the assistant language has no local voice (KK, UZ).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssistantMessagesPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenPhoneLink: () -> Unit = {},
    onOpenMutedChats: () -> Unit = {},
    linkModel: AssistantV3LinkViewModel = hiltViewModel(),
    mutedModel: MutedChatsViewModel = hiltViewModel(),
) {
    val mutes by mutedModel.mutes.collectAsStateWithLifecycle()
    val capabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshAssistantV3Settings() }

    val assistantLanguage = VoiceLanguage.fromCode(state.voiceLanguage)
    val hasOfflineVoice = TtsVoiceCatalog.ALL.any { it.speaks(assistantLanguage) }
    val messagesReady = phoneCapabilityReady(linkState, capabilities, ContractNames.CAP_MESSAGES)
    val messagesActive = phoneCapabilityActive(linkState, capabilities, ContractNames.CAP_MESSAGES)
    val messagesReason = phoneCapabilityReason(linkState, capabilities, ContractNames.CAP_MESSAGES)

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_messages_title))
    SettingHint(stringResource(R.string.settings_v3_messages_hint))

    PhoneLinkRequirementCard(
        title = stringResource(R.string.settings_v3_messages_requirement_title),
        ready = messagesReady,
        active = messagesActive,
        status = messagesReason,
        onOpenPhoneLink = onOpenPhoneLink,
        showSetupHelp = linkState is LinkState.Unpaired,
    )

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_use_phone_messages_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_main_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.linkUseMessages && state.messagesEnabled,
            onCheckedChange = viewModel::setMessagesMainSwitch,
            enabled = messagesReady,
            traceId = "link_use_messages",
        )
    }

    AssistantV3Card {
        SettingSubhead(stringResource(R.string.settings_v3_messages_apps_title))
        SettingHint(
            gatedDescription(
                stringResource(R.string.settings_v3_messages_apps_hint),
                messagesReady,
                messagesReason,
            ),
        )
        MessageAppsFlow(state = state, viewModel = viewModel, enabled = messagesReady)
    }

    AssistantV3Card {
        SettingActionRow(
            title = stringResource(R.string.settings_v3_messages_muted_title),
            description = if (mutes.isEmpty()) {
                stringResource(R.string.settings_v3_messages_muted_empty)
            } else {
                stringResource(R.string.settings_v3_messages_muted_count, mutes.size)
            },
            buttonLabel = stringResource(R.string.settings_v3_messages_muted_manage),
            onClick = onOpenMutedChats,
        )
    }

    AssistantV3Card {
        val stripOptions = AssistantSettings.MESSAGES_STRIP_SECONDS
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_strip_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_strip_hint),
                messagesReady,
                messagesReason,
            ),
            options = stripOptions.map { seconds -> stringResource(R.string.settings_v3_seconds_value, seconds) },
            selectedIndex = stripOptions.indexOf(state.messagesStripSec).coerceAtLeast(0),
            onSelect = { index -> stripOptions.getOrNull(index)?.let(viewModel::setMessagesStripSec) },
            enabled = messagesReady,
        )
        SettingDivider()
        val textModes = MessageTextDisplay.entries
        SettingSegmentedRow(
            title = stringResource(R.string.settings_v3_messages_text_display_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_text_display_hint),
                messagesReady,
                messagesReason,
            ),
            options = listOf(
                stringResource(R.string.settings_v3_messages_text_on_arrival),
                stringResource(R.string.settings_v3_messages_text_when_read),
                stringResource(R.string.settings_v3_messages_text_never),
            ),
            selectedIndex = textModes.indexOf(state.messagesTextDisplay),
            onSelect = { index -> textModes.getOrNull(index)?.let(viewModel::setMessagesTextDisplay) },
            enabled = messagesReady,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_sound_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_sound_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesSound,
            onCheckedChange = viewModel::setMessagesSound,
            enabled = messagesReady,
            traceId = "messages_sound",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_auto_read_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_auto_read_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesAutoRead,
            onCheckedChange = viewModel::setMessagesAutoRead,
            enabled = messagesReady,
            traceId = "messages_auto_read",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_offer_aloud_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_offer_aloud_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesOfferAloud,
            onCheckedChange = viewModel::setMessagesOfferAloud,
            enabled = messagesReady,
            traceId = "messages_offer_aloud",
        )
        SettingDivider()
        val offlineEnabled = messagesReady && hasOfflineVoice
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_offline_voice_title),
            description = when {
                !hasOfflineVoice -> stringResource(R.string.settings_v3_messages_offline_voice_unavailable)
                messagesReady -> stringResource(R.string.settings_v3_messages_offline_voice_hint)
                else -> gatedDescription(
                    stringResource(R.string.settings_v3_messages_offline_voice_hint),
                    false,
                    messagesReason,
                )
            },
            checked = hasOfflineVoice && state.messagesOfflineVoice,
            onCheckedChange = viewModel::setMessagesOfflineVoice,
            enabled = offlineEnabled,
            traceId = "messages_offline_voice",
        )
        if (offlineEnabled && state.messagesOfflineVoice) OfflineVoiceDownloadRow(state, viewModel)
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_mask_codes_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_mask_codes_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesMaskCodes,
            onCheckedChange = viewModel::setMessagesMaskCodes,
            enabled = messagesReady,
            traceId = "messages_mask_codes",
        )
        SettingDivider()
        val aiTextModes = MessagesAiText.entries
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_ai_text_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_ai_text_hint),
                messagesReady,
                messagesReason,
            ),
            options = listOf(
                stringResource(R.string.settings_v3_messages_ai_on_request),
                stringResource(R.string.settings_v3_messages_ai_always),
                stringResource(R.string.settings_v3_messages_ai_never),
            ),
            selectedIndex = aiTextModes.indexOf(state.messagesAiText).coerceAtLeast(0),
            onSelect = { index -> aiTextModes.getOrNull(index)?.let(viewModel::setMessagesAiText) },
            enabled = messagesReady,
        )
        SettingDivider()
        val readCharsOptions = AssistantSettings.MESSAGES_READ_CHARS
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_read_chars_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_read_chars_hint),
                messagesReady,
                messagesReason,
            ),
            options = readCharsOptions.map { chars ->
                if (chars == AssistantSettings.MESSAGES_READ_CHARS_FULL) {
                    stringResource(R.string.settings_v3_messages_read_chars_full)
                } else {
                    stringResource(R.string.settings_v3_chars_value, chars)
                }
            },
            selectedIndex = readCharsOptions.indexOf(state.messagesReadChars).coerceAtLeast(0),
            onSelect = { index -> readCharsOptions.getOrNull(index)?.let(viewModel::setMessagesReadChars) },
            enabled = messagesReady,
        )
        SettingDivider()
        val groupModes = MessagesGroups.entries
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_groups_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_groups_hint),
                messagesReady,
                messagesReason,
            ),
            options = listOf(
                stringResource(R.string.settings_v3_messages_group_show),
                stringResource(R.string.settings_v3_messages_group_silent),
                stringResource(R.string.settings_v3_messages_group_ignore),
            ),
            selectedIndex = groupModes.indexOf(state.messagesGroups).coerceAtLeast(0),
            onSelect = { index -> groupModes.getOrNull(index)?.let(viewModel::setMessagesGroups) },
            enabled = messagesReady,
        )
        SettingDivider()
        val keepOptions = AssistantSettings.MESSAGES_KEEP_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_keep_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_keep_hint),
                messagesReady,
                messagesReason,
            ),
            options = keepOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = keepOptions.indexOf(state.messagesKeepMin).coerceAtLeast(0),
            onSelect = { index -> keepOptions.getOrNull(index)?.let(viewModel::setMessagesKeepMin) },
            enabled = messagesReady,
        )
        SettingDivider()
        val backlogOptions = AssistantSettings.MESSAGES_BACKLOG_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_messages_backlog_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_backlog_hint),
                messagesReady,
                messagesReason,
            ),
            options = backlogOptions.map { minutes ->
                if (minutes == 0) {
                    stringResource(R.string.settings_v3_messages_backlog_off)
                } else {
                    stringResource(R.string.settings_v3_minutes_value, minutes)
                }
            },
            selectedIndex = backlogOptions.indexOf(state.messagesBacklogMin).coerceAtLeast(0),
            onSelect = { index -> backlogOptions.getOrNull(index)?.let(viewModel::setMessagesBacklogMin) },
            enabled = messagesReady,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_read_back_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_read_back_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesReadBack,
            onCheckedChange = viewModel::setMessagesReadBack,
            enabled = messagesReady,
            traceId = "messages_read_back",
        )
    }

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_saved_links_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_saved_links_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesSavedLinks,
            onCheckedChange = viewModel::setMessagesSavedLinks,
            enabled = messagesReady,
            traceId = "messages_saved_links",
        )
        SettingDivider()
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_messages_link_days_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_link_days_hint),
                messagesReady,
                messagesReason,
            ),
            value = state.messagesLinkDays,
            onCommit = viewModel::setMessagesLinkDays,
            valueRange = AssistantSettings.MIN_MESSAGES_LINK_DAYS..AssistantSettings.MAX_MESSAGES_LINK_DAYS,
            valueLabel = { days -> stringResource(R.string.settings_v3_days_value, days) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_days_field),
            rangeError = stringResource(
                R.string.settings_v3_range_days_error,
                AssistantSettings.MIN_MESSAGES_LINK_DAYS,
                AssistantSettings.MAX_MESSAGES_LINK_DAYS,
            ),
            enabled = messagesReady,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_sms_fallback_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_sms_fallback_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesSmsFallback,
            onCheckedChange = viewModel::setMessagesSmsFallback,
            enabled = messagesReady,
            traceId = "messages_sms_fallback",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_messages_play_marks_read_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_messages_play_marks_read_hint),
                messagesReady,
                messagesReason,
            ),
            checked = state.messagesPlayMarksRead,
            onCheckedChange = viewModel::setMessagesPlayMarksRead,
            enabled = messagesReady,
            traceId = "messages_play_marks_read",
        )
    }
}

/**
 * Offers the download of the local voice message read-outs need while it is not on the car; shows
 * nothing once it is. The voice is the selected offline voice, or the first one that speaks the
 * assistant language when the selected one doesn't.
 */
@Composable
private fun OfflineVoiceDownloadRow(state: SettingsUiState, viewModel: SettingsViewModel) {
    val language = VoiceLanguage.fromCode(state.voiceLanguage)
    val speaking = TtsVoiceCatalog.ALL.filter { it.speaks(language) }
    val voice = speaking.firstOrNull { it.id == state.ttsVoice } ?: speaking.firstOrNull() ?: return
    if (voice.id == state.ttsVoice && voice.id in state.ttsReadyVoices) return
    val progress = state.ttsDownloadProgress[voice.id]
    SettingActionRow(
        title = stringResource(R.string.settings_v3_messages_offline_voice_missing),
        description = when {
            progress != null -> stringResource(R.string.settings_v3_messages_offline_voice_downloading, progress)
            voice.id in state.ttsDownloadFailed -> stringResource(R.string.setup_voice_download_failed)
            else -> null
        },
        buttonLabel = stringResource(R.string.settings_lang_action_download),
        onClick = {
            viewModel.setTtsVoice(voice.id)
            if (voice.id !in state.ttsReadyVoices) viewModel.downloadTtsVoice(voice.id)
        },
        style = SettingButtonStyle.Primary,
        enabled = progress == null,
    )
}

/**
 * Toggle chips for the six known message apps plus a removable chip for any other package
 * already stored in `messages_apps`, so unknown entries are never hidden or lost. Disabled
 * while [enabled] is false because the phone does not grant messages.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessageAppsFlow(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    enabled: Boolean,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        KNOWN_MESSAGE_APPS.forEach { (packageName, labelRes) ->
            val selected = packageName in state.messagesApps
            UnitChip(
                label = stringResource(labelRes),
                selected = selected,
                onClick = {
                    val next = if (selected) {
                        state.messagesApps - packageName
                    } else {
                        state.messagesApps + packageName
                    }
                    viewModel.setMessagesApps(next)
                },
                enabled = enabled,
            )
        }
        val knownPackages = KNOWN_MESSAGE_APPS.map { it.first }.toSet()
        state.messagesApps.filter { it !in knownPackages }.sorted().forEach { packageName ->
            UnitChip(
                label = packageName,
                selected = true,
                onClick = { viewModel.setMessagesApps(state.messagesApps - packageName) },
                enabled = enabled,
            )
        }
    }
}
