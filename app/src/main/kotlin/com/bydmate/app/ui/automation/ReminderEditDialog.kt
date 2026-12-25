@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@file:Suppress("TooManyFunctions") // one edit-dialog section per field group: time, car/place, repeat and actions

package com.bydmate.app.ui.automation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.KeyboardDoubleArrowLeft
import androidx.compose.material.icons.outlined.KeyboardDoubleArrowRight
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.reminders.RecurrenceEvaluator
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderRepeat
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.BydTheme
import java.time.DayOfWeek

private const val DAYS_PER_WEEK = 7L

/**
 * Edit dialog of the Reminders tab (Section 4.5.9): changes the text, trigger, place, distance
 * and repeat of [draft]. Validation and persistence stay in `RemindersViewModel`; the dialog
 * only shows the draft and forwards changes.
 */
@Composable
internal fun ReminderEditDialog(
    draft: ReminderEditDraft,
    saving: Boolean,
    error: String?,
    choices: ReminderPlaceChoices,
    placeQuery: String,
    placeSearching: Boolean,
    placeError: String?,
    onUpdate: ((ReminderEditDraft) -> ReminderEditDraft) -> Unit,
    onSelectKind: (ReminderKind) -> Unit,
    onSelectRepeat: (ReminderRepeat) -> Unit,
    onToggleWeekday: (DayOfWeek) -> Unit,
    onSelectPlace: (ReminderPlaceChoice) -> Unit,
    onPlaceQueryChange: (String) -> Unit,
    onSearchPlace: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    val fieldColors = reminderFieldColors()
    AppAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.assistant_v3_reminders_ui_edit_title), color = colors.textPrimary) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { value ->
                        if (value.length <= REMINDER_MAX_TEXT_CHARS) onUpdate { it.copy(text = value) }
                    },
                    label = { Text(stringResource(R.string.assistant_v3_reminders_ui_edit_text_label)) },
                    enabled = !saving,
                    maxLines = 3,
                    shape = RoundedCornerShape(8.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (draft.family == ReminderEditFamily.TIME) {
                    ReminderTimeFields(draft, saving, onUpdate)
                    if (draft.seriesDateChanged) {
                        Text(
                            text = stringResource(R.string.assistant_v3_reminders_ui_edit_series_recreate_note),
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = colors.accentOrange,
                        )
                    }
                } else {
                    ReminderCarPlaceFields(
                        draft = draft,
                        disabled = saving,
                        fieldColors = fieldColors,
                        choices = choices,
                        placeQuery = placeQuery,
                        placeSearching = placeSearching,
                        placeError = placeError,
                        onUpdate = onUpdate,
                        onSelectKind = onSelectKind,
                        onSelectPlace = onSelectPlace,
                        onPlaceQueryChange = onPlaceQueryChange,
                        onSearchPlace = onSearchPlace,
                    )
                }
                ReminderRepeatSection(draft, saving, onSelectRepeat, onToggleWeekday)
                if (error != null) {
                    Text(error, fontSize = 14.sp, lineHeight = 20.sp, color = colors.socRed)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSave, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                val labelRes = if (saving) {
                    R.string.assistant_v3_reminders_ui_edit_saving
                } else {
                    R.string.assistant_v3_reminders_ui_edit_save
                }
                Text(
                    text = stringResource(labelRes),
                    color = if (saving) colors.textMuted else colors.accentGreen,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.assistant_v3_reminders_ui_cancel), color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun ReminderTimeFields(
    draft: ReminderEditDraft,
    disabled: Boolean,
    onUpdate: ((ReminderEditDraft) -> ReminderEditDraft) -> Unit,
) {
    val colors = BydTheme.colors
    Text(
        text = stringResource(R.string.assistant_v3_reminders_ui_edit_date_label),
        fontSize = 14.sp,
        lineHeight = 18.sp,
        color = colors.textSecondary,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ReminderStepperButton(
            icon = Icons.Outlined.KeyboardDoubleArrowLeft,
            contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_week_prev),
            enabled = !disabled,
        ) { onUpdate { it.shiftDate(-DAYS_PER_WEEK) } }
        ReminderStepperButton(
            icon = Icons.Outlined.Remove,
            contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_date_prev),
            enabled = !disabled,
        ) { onUpdate { it.shiftDate(-1) } }
        Text(
            text = formatReminderDraftDate(draft.dateText),
            fontSize = 16.sp,
            lineHeight = 22.sp,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        ReminderStepperButton(
            icon = Icons.Outlined.Add,
            contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_date_next),
            enabled = !disabled,
        ) { onUpdate { it.shiftDate(1) } }
        ReminderStepperButton(
            icon = Icons.Outlined.KeyboardDoubleArrowRight,
            contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_week_next),
            enabled = !disabled,
        ) { onUpdate { it.shiftDate(DAYS_PER_WEEK) } }
    }
    Text(
        text = stringResource(R.string.assistant_v3_reminders_ui_edit_time_label),
        fontSize = 14.sp,
        lineHeight = 18.sp,
        color = colors.textSecondary,
    )
    // Hours and minutes wrap onto two lines when the dialog is too narrow for one.
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ReminderStepperButton(
                icon = Icons.Outlined.Remove,
                contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_hour_prev),
                enabled = !disabled,
            ) { onUpdate { it.shiftTime(hours = -1) } }
            ReminderTimeValue(draft.timeText.substringBefore(":"))
            ReminderStepperButton(
                icon = Icons.Outlined.Add,
                contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_hour_next),
                enabled = !disabled,
            ) { onUpdate { it.shiftTime(hours = 1) } }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(":", fontSize = 20.sp, lineHeight = 24.sp, color = colors.textPrimary)
            ReminderStepperButton(
                icon = Icons.Outlined.Remove,
                contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_minute_prev),
                enabled = !disabled,
            ) { onUpdate { it.stepMinutes(-1) } }
            ReminderTimeValue(draft.timeText.substringAfter(":", ""))
            ReminderStepperButton(
                icon = Icons.Outlined.Add,
                contentDescription = stringResource(R.string.assistant_v3_reminders_ui_edit_minute_next),
                enabled = !disabled,
            ) { onUpdate { it.stepMinutes(1) } }
        }
    }
}

