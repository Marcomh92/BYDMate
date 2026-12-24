package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CalendarDetailLevel
import com.bydmate.app.phonelink.PhoneCalendar
import com.bydmate.app.phonelink.protocol.ContractNames
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.BydSecondaryButton

/** Which calendar choice the calendar picker dialog edits. */
private enum class CalendarPickerTarget { WRITE, REMINDER }

/**
 * Settings -> Assistant -> Calendar & reminders page (Section 4.13): the phone calendar
 * capability status, visible calendars and detail levels per calendar, the write and reminder
 * calendars, event defaults and the reminder settings.
 *
 * Stateless: values come from [state] and changes go through [viewModel] callbacks (PAT-001);
 * the phone's persisted capabilities and cached calendars come from [linkModel].
 */
@Composable
internal fun AssistantCalendarPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    linkModel: AssistantV3LinkViewModel = hiltViewModel(),
) {
    val capabilities by linkModel.capabilities.collectAsStateWithLifecycle()
    val linkState by linkModel.linkState.collectAsStateWithLifecycle()
    val calendars by linkModel.calendars.collectAsStateWithLifecycle()
    var pickerTarget by remember { mutableStateOf<CalendarPickerTarget?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refreshAssistantV3Settings()
        linkModel.requestCalendarsIfEmpty()
    }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_v3_calendar_title))
    SettingHint(stringResource(R.string.settings_v3_calendar_hint))

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_use_phone_calendar_title),
            description = stringResource(R.string.settings_v3_use_phone_calendar_hint),
            checked = state.linkUseCalendar,
            onCheckedChange = viewModel::setLinkUseCalendar,
            traceId = "link_use_calendar",
        )
        SettingDivider()
        PhoneCapabilityStatusRow(
            title = stringResource(R.string.settings_v3_phone_calendar_status_title),
            capability = ContractNames.CAP_CALENDAR,
            capabilities = capabilities,
            linkState = linkState,
        )
    }

    SettingSubhead(stringResource(R.string.settings_v3_calendar_subhead))
    if (calendars.isEmpty()) {
        SettingHint(stringResource(R.string.settings_v3_calendars_hint))
    } else {
        CalendarSelectionCard(state = state, calendars = calendars, viewModel = viewModel)
    }

    val writableCalendars = calendars.filter { it.writable }
    AssistantV3Card {
        SettingValueRow(
            title = stringResource(R.string.settings_v3_calendar_write_title),
            description = stringResource(
                if (state.calendarWriteId == null) R.string.settings_v3_calendar_write_desc_unset
                else R.string.settings_v3_calendar_write_desc,
            ),
            value = calendarDisplayName(calendars, state.calendarWriteId)
                ?: stringResource(R.string.settings_v3_calendar_not_chosen),
            onClick = { pickerTarget = CalendarPickerTarget.WRITE },
            enabled = writableCalendars.isNotEmpty(),
        )
        SettingDivider()
        SettingValueRow(
            title = stringResource(R.string.settings_v3_calendar_reminder_title),
            description = stringResource(R.string.settings_v3_calendar_reminder_desc),
            value = calendarDisplayName(calendars, state.calendarReminderId)
                ?: stringResource(R.string.settings_v3_calendar_not_chosen),
            onClick = { pickerTarget = CalendarPickerTarget.REMINDER },
            enabled = writableCalendars.isNotEmpty(),
        )
    }

    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_calendar_context_next_title),
            description = stringResource(R.string.settings_v3_calendar_context_next_hint),
            checked = state.calendarContextNext,
            onCheckedChange = viewModel::setCalendarContextNext,
            traceId = "calendar_context_next",
        )
        SettingDivider()
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_event_minutes_title),
            description = stringResource(R.string.settings_v3_event_minutes_hint),
            value = state.calendarEventMinutes,
            onCommit = viewModel::setCalendarEventMinutes,
            valueRange = AssistantSettings.MIN_CALENDAR_EVENT_MINUTES..AssistantSettings.MAX_CALENDAR_EVENT_MINUTES,
            valueLabel = { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_minutes_field),
            rangeError = stringResource(
                R.string.settings_v3_range_minutes_error,
                AssistantSettings.MIN_CALENDAR_EVENT_MINUTES,
                AssistantSettings.MAX_CALENDAR_EVENT_MINUTES,
            ),
        )
        SettingDivider()
        val alertOptions = AssistantSettings.CALENDAR_EVENT_ALERT_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_event_alert_title),
            description = stringResource(R.string.settings_v3_event_alert_hint),
            options = alertOptions.map { minutes ->
                if (minutes == AssistantSettings.CALENDAR_EVENT_ALERT_NONE) {
                    stringResource(R.string.settings_v3_alert_none)
                } else {
                    stringResource(R.string.settings_v3_minutes_value, minutes)
                }
            },
            selectedIndex = alertOptions.indexOf(state.calendarEventAlertMin).coerceAtLeast(0),
            onSelect = { index -> alertOptions.getOrNull(index)?.let(viewModel::setCalendarEventAlertMin) },
        )
        SettingDivider()
        val reminderOptions = AssistantSettings.CALENDAR_REMINDER_MINUTES
        SettingChipRow(
            title = stringResource(R.string.settings_v3_reminder_minutes_title),
            description = stringResource(R.string.settings_v3_reminder_minutes_hint),
            options = reminderOptions.map { minutes ->
                stringResource(R.string.settings_v3_minutes_value, minutes)
            },
            selectedIndex = reminderOptions.indexOf(state.calendarReminderMinutes).coerceAtLeast(0),
            onSelect = { index -> reminderOptions.getOrNull(index)?.let(viewModel::setCalendarReminderMinutes) },
        )
        SettingDivider()
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_leave_buffer_title),
            description = stringResource(R.string.settings_v3_leave_buffer_hint),
            value = state.calendarLeaveBufferMin,
            onCommit = viewModel::setCalendarLeaveBufferMin,
            valueRange = AssistantSettings.MIN_CALENDAR_LEAVE_BUFFER_MIN..AssistantSettings.MAX_CALENDAR_LEAVE_BUFFER_MIN,
            valueLabel = { minutes -> stringResource(R.string.settings_v3_minutes_value, minutes) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_minutes_field),
            rangeError = stringResource(
                R.string.settings_v3_range_minutes_error,
                AssistantSettings.MIN_CALENDAR_LEAVE_BUFFER_MIN,
                AssistantSettings.MAX_CALENDAR_LEAVE_BUFFER_MIN,
            ),
        )
    }

    SettingSubhead(stringResource(R.string.settings_v3_reminders_subhead))
    SettingHint(stringResource(R.string.settings_v3_reminders_list_hint))
    AssistantV3Card {
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_reminders_confirm_title),
            description = stringResource(R.string.settings_v3_reminders_confirm_hint),
            checked = state.remindersConfirm,
            onCheckedChange = viewModel::setRemindersConfirm,
            traceId = "reminders_confirm",
        )
        SettingDivider()
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_reminders_arrive_title),
            description = stringResource(R.string.settings_v3_reminders_arrive_hint),
            value = state.remindersArriveM,
            onCommit = viewModel::setRemindersArriveM,
            valueRange = AssistantSettings.MIN_REMINDERS_ARRIVE_M..AssistantSettings.MAX_REMINDERS_ARRIVE_M,
            valueLabel = { metres -> stringResource(R.string.settings_v3_metres_value, metres) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_metres_field),
            rangeError = stringResource(
                R.string.settings_v3_range_metres_error,
                AssistantSettings.MIN_REMINDERS_ARRIVE_M,
                AssistantSettings.MAX_REMINDERS_ARRIVE_M,
            ),
        )
        SettingDivider()
        SettingSliderWithFieldRow(
            title = stringResource(R.string.settings_v3_reminders_leave_title),
            description = stringResource(R.string.settings_v3_reminders_leave_hint),
            value = state.remindersLeaveM,
            onCommit = viewModel::setRemindersLeaveM,
            valueRange = AssistantSettings.MIN_REMINDERS_LEAVE_M..AssistantSettings.MAX_REMINDERS_LEAVE_M,
            valueLabel = { metres -> stringResource(R.string.settings_v3_metres_value, metres) },
            steps = 0,
            fieldLabel = stringResource(R.string.settings_v3_metres_field),
            rangeError = stringResource(
                R.string.settings_v3_range_metres_error,
                AssistantSettings.MIN_REMINDERS_LEAVE_M,
                AssistantSettings.MAX_REMINDERS_LEAVE_M,
            ),
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_reminders_announce_title),
            description = stringResource(R.string.settings_v3_reminders_announce_hint),
            checked = state.remindersAnnounceInCar,
            onCheckedChange = viewModel::setRemindersAnnounceInCar,
            traceId = "reminders_announce_in_car",
        )
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_v3_reminders_quiet_title),
            description = stringResource(R.string.settings_v3_reminders_quiet_hint),
            checked = state.remindersSpeakWhenQuiet,
            onCheckedChange = viewModel::setRemindersSpeakWhenQuiet,
            traceId = "reminders_speak_when_quiet",
        )
    }

    pickerTarget?.let { target ->
        val selectedId = if (target == CalendarPickerTarget.WRITE) state.calendarWriteId else state.calendarReminderId
        val resetSelected = if (target == CalendarPickerTarget.WRITE) {
            selectedId == null
        } else {
            selectedId == null || selectedId == state.calendarWriteId
        }
        CalendarPickerDialog(
            target = target,
            calendars = writableCalendars,
            selectedId = selectedId,
            resetSelected = resetSelected,
            onSelect = { calendarId ->
                if (target == CalendarPickerTarget.WRITE) {
                    viewModel.setCalendarWriteId(calendarId)
                } else {
                    viewModel.setCalendarReminderId(calendarId)
                }
                pickerTarget = null
            },
            onDismiss = { pickerTarget = null },
        )
    }
}

