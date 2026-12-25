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
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.BriefingWhen
import com.bydmate.app.assistant.core.ProactiveBriefing
import com.bydmate.app.phonelink.LinkState
import com.bydmate.app.phonelink.protocol.ContractNames
import java.util.Locale

/**
 * Settings -> Assistant -> Proactive assistant page (Section 4.13): rate limits, briefing
 * choice, timing and items, and the individual proactive features. There is no master switch;
 * every feature has its own toggle and is off by default.
 *
 * Stateless: values come from [state] and changes go through [viewModel] (PAT-001). The phone
 * link capabilities come from [linkModel]; the requirement card states what phone calendar and
 * messages access the phone-dependent features need and, while unpaired, where to get BYDMate
 * Link. Only the phone-data-dependent rows are gated (SET-09, D-14): leave and running-late rows
 * follow calendar access with the capability reason (a switch that is on can always be turned
 * off), and briefing items follow their own capability (agenda, messages). The briefing mode and
 * timing and the car-only features (rate limits, chime, break, closing, weather and arrival
 * summary) need no phone.
 */
@Composable
internal fun AssistantProactivePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenPhoneLink: () -> Unit = {},
    linkModel: AssistantV3LinkViewModel = hiltViewModel(),
) {
    val capabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.refreshAssistantV3Settings() }

    val calendarReady = phoneCapabilityReady(linkState, capabilities, ContractNames.CAP_CALENDAR)
    val calendarActive = phoneCapabilityActive(linkState, capabilities, ContractNames.CAP_CALENDAR)
    val calendarReason = phoneCapabilityReason(linkState, capabilities, ContractNames.CAP_CALENDAR)
    val messagesReady = phoneCapabilityReady(linkState, capabilities, ContractNames.CAP_MESSAGES)
    val messagesActive = phoneCapabilityActive(linkState, capabilities, ContractNames.CAP_MESSAGES)
    val messagesReason = phoneCapabilityReason(linkState, capabilities, ContractNames.CAP_MESSAGES)
    val proactiveReady = calendarReady && messagesReady
    val proactiveActive = calendarActive && messagesActive
    val calendarStatusPart = if (!calendarReady || !calendarActive) {
        stringResource(R.string.settings_v3_proactive_reason_calendar, calendarReason)
    } else {
        null
    }
    val messagesStatusPart = if (!messagesReady || !messagesActive) {
        stringResource(R.string.settings_v3_proactive_reason_messages, messagesReason)
    } else {
        null
    }
    val combinedProactiveStatus = listOfNotNull(calendarStatusPart, messagesStatusPart).joinToString("\n")
    val proactiveStatus = if (combinedProactiveStatus.isEmpty()) {
        stringResource(R.string.settings_v3_capability_ready)
    } else {
        combinedProactiveStatus
    }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_proactive_title))
    SettingHint(stringResource(R.string.settings_v3_proactive_hint))

    PhoneLinkRequirementCard(
        title = stringResource(R.string.settings_v3_proactive_requirement_title),
        ready = proactiveReady,
        active = proactiveActive,
        status = proactiveStatus,
        onOpenPhoneLink = onOpenPhoneLink,
        explanation = stringResource(R.string.settings_v3_proactive_requirement_hint),
        showSetupHelp = linkState is LinkState.Unpaired,
    )

    AssistantV3Card {
        SettingSubhead(stringResource(R.string.settings_v3_proactive_limit_subhead))
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_proactive_max_title),
            description = stringResource(R.string.settings_v3_proactive_max_hint),
            value = state.proactiveMaxPerDrive,
            onCommit = viewModel::setProactiveMaxPerDrive,
            valueRange = AssistantSettings.MIN_PROACTIVE_MAX_PER_DRIVE..AssistantSettings.MAX_PROACTIVE_MAX_PER_DRIVE,
            valueLabel = { count -> stringResource(R.string.settings_v3_count_value, count) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_count_field),
            rangeError = stringResource(
                R.string.settings_v3_range_count_error,
                AssistantSettings.MIN_PROACTIVE_MAX_PER_DRIVE,
                AssistantSettings.MAX_PROACTIVE_MAX_PER_DRIVE,
            ),
            enabled = true,
        )
        SettingDivider()
        val gapOptions = AssistantSettings.PROACTIVE_GAP_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_gap_title),
            description = stringResource(R.string.settings_v3_proactive_gap_hint),
            options = gapOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = gapOptions.indexOf(state.proactiveGapMin).coerceAtLeast(0),
            onSelect = { index -> gapOptions.getOrNull(index)?.let(viewModel::setProactiveGapMin) },
            enabled = true,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_chime_title),
            description = stringResource(R.string.settings_v3_proactive_chime_hint),
            checked = state.proactiveChime,
            onCheckedChange = viewModel::setProactiveChime,
            enabled = true,
            traceId = "proactive_chime",
        )
    }

    AssistantV3Card {
        val briefingOptions = ProactiveBriefing.entries
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_briefing_title),
            description = stringResource(R.string.settings_v3_proactive_briefing_hint),
            options = listOf(
                stringResource(R.string.settings_v3_proactive_briefing_off),
                stringResource(R.string.settings_v3_proactive_briefing_first_drive),
                stringResource(R.string.settings_v3_proactive_briefing_every_drive),
            ),
            selectedIndex = briefingOptions.indexOf(state.proactiveBriefing).coerceAtLeast(0),
            onSelect = { index -> briefingOptions.getOrNull(index)?.let(viewModel::setProactiveBriefing) },
            enabled = true,
        )
        SettingDivider()
        val whenOptions = BriefingWhen.entries
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_briefing_when_title),
            description = stringResource(R.string.settings_v3_proactive_briefing_when_hint),
            options = listOf(
                stringResource(R.string.settings_v3_proactive_briefing_when_start),
                stringResource(R.string.settings_v3_proactive_briefing_when_moving),
            ),
            selectedIndex = whenOptions.indexOf(state.proactiveBriefingWhen).coerceAtLeast(0),
            onSelect = { index -> whenOptions.getOrNull(index)?.let(viewModel::setProactiveBriefingWhen) },
            enabled = true,
        )
        SettingDivider()
        BriefingItemsBlock(
            selected = state.proactiveBriefingItems,
            onToggle = viewModel::toggleProactiveBriefingItem,
            agendaReason = if (calendarReady) null else calendarReason,
            messagesReason = if (messagesReady) null else messagesReason,
        )
    }

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_leave_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_proactive_leave_hint),
                calendarReady,
                calendarReason,
            ),
            checked = state.proactiveLeave,
            onCheckedChange = viewModel::setProactiveLeave,
            enabled = calendarReady || state.proactiveLeave,
            traceId = "proactive_leave",
        )
        SettingDivider()
        val leaveLeadOptions = AssistantSettings.PROACTIVE_LEAVE_LEAD_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_leave_lead_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_proactive_leave_lead_hint),
                calendarReady,
                calendarReason,
            ),
            options = leaveLeadOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = leaveLeadOptions.indexOf(state.proactiveLeaveLeadMin).coerceAtLeast(0),
            onSelect = { index -> leaveLeadOptions.getOrNull(index)?.let(viewModel::setProactiveLeaveLeadMin) },
            enabled = calendarReady,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_late_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_proactive_late_hint),
                calendarReady,
                calendarReason,
            ),
            checked = state.proactiveLate,
            onCheckedChange = viewModel::setProactiveLate,
            enabled = calendarReady || state.proactiveLate,
            traceId = "proactive_late",
        )
        SettingDivider()
        val lateMinOptions = AssistantSettings.PROACTIVE_LATE_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_late_min_title),
            description = gatedDescription(
                stringResource(R.string.settings_v3_proactive_late_min_hint),
                calendarReady,
                calendarReason,
            ),
            options = lateMinOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = lateMinOptions.indexOf(state.proactiveLateMin).coerceAtLeast(0),
            onSelect = { index -> lateMinOptions.getOrNull(index)?.let(viewModel::setProactiveLateMin) },
            enabled = calendarReady,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_break_title),
            description = stringResource(R.string.settings_v3_proactive_break_hint),
            checked = state.proactiveBreak,
            onCheckedChange = viewModel::setProactiveBreak,
            enabled = true,
            traceId = "proactive_break",
        )
        SettingDivider()
        val breakHourOptions = AssistantSettings.PROACTIVE_BREAK_HOURS
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_break_hours_title),
            description = stringResource(R.string.settings_v3_proactive_break_hours_hint),
            options = breakHourOptions.map { hours ->
                stringResource(R.string.settings_v3_hours_value, formatHours(hours))
            },
            selectedIndex = breakHourOptions.indexOfFirst { it == state.proactiveBreakHours }.coerceAtLeast(0),
            onSelect = { index -> breakHourOptions.getOrNull(index)?.let(viewModel::setProactiveBreakHours) },
            enabled = true,
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_closing_title),
            description = stringResource(R.string.settings_v3_proactive_closing_hint),
            checked = state.proactiveClosing,
            onCheckedChange = viewModel::setProactiveClosing,
            enabled = true,
            traceId = "proactive_closing",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_weather_title),
            description = stringResource(R.string.settings_v3_proactive_weather_hint),
            checked = state.proactiveWeather,
            onCheckedChange = viewModel::setProactiveWeather,
            enabled = true,
            traceId = "proactive_weather",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_arrival_title),
            description = stringResource(R.string.settings_v3_proactive_arrival_hint),
            checked = state.proactiveArrivalSummary,
            onCheckedChange = viewModel::setProactiveArrivalSummary,
            enabled = true,
            traceId = "proactive_arrival_summary",
        )
    }
}