@Composable
private fun ReminderTimeValue(value: String) {
    Text(
        text = value.ifEmpty { "--" },
        fontSize = 18.sp,
        lineHeight = 24.sp,
        textAlign = TextAlign.Center,
        color = BydTheme.colors.textPrimary,
        modifier = Modifier.width(28.dp),
    )
}

@Composable
private fun ReminderStepperButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(MIN_TOUCH),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) colors.accentGreen else colors.textMuted,
        )
    }
}

@Composable
private fun ReminderCarPlaceFields(
    draft: ReminderEditDraft,
    disabled: Boolean,
    fieldColors: TextFieldColors,
    choices: ReminderPlaceChoices,
    placeQuery: String,
    placeSearching: Boolean,
    placeError: String?,
    onUpdate: ((ReminderEditDraft) -> ReminderEditDraft) -> Unit,
    onSelectKind: (ReminderKind) -> Unit,
    onSelectPlace: (ReminderPlaceChoice) -> Unit,
    onPlaceQueryChange: (String) -> Unit,
    onSearchPlace: () -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        reminderCarPlaceKinds.forEach { kind ->
            AutoChip(
                label = stringResource(reminderKindRes(kind)),
                selected = draft.kind == kind,
                modifier = Modifier.heightIn(min = MIN_TOUCH),
            ) { if (!disabled) onSelectKind(kind) }
        }
    }
    if (draft.kind == ReminderKind.ARRIVE || draft.kind == ReminderKind.LEAVE) {
        ReminderPlaceFields(
            draft = draft,
            disabled = disabled,
            fieldColors = fieldColors,
            choices = choices,
            placeQuery = placeQuery,
            placeSearching = placeSearching,
            placeError = placeError,
            onUpdate = onUpdate,
            onSelectPlace = onSelectPlace,
            onPlaceQueryChange = onPlaceQueryChange,
            onSearchPlace = onSearchPlace,
        )
    }
    when (draft.kind) {
        ReminderKind.BATTERY_BELOW -> ReminderNumberField(
            value = draft.valueText,
            label = stringResource(R.string.assistant_v3_reminders_ui_edit_value_battery_label),
            maxChars = 3,
            disabled = disabled,
            fieldColors = fieldColors,
        ) { value -> onUpdate { it.copy(valueText = value) } }
        ReminderKind.ODOMETER -> ReminderNumberField(
            value = draft.valueText,
            label = stringResource(R.string.assistant_v3_reminders_ui_edit_value_odometer_label),
            maxChars = 7,
            disabled = disabled,
            fieldColors = fieldColors,
        ) { value -> onUpdate { it.copy(valueText = value) } }
        else -> Unit
    }
}

