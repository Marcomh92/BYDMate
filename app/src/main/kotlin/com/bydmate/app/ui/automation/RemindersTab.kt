@file:Suppress("TooManyFunctions") // one composable per section, row and dialog of the tab

package com.bydmate.app.ui.automation

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Battery6Bar
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.ReminderEntity
import com.bydmate.app.data.reminders.ReminderKind
import com.bydmate.app.data.reminders.ReminderState
import com.bydmate.app.data.reminders.isSeries
import com.bydmate.app.data.reminders.kindEnum
import com.bydmate.app.data.reminders.stateEnum
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.BydTheme
import java.time.ZoneId
import kotlinx.coroutines.delay

/** Below this card width the row buttons go under the text (PAT-010). */
private val REMINDER_ROW_COMPACT_BREAKPOINT = 480.dp

/** Room under the list so the last row is not covered by the note at the bottom. */
private val REMINDER_LIST_BOTTOM_PADDING = 72.dp

/**
 * The Reminders tab of the Automations screen (Section 4.5.9): upcoming time reminders, reminders
 * waiting to be announced, car and place reminders, and reminders done in the last 7 days. The
 * view model owns all state; this screen only draws it and forwards taps.
 */
@Composable
internal fun RemindersTab(
    modifier: Modifier = Modifier,
    viewModel: RemindersViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val zone = remember(state.zoneId) {
        runCatching { ZoneId.of(state.zoneId) }.getOrDefault(ZoneId.systemDefault())
    }

    // Opening the tab (and returning to it) refreshes the time index from the phone when reachable.
    LaunchedEffect(Unit) { viewModel.refresh() }
    state.message?.let { msg ->
        LaunchedEffect(msg) {
            delay(MESSAGE_SHOW_MS)
            viewModel.dismissMessage()
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            RemindersHeader(
                phoneConnected = state.phoneConnected,
                refreshing = state.refreshing,
                onRefresh = viewModel::refresh,
            )
            Spacer(Modifier.height(8.dp))
            if (state.loading) {
                RemindersLoading()
            } else {
                RemindersList(
                    state = state,
                    zone = zone,
                    onEdit = viewModel::openEdit,
                    onDelete = viewModel::requestDelete,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        state.message?.let { MessagePill(it, Modifier.align(Alignment.BottomCenter)) }
    }

    state.editing?.let { draft ->
        ReminderEditDialog(
            draft = draft,
            saving = state.saving,
            error = state.editError,
            choices = state.placeChoices,
            placeQuery = state.placeQuery,
            placeSearching = state.placeSearching,
            placeError = state.placeError,
            onUpdate = viewModel::updateEdit,
            onSelectKind = viewModel::selectKind,
            onSelectRepeat = viewModel::selectRepeat,
            onToggleWeekday = viewModel::toggleWeekday,
            onSelectPlace = viewModel::selectPlace,
            onPlaceQueryChange = viewModel::setPlaceQuery,
            onSearchPlace = viewModel::searchPlace,
            onSave = viewModel::saveEdit,
            onDismiss = viewModel::cancelEdit,
        )
    }

    state.deleting?.let { row ->
        ReminderDeleteDialog(
            row = row,
            phoneCalendarOn = state.phoneCalendarOn,
            busy = state.deleteBusy,
            onConfirm = viewModel::confirmDelete,
            onDismiss = viewModel::cancelDelete,
        )
    }
}

@Composable
private fun RemindersHeader(
    phoneConnected: Boolean,
    refreshing: Boolean,
    onRefresh: () -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val statusRes = if (phoneConnected) {
            R.string.assistant_v3_reminders_ui_phone_connected
        } else {
            R.string.assistant_v3_reminders_ui_phone_disconnected
        }
        Text(
            text = stringResource(statusRes),
            fontSize = 14.sp,
            lineHeight = 18.sp,
            color = colors.textSecondary,
            modifier = Modifier.weight(1f),
        )
        reminderRefreshButton(refreshing, onRefresh)
    }
}

@Composable
private fun reminderRefreshButton(refreshing: Boolean, onRefresh: () -> Unit) {
    val colors = BydTheme.colors
    Button(
        onClick = onRefresh,
        enabled = !refreshing,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.accentGreen,
            disabledContentColor = colors.textMuted,
        ),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 14.dp),
        border = BorderStroke(1.5.dp, colors.cardBorder),
    ) {
        if (refreshing) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accentGreen)
        } else {
            Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(6.dp))
        val labelRes = if (refreshing) {
            R.string.assistant_v3_reminders_ui_refreshing
        } else {
            R.string.assistant_v3_reminders_ui_refresh
        }
        Text(stringResource(labelRes), fontSize = 14.sp)
    }
}

