package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.protocol.ContractNames

/**
 * Settings -> Assistant -> Calls page (Section 4.13): the phone calls capability status and
 * the missed-call strip, incoming-call announcement, voice answer and unknown-number options.
 *
 * Stateless: values come from [state] and changes go through [viewModel] (PAT-001); the
 * phone's persisted capabilities come from [linkModel]. Phone call settings are disabled with
 * the link/capability reason while the phone does not grant calls; voice answer additionally
 * requires "Announce incoming calls" and phone call control, and announcing unknown numbers
 * requires "Announce incoming calls" (SET-09).
 */
@Composable
internal fun AssistantCallsPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenPhoneLink: () -> Unit = {},
    linkModel: AssistantV3LinkViewModel = hiltViewModel(),
) {
    val capabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshAssistantV3Settings() }

    val callsReady = phoneCapabilityReady(linkState, capabilities, ContractNames.CAP_CALLS)
    val callsActive = phoneCapabilityActive(linkState, capabilities, ContractNames.CAP_CALLS)
    val callsReason = phoneCapabilityReason(linkState, capabilities, ContractNames.CAP_CALLS)
    val callControlReady = phoneCapabilityReady(linkState, capabilities, ContractNames.CAP_CALL_CONTROL)
    val callControlReason = phoneCapabilityReason(linkState, capabilities, ContractNames.CAP_CALL_CONTROL)
    val announceOn = state.callsAnnounceIncoming

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_calls_title))
    SettingHint(stringResource(R.string.settings_v3_calls_hint))

    PhoneLinkRequirementCard(
        title = stringResource(R.string.settings_v3_calls_requirement_title),
        ready = callsReady,
        active = callsActive,
        status = callsReason,
        onOpenPhoneLink = onOpenPhoneLink,
        explanation = stringResource(R.string.settings_v3_calls_call_control_requirement),
        showSetupHelp = linkState is LinkState.Unpaired,
    )

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_use_phone_calls_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_use_phone_calls_hint),
                callsReady,
                callsReason,
            ),
            checked = state.linkUseCalls,
            onCheckedChange = viewModel::setLinkUseCalls,
            enabled = callsReady,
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
            description = gatedDescription(
                stringResource(R.string.settings_v3_calls_missed_hint),
                callsReady,
                callsReason,
            ),
            checked = state.callsMissedStrip,
            onCheckedChange = viewModel::setCallsMissedStrip,
            enabled = callsReady,
            traceId = "calls_missed_strip",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_announce_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_calls_announce_hint),
                callsReady,
                callsReason,
            ),
            checked = state.callsAnnounceIncoming,
            onCheckedChange = viewModel::setCallsAnnounceIncoming,
            enabled = callsReady,
            traceId = "calls_announce_incoming",
        )
        SettingDivider()
        val voiceBase = stringResource(R.string.settings_v3_calls_voice_answer_hint)
        val announceFirst = stringResource(R.string.settings_v3_dependency_announce_first)
        val voiceAnswerDescription = listOfNotNull(
            voiceBase,
            announceFirst.takeIf { !announceOn },
            callsReason.takeIf { !callsReady },
            callControlReason.takeIf { !callControlReady },
        ).distinct().joinToString(" ")
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_voice_answer_title),
            description = voiceAnswerDescription,
            checked = state.callsVoiceAnswer,
            onCheckedChange = viewModel::setCallsVoiceAnswer,
            enabled = callsReady && callControlReady && announceOn,
            traceId = "calls_voice_answer",
        )
        SettingDivider()
        val unknownBase = stringResource(R.string.settings_v3_calls_unknown_hint)
        val unknownDescription = listOfNotNull(
            unknownBase,
            announceFirst.takeIf { !announceOn },
            callsReason.takeIf { !callsReady },
        ).distinct().joinToString(" ")
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calls_unknown_title),
            description = unknownDescription,
            checked = state.callsAnnounceUnknown,
            onCheckedChange = viewModel::setCallsAnnounceUnknown,
            enabled = callsReady && announceOn,
            traceId = "calls_announce_unknown",
        )
    }
}