@Composable
private fun ReminderPlaceFields(
    draft: ReminderEditDraft,
    disabled: Boolean,
    fieldColors: TextFieldColors,
    choices: ReminderPlaceChoices,
    placeQuery: String,
    placeSearching: Boolean,
    placeError: String?,
    onUpdate: ((ReminderEditDraft) -> ReminderEditDraft) -> Unit,
    onSelectPlace: (ReminderPlaceChoice) -> Unit,
    onPlaceQueryChange: (String) -> Unit,
    onSearchPlace: () -> Unit,
) {
    val colors = BydTheme.colors
    val title = stringResource(R.string.assistant_v3_reminders_ui_edit_place_label)
    val placeName = reminderPlaceName(draft.label)
    val none = stringResource(R.string.assistant_v3_reminders_ui_edit_place_none)
    Text(
        text = "$title: ${placeName.ifEmpty { none }}",
        fontSize = 14.sp,
        lineHeight = 18.sp,
        color = if (placeName.isEmpty()) colors.textMuted else colors.textPrimary,
    )

    val placeChoices = buildPlaceChoices(choices)
    if (placeChoices.isEmpty()) {
        Text(
            text = stringResource(R.string.assistant_v3_reminders_ui_edit_place_empty),
            fontSize = 14.sp,
            lineHeight = 18.sp,
            color = colors.textMuted,
        )
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            placeChoices.forEach { choice ->
                AutoChip(
                    label = reminderPlaceName(choice.label),
                    selected = isPlaceSelected(draft, choice),
                    modifier = Modifier.heightIn(min = MIN_TOUCH),
                ) { if (!disabled) onSelectPlace(choice) }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = placeQuery,
            onValueChange = { value ->
                if (value.length <= REMINDER_MAX_PLACE_QUERY_CHARS) onPlaceQueryChange(value)
            },
            label = { Text(stringResource(R.string.assistant_v3_reminders_ui_edit_place_search_label)) },
            singleLine = true,
            enabled = !disabled && !placeSearching,
            shape = RoundedCornerShape(8.dp),
            colors = fieldColors,
            modifier = Modifier.weight(1f),
        )
        val searchLabel = if (placeSearching) {
            R.string.assistant_v3_reminders_ui_edit_place_searching
        } else {
            R.string.assistant_v3_reminders_ui_edit_place_search
        }
        ReminderDialogButton(
            label = stringResource(searchLabel),
            icon = Icons.Outlined.Search,
            enabled = !disabled && !placeSearching && placeQuery.isNotBlank(),
            onClick = onSearchPlace,
        )
    }
    if (placeSearching) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accentGreen)
            Text(
                text = stringResource(R.string.assistant_v3_reminders_ui_edit_place_searching),
                fontSize = 14.sp,
                color = colors.textSecondary,
            )
        }
    }
    if (placeError != null) {
        Text(placeError, fontSize = 14.sp, lineHeight = 20.sp, color = colors.socRed)
    }
    ReminderNumberField(
        value = draft.radiusText,
        label = stringResource(R.string.assistant_v3_reminders_ui_edit_radius_label),
        placeholder = stringResource(R.string.assistant_v3_reminders_ui_edit_radius_hint),
        maxChars = 6,
        disabled = disabled,
        fieldColors = fieldColors,
    ) { value -> onUpdate { it.copy(radiusText = value) } }
}