@Composable
private fun RemindersLoading() {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = colors.accentGreen)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.assistant_v3_reminders_ui_loading), fontSize = 14.sp, color = colors.textSecondary)
    }
}

@Composable
private fun RemindersList(
    state: RemindersUiState,
    zone: ZoneId,
    onEdit: (ReminderEntity) -> Unit,
    onDelete: (ReminderEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(bottom = REMINDER_LIST_BOTTOM_PADDING),
    ) {
        item(key = "header-time") {
            SectionHeader(stringResource(R.string.assistant_v3_reminders_ui_section_time))
        }
        if (state.upcomingTime.isEmpty()) {
            item(key = "empty-time") {
                ReminderEmpty(stringResource(R.string.assistant_v3_reminders_ui_empty_time))
            }
        } else {
            items(state.upcomingTime, key = { "time-${it.id}" }) { row ->
                ReminderRow(row, zone, editable = true, onEdit = { onEdit(row) }, onDelete = { onDelete(row) })
            }
        }

        if (state.waitingToAnnounce.isNotEmpty()) {
            item(key = "header-waiting") {
                Spacer(Modifier.height(4.dp))
                SectionHeader(stringResource(R.string.assistant_v3_reminders_ui_section_waiting))
            }
            items(state.waitingToAnnounce, key = { "waiting-${it.id}" }) { row ->
                ReminderRow(row, zone, editable = false, onEdit = {}, onDelete = { onDelete(row) })
            }
        }

        item(key = "header-car-place") {
            Spacer(Modifier.height(4.dp))
            SectionHeader(stringResource(R.string.assistant_v3_reminders_ui_section_car_place))
        }
        if (state.carAndPlace.isEmpty()) {
            item(key = "empty-car-place") {
                ReminderEmpty(stringResource(R.string.assistant_v3_reminders_ui_empty_car_place))
            }
        } else {
            items(state.carAndPlace, key = { "car-place-${it.id}" }) { row ->
                ReminderRow(row, zone, editable = true, onEdit = { onEdit(row) }, onDelete = { onDelete(row) })
            }
        }
        if (state.upcomingTime.isEmpty() && state.carAndPlace.isEmpty()) {
            item(key = "empty-voice-hint") {
                ReminderEmpty(stringResource(R.string.assistant_v3_reminders_ui_empty_voice_hint))
            }
        }

        item(key = "header-done") {
            Spacer(Modifier.height(4.dp))
            SectionHeader(stringResource(R.string.assistant_v3_reminders_ui_section_done))
        }
        if (state.done.isEmpty()) {
            item(key = "empty-done") {
                ReminderEmpty(stringResource(R.string.assistant_v3_reminders_ui_empty_done))
            }
        } else {
            items(state.done, key = { "done-${it.id}" }) { row ->
                ReminderRow(row, zone, editable = false, onEdit = {}, onDelete = { onDelete(row) })
            }
        }
    }
}

@Composable
private fun ReminderEmpty(text: String) {
    val colors = BydTheme.colors
    Text(
        text = text,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = colors.textMuted,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
    )
}