/**
 * Visible-calendar toggles and the per-calendar detail-level chip rows for the calendars the
 * phone reported; stored ids the phone no longer reports are ignored. An empty stored visible
 * set means all phone calendars are visible; the last visible calendar cannot be switched off
 * because the empty set has that "all" meaning.
 */
@Composable
private fun CalendarSelectionCard(
    state: SettingsUiState,
    calendars: List<PhoneCalendar>,
    viewModel: SettingsViewModel,
) {
    val phoneIds = calendars.map { it.calendarId }.toSet()
    val storedVisible = state.calendarVisibleIds.intersect(phoneIds)
    val effectiveVisible = storedVisible.ifEmpty { phoneIds }
    AssistantV3Card {
        SettingSubhead(stringResource(R.string.settings_v3_visible_calendars_title))
        SettingHint(stringResource(R.string.settings_v3_visible_calendars_hint))
        calendars.forEachIndexed { index, calendar ->
            if (index > 0) SettingDivider()
            val isVisible = calendar.calendarId in effectiveVisible
            val mustStayVisible = isVisible && effectiveVisible.size == 1
            SettingToggleRow(
                title = calendar.name,
                description = if (mustStayVisible) {
                    stringResource(R.string.settings_v3_visible_calendars_min_hint)
                } else {
                    calendar.accountName.ifBlank { null }
                },
                checked = isVisible,
                onCheckedChange = { checked ->
                    val next = if (checked) {
                        effectiveVisible + calendar.calendarId
                    } else {
                        effectiveVisible - calendar.calendarId
                    }
                    viewModel.setCalendarVisibleIds(if (next == phoneIds) emptySet() else next)
                },
                enabled = !mustStayVisible,
                traceId = "calendar_visible_${calendar.calendarId}",
            )
        }
        SettingDivider()
        SettingSubhead(stringResource(R.string.settings_v3_detail_levels_title))
        SettingHint(stringResource(R.string.settings_v3_detail_levels_hint))
        calendars.forEachIndexed { index, calendar ->
            if (index > 0) SettingDivider()
            val level = state.calendarDetailLevels[calendar.calendarId] ?: CalendarDetailLevel.FULL
            SettingChipRow(
                title = calendar.name,
                options = listOf(
                    stringResource(R.string.settings_v3_detail_full),
                    stringResource(R.string.settings_v3_detail_time_place),
                    stringResource(R.string.settings_v3_detail_busy),
                ),
                selectedIndex = CalendarDetailLevel.entries.indexOf(level).coerceAtLeast(0),
                onSelect = { choiceIndex ->
                    CalendarDetailLevel.entries.getOrNull(choiceIndex)?.let { choice ->
                        viewModel.setCalendarDetailLevel(calendar.calendarId, choice)
                    }
                },
            )
        }
    }
}

