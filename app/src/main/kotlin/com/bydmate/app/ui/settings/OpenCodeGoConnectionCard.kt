package com.bydmate.app.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.agent.OpenCodeGoModel
import com.bydmate.app.ui.setup.maskApiKey
import com.bydmate.app.ui.theme.BydTheme

/** Connection slot card for OpenCode Go in Settings -> Assistant -> Connection. */
@Composable
internal fun OpenCodeGoConnectionCard(
    state: SettingsUiState,
    onSelect: () -> Unit,
    onOpenPanel: () -> Unit,
    onTest: () -> Unit,
    onDeleteKey: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val hasKey = state.openCodeGoConfigured
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val (checkText, checkColor) = connCheckSummary(state.connChecks[LlmConnectionResolver.ID_OPENCODE_GO])
    val statusText = if (hasKey) {
        "${maskApiKey(state.openCodeGoApiKey)} · $checkText"
    } else {
        stringResource(R.string.settings_conn_key_not_set)
    }
    ConnectionSlotCard(
        title = stringResource(R.string.setup_conn_opencode_go_title),
        statusText = statusText,
        statusColor = if (hasKey) checkColor else colors.textMuted,
        warningText = stringResource(R.string.settings_conn_opencode_go_note),
        noteText = stringResource(R.string.settings_conn_opencode_go_reasoning_note),
        testResult = state.connTestResults[LlmConnectionResolver.ID_OPENCODE_GO],
        selected = primaryId == LlmConnectionResolver.ID_OPENCODE_GO,
        onSelect = onSelect,
        primaryButtonLabel = stringResource(
            if (hasKey) R.string.settings_conn_from_phone else R.string.settings_conn_enter_key,
        ),
        primaryButtonIcon = Icons.Outlined.QrCode2,
        onPrimaryAction = onOpenPanel,
        showCheckButton = hasKey,
        checking = state.connTestRunning == LlmConnectionResolver.ID_OPENCODE_GO,
        checkEnabled = state.connTestRunning == null,
        onCheck = onTest,
        onDeleteKey = if (hasKey) onDeleteKey else null,
        modifier = modifier,
    )
}

/** Model picker row for OpenCode Go; the model list comes from the OpenCode Go models endpoint. */
@Composable
internal fun OpenCodeGoModelRow(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    title: String,
) {
    val model = state.openCodeGoModel.ifBlank { LlmConnectionResolver.DEFAULT_OPENCODE_GO_MODEL }
    SettingActionRow(
        title = title,
        description = model,
        buttonLabel = if (state.openCodeGoModel.isNotBlank()) {
            stringResource(R.string.settings_opencode_go_model_selected, state.openCodeGoModel)
        } else {
            stringResource(R.string.settings_opencode_go_model_pick)
        },
        onClick = { viewModel.showOpenCodeGoModelPicker() },
        enabled = state.openCodeGoApiKey.isNotBlank(),
    )
}

/** Model picker for the OpenCode Go slot; models come from [com.bydmate.app.agent.OpenCodeGoModels.fetch]. */
@Composable
internal fun OpenCodeGoModelPickerDialog(
    models: List<OpenCodeGoModel>,
    loading: Boolean,
    selectedId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val regionNote = stringResource(R.string.settings_opencode_go_model_region_note)
    val ids = remember(models) { models.map { it.id } }
    val labels = remember(models) { models.associate { it.id to it.name } }
    val notes = remember(models, regionNote) { models.filter { it.regionLimited }.associate { it.id to regionNote } }
    ModelIdPickerDialog(
        models = ids,
        loading = loading,
        selectedId = selectedId,
        onSelect = onSelect,
        onDismiss = onDismiss,
        labels = labels,
        notes = notes,
        widthFraction = 0.9f,
        maxWidth = 520.dp,
    )
}