@Composable
private fun ReminderRepeatSection(
    draft: ReminderEditDraft,
    disabled: Boolean,
    onSelectRepeat: (ReminderRepeat) -> Unit,
    onToggleWeekday: (DayOfWeek) -> Unit,
) {
    val colors = BydTheme.colors
    Text(
        text = stringResource(R.string.assistant_v3_reminders_ui_edit_repeat_label),
        fontSize = 14.sp,
        lineHeight = 18.sp,
        color = colors.textSecondary,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        reminderRepeatOptions(draft.family).forEach { repeat ->
            AutoChip(
                label = stringResource(reminderRepeatRes(repeat)),
                selected = draft.repeat == repeat,
                modifier = Modifier.heightIn(min = MIN_TOUCH),
            ) { if (!disabled) onSelectRepeat(repeat) }
        }
    }
    val carPlace = draft.family == ReminderEditFamily.CAR_PLACE
    val showWeekdays = carPlace || draft.repeat == ReminderRepeat.WEEKLY
    if (!showWeekdays) return

    val daysTitle = stringResource(R.string.assistant_v3_reminders_ui_edit_weekdays_label)
    if (carPlace && draft.daysMask == 0) {
        val everyDay = stringResource(R.string.assistant_v3_reminders_ui_edit_weekdays_every_day)
        Text(
            text = "$daysTitle — $everyDay",
            fontSize = 14.sp,
            lineHeight = 18.sp,
            color = colors.textSecondary,
        )
    } else {
        Text(text = daysTitle, fontSize = 14.sp, lineHeight = 18.sp, color = colors.textSecondary)
    }
    val shownMask = draft.displayDaysMask()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DayOfWeek.entries.forEach { day ->
            AutoChip(
                label = stringResource(reminderWeekdayRes(day)),
                selected = (shownMask and RecurrenceEvaluator.weekdayBit(day)) != 0,
                modifier = Modifier.heightIn(min = MIN_TOUCH),
            ) { if (!disabled) onToggleWeekday(day) }
        }
    }
}

@Composable
private fun ReminderNumberField(
    value: String,
    label: String,
    maxChars: Int,
    disabled: Boolean,
    fieldColors: TextFieldColors,
    placeholder: String? = null,
    onValueChange: (String) -> Unit,
) {
    val colors = BydTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = { raw -> onValueChange(raw.filter { it.isDigit() }.take(maxChars)) },
        label = { Text(label) },
        placeholder = if (placeholder != null) {
            { Text(placeholder, fontSize = 14.sp, color = colors.textMuted) }
        } else {
            null
        },
        singleLine = true,
        enabled = !disabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        shape = RoundedCornerShape(8.dp),
        colors = fieldColors,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ReminderDialogButton(
    label: String,
    icon: ImageVector?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.accentGreen,
            disabledContentColor = colors.textMuted,
        ),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        border = BorderStroke(1.5.dp, colors.cardBorder),
        modifier = Modifier.heightIn(min = MIN_TOUCH),
    ) {
        if (icon != null) {
            Icon(icon, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun reminderFieldColors(): TextFieldColors {
    val colors = BydTheme.colors
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedBorderColor = colors.accentGreen,
        unfocusedBorderColor = colors.cardBorder,
        focusedLabelColor = colors.accentGreen,
        unfocusedLabelColor = colors.textSecondary,
        cursorColor = colors.accentGreen,
    )
}

private fun buildPlaceChoices(choices: ReminderPlaceChoices): List<ReminderPlaceChoice> =
    listOfNotNull(choices.home, choices.work) + choices.saved

private fun isPlaceSelected(draft: ReminderEditDraft, choice: ReminderPlaceChoice): Boolean =
    draft.label.trim() == choice.label.trim() && draft.lat == choice.lat && draft.lon == choice.lon