/**
 * Picker for the write (new-event) or reminder calendar among the phone's writable calendars.
 * The first chip clears the explicit choice: unset for write, "same as new events" for reminders.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CalendarPickerDialog(
    target: CalendarPickerTarget,
    calendars: List<PhoneCalendar>,
    selectedId: String?,
    resetSelected: Boolean,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val title = stringResource(
        if (target == CalendarPickerTarget.WRITE) R.string.settings_v3_calendar_write_title
        else R.string.settings_v3_calendar_reminder_title,
    )
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { BydModalHeader(title = title, onClose = onDismiss) },
        text = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                UnitChip(
                    label = stringResource(
                        if (target == CalendarPickerTarget.WRITE) {
                            R.string.settings_v3_calendar_not_chosen
                        } else {
                            R.string.settings_v3_calendar_same_as_write
                        },
                    ),
                    selected = resetSelected,
                    onClick = { onSelect(null) },
                )
                calendars.forEach { calendar ->
                    UnitChip(
                        label = calendar.name,
                        selected = !resetSelected && calendar.calendarId == selectedId,
                        onClick = { onSelect(calendar.calendarId) },
                    )
                }
            }
        },
        confirmButton = {
            BydSecondaryButton(text = stringResource(R.string.settings_cancel_button), onClick = onDismiss)
        },
    )
}

/** Display name of [calendarId] from the phone's calendar list, or the unknown-calendar label before the list loads. */
@Composable
private fun calendarDisplayName(calendars: List<PhoneCalendar>, calendarId: String?): String? =
    calendarId?.let { id ->
        calendars.firstOrNull { it.calendarId == id }?.name
            ?: stringResource(R.string.settings_v3_calendar_unknown_name)
    }
