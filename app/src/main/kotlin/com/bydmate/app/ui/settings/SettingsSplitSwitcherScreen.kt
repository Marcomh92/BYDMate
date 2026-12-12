package com.bydmate.app.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.split.LauncherAppEntry
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary

private val APP_ICON_SIZE = 36.dp

/**
 * Editor for the split window-switcher app list: the selected apps in their picker order with
 * up/down/remove controls, then the remaining installed apps which can be tapped to add.
 *
 * An empty selection means "no filter" and the picker shows every app, so a list with nothing
 * selected is a valid, explained state rather than an error.
 */
@Composable
fun SettingsSplitSwitcherScreen(
    onBack: () -> Unit,
    viewModel: SplitSwitcherAppsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(NavyDark, NavyDeep)))
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .border(1.5.dp, TextMuted, CircleShape)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", color = TextSecondary, fontSize = 16.sp)
            }
            Text(
                stringResource(R.string.settings_split_switcher_screen_title),
                color = AccentGreen,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 14.dp),
            )
        }

        if (state.isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = AccentGreen)
            }
            return@Column
        }

        if (state.loadFailed) {
            SettingHint(stringResource(R.string.settings_split_switcher_load_failed), TextMuted)
            TextButton(onClick = { viewModel.retry() }) {
                Text(
                    stringResource(R.string.settings_split_switcher_retry),
                    color = AccentGreen,
                    fontSize = 13.sp,
                )
            }
            return@Column
        }

        val appsByPkg = state.apps.associateBy { it.pkg }
        val selected = state.selectedPkgs.mapNotNull { appsByPkg[it] }
        val selectedPkgs = state.selectedPkgs.toSet()
        val available = state.apps.filter { it.pkg !in selectedPkgs }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item { SettingHint(stringResource(R.string.settings_split_switcher_hint), TextSecondary) }
            if (state.selectedPkgs.isEmpty()) {
                item { SettingHint(stringResource(R.string.settings_split_switcher_empty), TextMuted) }
            } else {
                item { SettingSubhead(stringResource(R.string.settings_split_switcher_selected)) }
                // A stale selection (every selected app uninstalled) keeps the Show all action
                // reachable: without it the persisted filter could never be cleared.
                if (selected.isEmpty()) {
                    item { SettingHint(stringResource(R.string.settings_split_switcher_missing), TextMuted) }
                }
                itemsIndexed(selected, key = { _, entry -> "sel-${entry.pkg}" }) { index, entry ->
                    SelectedAppRow(
                        entry = entry,
                        canMoveUp = index > 0,
                        canMoveDown = index < selected.lastIndex,
                        onMoveUp = { viewModel.moveUp(entry.pkg) },
                        onMoveDown = { viewModel.moveDown(entry.pkg) },
                        onRemove = { viewModel.toggle(entry.pkg) },
                    )
                }
                item {
                    TextButton(onClick = { viewModel.showAll() }) {
                        Text(
                            stringResource(R.string.settings_split_switcher_show_all),
                            color = TextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            item { SettingSubhead(stringResource(R.string.settings_split_switcher_all)) }
            items(available, key = { "all-${it.pkg}" }) { entry ->
                AvailableAppRow(entry = entry, onAdd = { viewModel.toggle(entry.pkg) })
            }
        }
    }
}

@Composable
private fun SelectedAppRow(
    entry: LauncherAppEntry,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(CardSurfaceElevated, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(entry)
        Text(
            text = entry.label,
            color = TextPrimary,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
        )
        RowAction(
            icon = Icons.Filled.KeyboardArrowUp,
            description = stringResource(R.string.settings_split_switcher_move_up),
            enabled = canMoveUp,
            onClick = onMoveUp,
        )
        RowAction(
            icon = Icons.Filled.KeyboardArrowDown,
            description = stringResource(R.string.settings_split_switcher_move_down),
            enabled = canMoveDown,
            onClick = onMoveDown,
        )
        RowAction(
            icon = Icons.Filled.Close,
            description = stringResource(R.string.settings_split_switcher_remove),
            enabled = true,
            onClick = onRemove,
        )
    }
}

@Composable
private fun AvailableAppRow(entry: LauncherAppEntry, onAdd: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(CardSurfaceElevated, RoundedCornerShape(8.dp))
            .clickable(onClick = onAdd)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(entry)
        Text(
            text = entry.label,
            color = TextSecondary,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
        )
        Icon(
            imageVector = Icons.Filled.Add,
            contentDescription = null,
            tint = AccentGreen,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun AppIcon(entry: LauncherAppEntry) {
    Image(
        bitmap = entry.icon.asImageBitmap(),
        contentDescription = null,
        modifier = Modifier.size(APP_ICON_SIZE),
    )
}

@Composable
private fun RowAction(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Icon(
        imageVector = icon,
        contentDescription = description,
        tint = if (enabled) TextSecondary else TextMuted.copy(alpha = 0.4f),
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .size(20.dp),
    )
}
