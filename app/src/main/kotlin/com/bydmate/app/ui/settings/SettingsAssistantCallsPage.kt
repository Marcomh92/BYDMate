package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.phonelink.protocol.ContractNames

/**
 * Settings -> Assistant -> Calls page (Section 4.13): the phone calls capability status and
 * the missed-call strip, incoming-call announcement, voice answer and unknown-number options.
 *
 * Stateless: values come from [state] and changes go through [viewModel] (PAT-001); the
 * phone's persisted capabilities come from [linkModel].
 */
@Composable
internal fun AssistantCallsPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    linkModel: AssistantV3LinkViewModel = hiltViewModel(),
) {
    val capabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshAssistantV3Settings() }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_calls_title))
    SettingHint(stringResource(R.string.settings_v3_calls_hint))

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_use_phone_calls_title),
            description = stringResource(R.string.settings_v3_use_phone_calls_hint),
            checked = state.linkUseCalls,
            onCheckedChange = viewModel::setLinkUseCalls,
            traceId = "link_use_calls",
        )
        SettingDivider()
        PhoneCapabilityStatusRow(
            title = stringResource(R.string.settings_v3_phone_calls_status_title),
            capability = ContractNames.CAP_CALLS,
            capabilities = capabilities,
            linkState = linkState,
        )
        SettingDivider()
        PhoneCapabilityStatusRow(
            title = stringResource(R.string.settings_v3_phone_call_log_status_title),
            capability = ContractNames.CAP_CALL_LOG,
            capabilities = capabilities,
            linkState = linkState,
        )
        SettingDivider()
        PhoneCapabilityStatusRow(
            title = stringResource(R.string.settings_v3_phone_call_control_status_title),
            capability = ContractNames.CAP_CALL_CONTROL,
            capabilities = capabilities,
            linkState = linkState,
        )
    }

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_missed_title),
            description = stringResource(R.string.settings_v3_calls_missed_hint),
            checked = state.callsMissedStrip,
            onCheckedChange = viewModel::setCallsMissedStrip,
            traceId = "calls_missed_strip",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_announce_title),
            description = stringResource(R.string.settings_v3_calls_announce_hint),
            checked = state.callsAnnounceIncoming,
            onCheckedChange = viewModel::setCallsAnnounceIncoming,
            traceId = "calls_announce_incoming",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_voice_answer_title),
            description = stringResource(R.string.settings_v3_calls_voice_answer_hint),
            checked = state.callsVoiceAnswer,
            onCheckedChange = viewModel::setCallsVoiceAnswer,
            traceId = "calls_voice_answer",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_unknown_title),
            description = stringResource(R.string.settings_v3_calls_unknown_hint),
            checked = state.callsAnnounceUnknown,
            onCheckedChange = viewModel::setCallsAnnounceUnknown,
            traceId = "calls_announce_unknown",
        )
    }
}
