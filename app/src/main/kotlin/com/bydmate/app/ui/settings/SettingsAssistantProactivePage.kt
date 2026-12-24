package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.BriefingItem
import com.bydmate.app.assistant.core.BriefingWhen
import com.bydmate.app.assistant.core.ProactiveBriefing
import java.util.Locale

/**
 * Settings -> Assistant -> Proactive assistant page (Section 4.13): rate limits, briefing
 * choice, timing and items, and the individual proactive features. There is no master switch;
 * every feature has its own toggle and is off by default.
 *
 * Stateless: values come from [state] and changes go through [viewModel] (PAT-001). Sub-options
 * of a disabled feature stay visible and editable so they can be configured in advance.
 */
@Composable
internal fun AssistantProactivePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    LaunchedEffect(Unit) { viewModel.refreshAssistantV3Settings() }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_proactive_title))
    SettingHint(stringResource(R.string.settings_v3_proactive_hint))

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
        )
        SettingDivider()
        val gapOptions = AssistantSettings.PROACTIVE_GAP_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_gap_title),
            description = stringResource(R.string.settings_v3_proactive_gap_hint),
            options = gapOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = gapOptions.indexOf(state.proactiveGapMin).coerceAtLeast(0),
            onSelect = { index -> gapOptions.getOrNull(index)?.let(viewModel::setProactiveGapMin) },
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_chime_title),
            description = stringResource(R.string.settings_v3_proactive_chime_hint),
            checked = state.proactiveChime,
            onCheckedChange = viewModel::setProactiveChime,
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
        )
        SettingDivider()
        BriefingItemsBlock(selected = state.proactiveBriefingItems, onToggle = viewModel::toggleProactiveBriefingItem)
    }

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_leave_title),
            description = stringResource(R.string.settings_v3_proactive_leave_hint),
            checked = state.proactiveLeave,
            onCheckedChange = viewModel::setProactiveLeave,
            traceId = "proactive_leave",
        )
        SettingDivider()
        val leaveLeadOptions = AssistantSettings.PROACTIVE_LEAVE_LEAD_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_leave_lead_title),
            description = stringResource(R.string.settings_v3_proactive_leave_lead_hint),
            options = leaveLeadOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = leaveLeadOptions.indexOf(state.proactiveLeaveLeadMin).coerceAtLeast(0),
            onSelect = { index -> leaveLeadOptions.getOrNull(index)?.let(viewModel::setProactiveLeaveLeadMin) },
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_late_title),
            description = stringResource(R.string.settings_v3_proactive_late_hint),
            checked = state.proactiveLate,
            onCheckedChange = viewModel::setProactiveLate,
            traceId = "proactive_late",
        )
        SettingDivider()
        val lateMinOptions = AssistantSettings.PROACTIVE_LATE_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_proactive_late_min_title),
            description = stringResource(R.string.settings_v3_proactive_late_min_hint),
            options = lateMinOptions.map { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            selectedIndex = lateMinOptions.indexOf(state.proactiveLateMin).coerceAtLeast(0),
            onSelect = { index -> lateMinOptions.getOrNull(index)?.let(viewModel::setProactiveLateMin) },
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_break_title),
            description = stringResource(R.string.settings_v3_proactive_break_hint),
            checked = state.proactiveBreak,
            onCheckedChange = viewModel::setProactiveBreak,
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
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_closing_title),
            description = stringResource(R.string.settings_v3_proactive_closing_hint),
            checked = state.proactiveClosing,
            onCheckedChange = viewModel::setProactiveClosing,
            traceId = "proactive_closing",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_weather_title),
            description = stringResource(R.string.settings_v3_proactive_weather_hint),
            checked = state.proactiveWeather,
            onCheckedChange = viewModel::setProactiveWeather,
            traceId = "proactive_weather",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_proactive_arrival_title),
            description = stringResource(R.string.settings_v3_proactive_arrival_hint),
            checked = state.proactiveArrivalSummary,
            onCheckedChange = viewModel::setProactiveArrivalSummary,
            traceId = "proactive_arrival_summary",
        )
    }
}

/** Multi-select chips of the [BriefingItem] entries included in the briefing. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BriefingItemsBlock(
    selected: Set<BriefingItem>,
    onToggle: (BriefingItem) -> Unit,
) {
    SettingSubhead(stringResource(R.string.settings_v3_proactive_briefing_items_title))
    SettingHint(stringResource(R.string.settings_v3_proactive_briefing_items_hint))
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BriefingItem.entries.forEach { item ->
            UnitChip(
                label = stringResource(briefingItemLabelRes(item)),
                selected = item in selected,
                onClick = { onToggle(item) },
            )
        }
    }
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