/**
 * Multi-select chips of the [BriefingItem] entries included in the briefing. Agenda and
 * messages items are disabled while their phone capability is not granted, with
 * [agendaReason]/[messagesReason] stated below the chips (SET-09).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BriefingItemsBlock(
    selected: Set<BriefingItem>,
    onToggle: (BriefingItem) -> Unit,
    agendaReason: String?,
    messagesReason: String?,
) {
    SettingSubhead(stringResource(R.string.settings_v3_proactive_briefing_items_title))
    SettingHint(stringResource(R.string.settings_v3_proactive_briefing_items_hint))
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BriefingItem.entries.forEach { item ->
            val itemReason = when (item) {
                BriefingItem.AGENDA -> agendaReason
                BriefingItem.MESSAGES -> messagesReason
                else -> null
            }
            UnitChip(
                label = stringResource(briefingItemLabelRes(item)),
                selected = item in selected,
                onClick = { onToggle(item) },
                enabled = itemReason == null,
            )
        }
    }
    val unavailable = listOfNotNull(
        agendaReason?.let { stringResource(R.string.settings_v3_proactive_item_agenda_unavailable, it) },
        messagesReason?.let { stringResource(R.string.settings_v3_proactive_item_messages_unavailable, it) },
    )
    if (unavailable.isNotEmpty()) SettingHint(unavailable.joinToString("\n"))
}

/** String resource of the display label of [item]. */
private fun briefingItemLabelRes(item: BriefingItem): Int = when (item) {
    BriefingItem.WEATHER -> R.string.settings_v3_proactive_item_weather
    BriefingItem.AGENDA -> R.string.settings_v3_proactive_item_agenda
    BriefingItem.REMINDERS -> R.string.settings_v3_proactive_item_reminders
    BriefingItem.BATTERY -> R.string.settings_v3_proactive_item_battery
    BriefingItem.MESSAGES -> R.string.settings_v3_proactive_item_messages
}

/** Whole hours without a decimal suffix; fractional hours with the locale's decimal separator. */
private fun formatHours(hours: Float): String =
    if (hours % 1f == 0f) hours.toInt().toString() else String.format(Locale.getDefault(), "%.1f", hours)