/** One reminder card: icon, text and trigger summary, and its Edit and Delete buttons. */
@Composable
private fun ReminderRow(
    row: ReminderEntity,
    zone: ZoneId,
    editable: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = BydTheme.colors
    val kind = row.kindEnum() ?: ReminderKind.TIME
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
        border = BorderStroke(1.dp, colors.cardBorder),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= REMINDER_ROW_COMPACT_BREAKPOINT) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ReminderKindIcon(kind)
                    Spacer(Modifier.width(12.dp))
                    ReminderRowText(row, zone, Modifier.weight(1f))
                    if (editable) ReminderActionCell(stringResource(R.string.assistant_v3_reminders_ui_edit), Icons.Outlined.Edit, false, onEdit)
                    ReminderActionCell(stringResource(R.string.assistant_v3_reminders_ui_delete), Icons.Outlined.Delete, true, onDelete)
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 6.dp)) {
                    Row(verticalAlignment = Alignment.Top) {
                        ReminderKindIcon(kind)
                        Spacer(Modifier.width(10.dp))
                        ReminderRowText(row, zone, Modifier.weight(1f).padding(end = 6.dp))
                    }
                    Spacer(Modifier.height(2.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (editable) ReminderActionCell(stringResource(R.string.assistant_v3_reminders_ui_edit), Icons.Outlined.Edit, false, onEdit)
                        ReminderActionCell(stringResource(R.string.assistant_v3_reminders_ui_delete), Icons.Outlined.Delete, true, onDelete)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReminderKindIcon(kind: ReminderKind) {
    val colors = BydTheme.colors
    val icon = when (kind) {
        ReminderKind.TIME -> Icons.Outlined.CalendarMonth
        ReminderKind.ARRIVE, ReminderKind.LEAVE -> Icons.Outlined.Place
        ReminderKind.CAR_START -> Icons.Outlined.PowerSettingsNew
        ReminderKind.PARK -> Icons.Outlined.DirectionsCar
        ReminderKind.BATTERY_BELOW -> Icons.Outlined.Battery6Bar
        ReminderKind.ODOMETER -> Icons.Outlined.Speed
    }
    Box(
        modifier = Modifier.size(36.dp).background(colors.accentGreenBg, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = colors.accentGreen, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun ReminderRowText(row: ReminderEntity, zone: ZoneId, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    val summary = reminderTriggerSummary(row, zone)
    val isDone = row.stateEnum() == ReminderState.DONE
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = row.text,
            fontSize = 16.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.textPrimary,
        )
        if (isDone) {
            Text(
                text = stringResource(
                    R.string.assistant_v3_reminders_ui_summary_done,
                    formatReminderDateTime(row.updatedAt, zone),
                ),
                fontSize = 14.sp,
                lineHeight = 18.sp,
                color = colors.textSecondary,
            )
        }
        if (summary.isNotEmpty()) {
            Text(summary, fontSize = 14.sp, lineHeight = 18.sp, color = colors.textSecondary)
        }
        if (row.pendingDelivery) {
            Text(
                text = stringResource(R.string.assistant_v3_reminders_ui_state_waiting_announce),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = colors.accentOrange,
            )
        }
        if (row.pendingCalendar) {
            Text(
                text = stringResource(R.string.assistant_v3_reminders_state_pending_calendar),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = colors.accentOrange,
            )
        }
    }
}

@Composable
private fun ReminderActionCell(
    label: String,
    icon: ImageVector,
    destructive: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val color = if (destructive) colors.accentOrange else colors.accentGreen
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .widthIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
        Text(label, color = color, style = ACTION_LABEL_STYLE, maxLines = 1, softWrap = false)
    }
}

/** What the delete dialog warns about: a whole series goes, and where it goes from. */
@StringRes
private fun reminderDeleteTextRes(row: ReminderEntity, phoneCalendarOn: Boolean): Int {
    // A done reminder of the last 7 days is local; deleting it makes no phone call.
    val active = row.stateEnum() != ReminderState.DONE
    val linked = active && row.calendarEventId != null
    val series = active && row.kindEnum() == ReminderKind.TIME && row.isSeries()
    return when {
        linked && !phoneCalendarOn -> R.string.assistant_v3_reminders_ui_delete_calendar_off_text
        linked && series -> R.string.assistant_v3_reminders_ui_delete_series_time_text
        linked -> R.string.assistant_v3_reminders_ui_delete_time_text
        series -> R.string.assistant_v3_reminders_ui_delete_series_text
        else -> R.string.assistant_v3_reminders_ui_delete_text
    }
}

@Composable
private fun ReminderDeleteDialog(
    row: ReminderEntity,
    phoneCalendarOn: Boolean,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    val textRes = reminderDeleteTextRes(row, phoneCalendarOn)
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.assistant_v3_reminders_ui_delete_title), color = colors.textPrimary) },
        text = { Text(stringResource(textRes, row.text), color = colors.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                val labelRes = if (busy) {
                    R.string.assistant_v3_reminders_ui_deleting
                } else {
                    R.string.assistant_v3_reminders_ui_delete
                }
                Text(
                    text = stringResource(labelRes),
                    color = if (busy) colors.textMuted else colors.socRed,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.assistant_v3_reminders_ui_cancel), color = colors.textSecondary)
            }
        },
    )
}
